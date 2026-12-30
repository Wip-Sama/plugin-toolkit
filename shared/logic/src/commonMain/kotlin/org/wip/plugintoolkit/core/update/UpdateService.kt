package org.wip.plugintoolkit.core.update

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.onDownload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.plugin.logic.PluginSecurity
import org.wip.plugintoolkit.features.plugin.logic.deleteFileOrDirectoryQuietly
import org.wip.plugintoolkit.features.plugin.logic.getOrCreateNoRedirectHttpClient
import org.wip.plugintoolkit.features.plugin.logic.moveOrCopyStagingFile
import org.wip.plugintoolkit.features.plugin.logic.openStreamingFileWriter
import org.wip.plugintoolkit.features.plugin.logic.resolveRedirectUrl

class UpdateService(
    private val client: HttpClient = HttpClient {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MS
            connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = DEFAULT_SOCKET_TIMEOUT_MS
        }
    },
    private val appConfig: SystemConfig? = null,
    private val pinnedReleasePublicKey: String? = DEFAULT_PINNED_RELEASE_PUBLIC_KEY
) {
    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress

    /**
     * Checks GitHub Releases for a newer version and requires a cryptographically verified
     * SHA-256 release checksum manifest signed by [pinnedReleasePublicKey]. Fails closed
     * whenever the key, manifest, signature, URL, filename, or matching digest is missing or invalid.
     */
    suspend fun checkForUpdates(): UpdateInfo? = withContext(loomDispatcher) {
        if (appConfig?.isPortable == true) {
            Logger.i { "UpdateService: Updates are disabled in portable mode" }
            return@withContext null
        }
        try {
            val releaseBody = fetchCappedText(
                url = UpdateSecurity.RELEASES_LATEST_URL,
                maxBytes = UpdateSecurity.MAX_RELEASE_JSON_BYTES
            ) ?: return@withContext null

            val release: GithubRelease = releaseJson.decodeFromString(releaseBody)
            val latestVersion = release.tagName.removePrefix("v")
            val currentVersion = AppConfig.VERSION

            if (!isNewer(latestVersion, currentVersion)) {
                return@withContext null
            }

            val asset = findBestAsset(release.assets) ?: run {
                Logger.w { "UpdateService: No compatible installer asset found for release $latestVersion" }
                return@withContext null
            }

            val safeAssetName = UpdateSecurity.sanitizeFileName(asset.name) ?: run {
                Logger.e { "UpdateService: Rejecting unsafe release asset filename '${asset.name}'" }
                return@withContext null
            }

            if (!UpdateSecurity.isTrustedReleaseDownloadUrl(asset.downloadUrl)) {
                Logger.e { "UpdateService: Rejecting untrusted asset download URL '${asset.downloadUrl}'" }
                return@withContext null
            }

            val publicKey = pinnedReleasePublicKey?.trim()?.takeIf { it.isNotEmpty() } ?: run {
                Logger.e {
                    "UpdateService: No pinned release signing public key configured; refusing unverified update $latestVersion"
                }
                return@withContext null
            }

            val verifiedChecksum = fetchAndVerifyAssetChecksum(
                assets = release.assets,
                assetFileName = safeAssetName,
                publicKeyBase64 = publicKey
            ) ?: return@withContext null

            return@withContext UpdateInfo(
                version = latestVersion,
                changelog = release.body ?: release.name,
                downloadUrl = asset.downloadUrl,
                fileName = safeAssetName,
                size = asset.size,
                checksum = verifiedChecksum
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "UpdateService: Failed to check for updates" }
            null
        }
    }

    private suspend fun fetchAndVerifyAssetChecksum(
        assets: List<GithubAsset>,
        assetFileName: String,
        publicKeyBase64: String
    ): String? {
        val manifestAsset = UpdateSecurity.findChecksumManifestAsset(assets) ?: run {
            Logger.e { "UpdateService: Release is missing a SHA-256 checksum manifest asset; failing closed" }
            return null
        }
        val safeManifestName = UpdateSecurity.sanitizeFileName(manifestAsset.name) ?: return null
        val signatureAsset = UpdateSecurity.findSignatureAsset(assets, safeManifestName) ?: run {
            Logger.e {
                "UpdateService: Release checksum manifest '$safeManifestName' is missing companion signature '${safeManifestName}.sig'; failing closed"
            }
            return null
        }

        if (!UpdateSecurity.isTrustedReleaseDownloadUrl(manifestAsset.downloadUrl) ||
            !UpdateSecurity.isTrustedReleaseDownloadUrl(signatureAsset.downloadUrl)
        ) {
            Logger.e { "UpdateService: Rejecting untrusted checksum manifest or signature download URL" }
            return null
        }

        val manifestContent = fetchCappedText(manifestAsset.downloadUrl, UpdateSecurity.MAX_MANIFEST_BYTES) ?: run {
            Logger.e { "UpdateService: Failed to download checksum manifest '$safeManifestName'" }
            return null
        }
        val signatureContent = fetchCappedText(signatureAsset.downloadUrl, UpdateSecurity.MAX_SIGNATURE_BYTES) ?: run {
            Logger.e { "UpdateService: Failed to download checksum manifest signature '${signatureAsset.name}'" }
            return null
        }

        val signatureValid = PluginSecurity.verifyDetached(
            data = manifestContent,
            signatureBase64 = signatureContent.trim(),
            publicKeyBase64 = publicKeyBase64
        )
        if (!signatureValid) {
            Logger.e { "UpdateService: Detached signature verification failed for release checksum manifest '$safeManifestName'" }
            return null
        }

        val checksums = UpdateSecurity.parseSha256Manifest(manifestContent)
        val expectedChecksum = checksums[assetFileName]
        if (expectedChecksum == null || !UpdateSecurity.isValidSha256Hex(expectedChecksum)) {
            Logger.e { "UpdateService: Verified checksum manifest does not contain a valid SHA-256 entry for '$assetFileName'" }
            return null
        }
        return expectedChecksum
    }

    private suspend fun <T> executeTrustedGetWithValidatedRedirects(
        initialUrl: String,
        requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
        onProgress: ((bytesSentTotal: Long, contentLength: Long?) -> Unit)? = null,
        onSuccessResponse: suspend (HttpResponse) -> Result<T>
    ): Result<T> {
        if (!UpdateSecurity.isTrustedReleaseDownloadUrl(initialUrl)) {
            return Result.failure(
                SecurityException("Untrusted update download URL '$initialUrl': HTTPS GitHub release URL required")
            )
        }

        val noRedirectClient = getOrCreateNoRedirectHttpClient(client)
        var currentUrl = initialUrl
        var redirectsFollowed = 0

        while (true) {
            var nextRedirectUrl: String? = null
            var terminalResult: Result<T>? = null

            noRedirectClient.prepareGet(currentUrl) {
                timeout {
                    requestTimeoutMillis = requestTimeoutMs
                    connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = DEFAULT_SOCKET_TIMEOUT_MS
                }
                if (onProgress != null) {
                    onDownload { bytesSentTotal, contentLength ->
                        onProgress(bytesSentTotal, contentLength)
                    }
                }
            }.execute { response ->
                val statusCode = response.status.value
                if (statusCode in REDIRECT_STATUS_CODES) {
                    val location = response.headers[HttpHeaders.Location]
                    if (location.isNullOrBlank()) {
                        terminalResult = Result.failure(
                            SecurityException("Redirect response $statusCode from '$currentUrl' missing Location header")
                        )
                        return@execute
                    }
                    if (redirectsFollowed >= UpdateSecurity.MAX_REDIRECTS) {
                        terminalResult = Result.failure(
                            SecurityException("Exceeded maximum redirect hops (${UpdateSecurity.MAX_REDIRECTS}) for '$initialUrl'")
                        )
                        return@execute
                    }
                    val resolved = runCatching { resolveRedirectUrl(currentUrl, location) }.getOrNull()
                    if (resolved == null || !UpdateSecurity.isTrustedReleaseDownloadUrl(resolved)) {
                        terminalResult = Result.failure(
                            SecurityException("Download redirected to untrusted URL '${resolved ?: location}'")
                        )
                        return@execute
                    }
                    nextRedirectUrl = resolved
                    return@execute
                }

                if (statusCode !in 200..299) {
                    terminalResult = Result.failure(Exception("Unexpected HTTP status ${response.status} for '$currentUrl'"))
                    return@execute
                }

                val finalUrl = response.call.request.url.toString()
                if (!UpdateSecurity.isTrustedReleaseDownloadUrl(finalUrl)) {
                    terminalResult = Result.failure(
                        SecurityException("Download resolved to untrusted URL '$finalUrl'")
                    )
                    return@execute
                }

                terminalResult = onSuccessResponse(response)
            }

            terminalResult?.let { return it }
            currentUrl = nextRedirectUrl ?: return Result.failure(Exception("Unexpected empty redirect state"))
            redirectsFollowed++
        }
    }

    private suspend fun fetchCappedText(url: String, maxBytes: Long): String? {
        val result = executeTrustedGetWithValidatedRedirects(initialUrl = url) { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val accumulated = mutableListOf<ByteArray>()
            var totalBytes = 0L
            while (!channel.isClosedForRead) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read == -1) break
                if (read > 0) {
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        return@executeTrustedGetWithValidatedRedirects Result.failure(
                            IllegalStateException("Response from '$url' exceeded maximum allowed size ($maxBytes bytes)")
                        )
                    }
                    accumulated.add(buffer.copyOf(read))
                }
            }
            val merged = ByteArray(totalBytes.toInt())
            var offset = 0
            for (chunk in accumulated) {
                chunk.copyInto(merged, destinationOffset = offset)
                offset += chunk.size
            }
            Result.success(merged.decodeToString())
        }
        return result.getOrElse { err ->
            Logger.w { "UpdateService: Failed fetching '$url': ${err.message}" }
            null
        }
    }

    internal fun isNewer(latest: String, current: String): Boolean {
        return VersionUtils.compare(latest, current) > 0
    }

    internal fun extractVersion(fileName: String): String? {
        val regex = """(\d+\.\d+\.\d+(?:-(?:alpha|beta|rc|dev|snapshot)(?:\.?\d+)*)?)"""
            .toRegex(RegexOption.IGNORE_CASE)
        return regex.find(fileName)?.value
    }

    /**
     * Deletes update installers in the data directory that have a version lower than the current app version.
     */
    fun cleanupOldUpdates(dataDir: String) {
        val path = Path(dataDir)
        try {
            if (!SystemFileSystem.exists(path)) return

            val currentVersion = AppConfig.VERSION.removePrefix("v")
            val extensions = listOf(".exe", ".msi", ".deb", ".AppImage", ".dmg")

            Logger.d { "Starting update cleanup in $dataDir (current version: $currentVersion)" }

            SystemFileSystem.list(path).forEach { file ->
                val name = file.name
                if (extensions.any { name.endsWith(it, ignoreCase = true) }) {
                    val fileVersion = extractVersion(name)
                    if (fileVersion != null && isNewer(currentVersion, fileVersion)) {
                        Logger.i { "Deleting old update file: $name (current: $currentVersion, file: $fileVersion)" }
                        try {
                            SystemFileSystem.delete(file)
                        } catch (e: Exception) {
                            Logger.e(e) { "Failed to delete old update file: $name" }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Error during update cleanup" }
        }
    }

    internal fun findBestAsset(
        assets: List<GithubAsset>,
        isWindows: Boolean = FileUtils.isWindows,
        isLinux: Boolean = FileUtils.isLinux,
        isMac: Boolean = FileUtils.isMac
    ): GithubAsset? {
        return when {
            isWindows -> assets.find {
                it.name.endsWith(".msi", ignoreCase = true) || it.name.endsWith(".exe", ignoreCase = true)
            }
            isLinux -> assets.find {
                it.name.endsWith(".deb", ignoreCase = true) || it.name.endsWith(".AppImage", ignoreCase = true)
            }
            isMac -> assets.find { it.name.endsWith(".dmg", ignoreCase = true) }
            else -> null
        }
    }

    suspend fun downloadUpdate(info: UpdateInfo, destinationPath: String): Result<Unit> = withContext(loomDispatcher) {
        if (UpdateSecurity.sanitizeFileName(info.fileName) == null) {
            return@withContext Result.failure(IllegalArgumentException("Invalid update filename '${info.fileName}'"))
        }
        if (!UpdateSecurity.isTrustedReleaseDownloadUrl(info.downloadUrl)) {
            return@withContext Result.failure(
                SecurityException("Untrusted update download URL '${info.downloadUrl}': HTTPS GitHub release URL required")
            )
        }

        _downloadProgress.value = 0f
        val partPath = "$destinationPath.part"
        val maxAllowedBytes = if (info.size > 0L) info.size else MAX_UNKNOWN_SIZE_DOWNLOAD_BYTES
        try {
            val result = executeTrustedGetWithValidatedRedirects(
                initialUrl = info.downloadUrl,
                requestTimeoutMs = DOWNLOAD_REQUEST_TIMEOUT_MS,
                onProgress = { bytesSentTotal, contentLength ->
                    contentLength?.let {
                        if (it > 0) {
                            _downloadProgress.value = bytesSentTotal.toFloat() / contentLength
                        }
                    }
                }
            ) { response ->
                val channel = response.bodyAsChannel()
                var totalWritten = 0L
                openStreamingFileWriter(partPath).use { writer ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    while (!channel.isClosedForRead) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        if (read > 0) {
                            totalWritten += read
                            if (totalWritten > maxAllowedBytes) {
                                return@executeTrustedGetWithValidatedRedirects Result.failure(
                                    IllegalStateException(
                                        "Update download exceeded maximum expected size ($maxAllowedBytes bytes)"
                                    )
                                )
                            }
                            writer.write(buffer, 0, read)
                        }
                    }
                    writer.flush()
                }
                moveOrCopyStagingFile(partPath, destinationPath)
                Result.success(Unit)
            }
            if (result.isFailure) {
                deleteFileOrDirectoryQuietly(partPath)
            }
            result
        } catch (e: CancellationException) {
            deleteFileOrDirectoryQuietly(partPath)
            throw e
        } catch (e: Exception) {
            deleteFileOrDirectoryQuietly(partPath)
            Logger.e(e) { "UpdateService: Error downloading update" }
            Result.failure(e)
        }
    }

    companion object {
        private const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 60_000L
        private const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 15_000L
        private const val DEFAULT_SOCKET_TIMEOUT_MS: Long = 30_000L
        private const val DOWNLOAD_REQUEST_TIMEOUT_MS: Long = 30L * 60L * 1000L
        private const val MAX_UNKNOWN_SIZE_DOWNLOAD_BYTES: Long = 2L * 1024L * 1024L * 1024L
        private const val IO_BUFFER_SIZE: Int = 8192
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val releaseJson: Json = Json { ignoreUnknownKeys = true }

        /**
         * Pinned release signing public key (PEM or Base64 SPKI/X.509).
         * Remains `null` (fail-closed) until a production release signing key is provisioned.
         */
        val DEFAULT_PINNED_RELEASE_PUBLIC_KEY: String? = null
    }
}
