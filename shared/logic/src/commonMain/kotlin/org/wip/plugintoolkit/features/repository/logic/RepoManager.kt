package org.wip.plugintoolkit.features.repository.logic

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import org.koin.core.component.KoinComponent
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.features.plugin.logic.PluginPathValidation
import org.wip.plugintoolkit.features.plugin.logic.PluginSecurity
import org.wip.plugintoolkit.features.plugin.logic.assertPathContainedIn
import org.wip.plugintoolkit.features.plugin.logic.getOrCreateNoRedirectHttpClient
import org.wip.plugintoolkit.features.plugin.logic.parseHttpUrl
import org.wip.plugintoolkit.features.plugin.logic.readLocalFileBytesCapped
import org.wip.plugintoolkit.features.plugin.logic.resolveRedirectUrl
import org.wip.plugintoolkit.features.repository.model.ExtensionFlow
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.model.RepoIndex
import org.wip.plugintoolkit.features.repository.model.RepoValidationResult
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

class RepoManager(
    private val settingsRepository: SettingsRepository,
    private val client: HttpClient,
    private val jsonConfig: Json,
    scope: CoroutineScope,
    private val fileSystem: FileSystem = RealFileSystem(),
    private val notificationService: NotificationService? = null,
    internal val allowInsecureLocalhost: Boolean = false,
    private val maxFetchBytes: Long = DEFAULT_MAX_FETCH_BYTES,
    private val maxTextBytes: Long = DEFAULT_MAX_TEXT_BYTES
) : KoinComponent {

    private val noRedirectClient: HttpClient = getOrCreateNoRedirectHttpClient(client)

    private val _repositories = MutableStateFlow<List<ExtensionRepo>>(emptyList())
    val repositories: StateFlow<List<ExtensionRepo>> = _repositories.asStateFlow()

    private val _plugins = MutableStateFlow<Map<String, List<ExtensionPlugin>>>(emptyMap()) // repoUrl -> plugins
    val plugins: StateFlow<Map<String, List<ExtensionPlugin>>> = _plugins.asStateFlow()

    private val _flows = MutableStateFlow<Map<String, List<ExtensionFlow>>>(emptyMap()) // repoUrl -> flows
    val flows: StateFlow<Map<String, List<ExtensionFlow>>> = _flows.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    init {
        require(maxFetchBytes >= 0L) { "maxFetchBytes must be non-negative" }
        require(maxTextBytes >= 0L) { "maxTextBytes must be non-negative" }

        scope.launch {
            var startupHandled = false
            // Synchronize repositories with settings and trigger initial load
            settingsRepository.settings.collect { settings ->
                _repositories.update { settings.extensions.repositories }

                if (!startupHandled) {
                    startupHandled = true
                    refreshAll()
                }
            }
        }
    }

    suspend fun addRepository(url: String): AddRepoResult {
        return when (val outcome = addRepositoryWithResult(url)) {
            is AddRepoOutcome.Success -> AddRepoResult.Success
            is AddRepoOutcome.AlreadyAdded -> AddRepoResult.AlreadyAdded
            is AddRepoOutcome.Error -> AddRepoResult.Error(outcome.message)
        }
    }

    /**
     * Adds a repository and returns the created [ExtensionRepo] directly so callers do not need
     * to race on [repositories] `StateFlow` lookups.
     */
    suspend fun addRepositoryWithResult(url: String): AddRepoOutcome {
        val trimmedUrl = cleanUrl(url)

        if (_repositories.value.any { it.url == trimmedUrl }) {
            Logger.w { "Repository already added: $trimmedUrl" }
            return AddRepoOutcome.AlreadyAdded
        }

        Logger.i { "Adding repository: $trimmedUrl" }
        return try {
            val index = loadRepoIndex(trimmedUrl)
            Logger.v { "Index: $index" }

            val defaultName = extractDefaultRepoName(trimmedUrl)
            val pinnedPublicKey = index.signPublicKey?.trim()?.takeIf { it.isNotEmpty() }

            val newRepo = ExtensionRepo(
                name = index.name ?: defaultName,
                url = trimmedUrl,
                schemaVersion = index.schemaVersion,
                signPublicKey = pinnedPublicKey,
                signAlgorithm = index.signAlgorithm ?: "SHA256",
                pluginsFolder = index.pluginsFolder,
                flowsFolder = index.flowsFolder
            )

            var inserted = false
            val updatedRepos = _repositories.updateAndGet { current ->
                if (current.any { it.url == trimmedUrl }) {
                    inserted = false
                    current
                } else {
                    inserted = true
                    current + newRepo
                }
            }
            if (!inserted) {
                Logger.w { "Repository concurrently added: $trimmedUrl" }
                return AddRepoOutcome.AlreadyAdded
            }
            saveReposToSettings(updatedRepos)

            val (updatedPlugins, updatedFlows) = buildIndexedEntities(
                trimmedUrl = trimmedUrl,
                index = index,
                trustedPublicKey = pinnedPublicKey
            )
            if (_repositories.value.any { it.url == trimmedUrl }) {
                _plugins.update { it + (trimmedUrl to updatedPlugins) }
                _flows.update { it + (trimmedUrl to updatedFlows) }
            }

            Logger.i { "Successfully added repository: ${newRepo.name} ($trimmedUrl)" }
            AddRepoOutcome.Success(newRepo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to add repository: $url" }
            AddRepoOutcome.Error(e.message ?: "Unknown error")
        }
    }

    fun removeRepository(url: String) {
        val trimmedUrl = cleanUrl(url)
        Logger.i { "Removing repository: $trimmedUrl" }
        val updatedRepos = _repositories.updateAndGet { current ->
            current.filter { it.url != trimmedUrl && it.url != url }
        }
        saveReposToSettings(updatedRepos)

        _plugins.update { it - trimmedUrl - url }
        _flows.update { it - trimmedUrl - url }
    }

    suspend fun refreshRepository(url: String) {
        refreshRepositoryWithResult(url)
    }

    /**
     * Refreshes a single repository while enforcing trust-on-first-use signing key pinning
     * (rejecting silent key rotation or removal) and emitting toast feedback.
     */
    suspend fun refreshRepositoryWithResult(url: String): Result<Unit> {
        val trimmedUrl = cleanUrl(url)
        Logger.d { "Refreshing repository: $trimmedUrl" }
        return try {
            val existingRepo = _repositories.value.find { it.url == trimmedUrl }
            val index = loadRepoIndex(trimmedUrl)

            val pinnedKey = existingRepo?.signPublicKey?.trim()?.takeIf { it.isNotEmpty() }
            val incomingKey = index.signPublicKey?.trim()?.takeIf { it.isNotEmpty() }
            if (pinnedKey != null) {
                if (incomingKey == null) {
                    val msg = "Rejected repository refresh for '$trimmedUrl': pinned signing key was removed"
                    Logger.e { msg }
                    emitToast("Failed to refresh repository: $trimmedUrl (signing key removed)")
                    return Result.failure(SecurityException(msg))
                }
                val pinnedFingerprint = PluginSecurity.publicKeyFingerprint(pinnedKey)
                val incomingFingerprint = PluginSecurity.publicKeyFingerprint(incomingKey)
                if (pinnedFingerprint == null || incomingFingerprint == null || pinnedFingerprint != incomingFingerprint) {
                    val msg =
                        "Rejected repository refresh for '$trimmedUrl': silent signing key rotation detected " +
                            "(pinned=$pinnedFingerprint, incoming=$incomingFingerprint)"
                    Logger.e { msg }
                    emitToast("Failed to refresh repository: $trimmedUrl (signing key changed)")
                    return Result.failure(SecurityException(msg))
                }
            } else if (incomingKey != null) {
                Logger.w {
                    "Repository '$trimmedUrl' introduced a signing key after initial registration; " +
                        "refusing to silently pin key on refresh. Re-add repository to trust the new key."
                }
            }

            // Always verify items against the pinned key, never an untrusted incoming key.
            val (updatedPlugins, updatedFlows) = buildIndexedEntities(
                trimmedUrl = trimmedUrl,
                index = index,
                trustedPublicKey = pinnedKey
            )

            // Guard against unregistered or concurrently removed repositories so stale refreshes
            // cannot insert or revive plugins/flows for repos not present in _repositories.
            if (_repositories.value.none { it.url == trimmedUrl }) {
                Logger.d { "Skipping refresh state commit for unregistered or removed repository: $trimmedUrl" }
                return Result.success(Unit)
            }

            _plugins.update { it + (trimmedUrl to updatedPlugins) }
            _flows.update { it + (trimmedUrl to updatedFlows) }

            // Update non-security metadata while strictly preserving the pinned signPublicKey.
            var metadataChanged = false
            val updatedRepos = _repositories.updateAndGet { current ->
                val next = current.map { repo ->
                    if (repo.url == trimmedUrl) {
                        repo.copy(
                            name = index.name ?: repo.name,
                            schemaVersion = index.schemaVersion,
                            signPublicKey = repo.signPublicKey,
                            signAlgorithm = index.signAlgorithm ?: repo.signAlgorithm,
                            pluginsFolder = index.pluginsFolder ?: repo.pluginsFolder,
                            flowsFolder = index.flowsFolder ?: repo.flowsFolder
                        )
                    } else {
                        repo
                    }
                }
                metadataChanged = next != current
                next
            }
            if (metadataChanged) {
                saveReposToSettings(updatedRepos)
            }

            val displayName = index.name ?: extractDefaultRepoName(trimmedUrl)
            Logger.d { "Successfully refreshed repository: $trimmedUrl" }
            emitToast("Repository refreshed: $displayName")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to refresh repository: $trimmedUrl" }
            emitToast("Failed to refresh repository: $trimmedUrl")
            Result.failure(e)
        }
    }

    suspend fun refreshAll() {
        if (!_isRefreshing.compareAndSet(false, true)) return
        Logger.i { "Refreshing all repositories..." }
        try {
            val snapshot = _repositories.value
            snapshot.forEach { repo ->
                if (_repositories.value.any { it.url == repo.url }) {
                    refreshRepository(repo.url)
                }
            }
        } finally {
            _isRefreshing.value = false
            Logger.i { "All repositories refreshed" }
        }
    }

    suspend fun validateRepository(target: String): RepoValidationResult {
        val trimmedTarget = cleanUrl(target)
        if (trimmedTarget.isEmpty()) {
            return RepoValidationResult.Invalid("Please specify a repository address or file path.")
        }
        val isLocal = isLocalUrl(trimmedTarget)
        return try {
            val index = loadRepoIndex(trimmedTarget)
            val defaultName = extractDefaultRepoName(trimmedTarget)
            RepoValidationResult.Valid(
                name = index.name ?: defaultName,
                pluginCount = index.plugins.size,
                flowCount = index.flows.size,
                index = index,
                isLocal = isLocal
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Validation error for repository target: $target" }
            RepoValidationResult.Invalid(e.message ?: "Failed to validate repository manifest")
        }
    }

    internal fun validateRemoteUrl(url: String) {
        validateRemoteRepoUrl(url, allowInsecureLocalhost = allowInsecureLocalhost)
    }

    internal fun validateRemoteRedirectUrl(fromUrl: String, toUrl: String) {
        validateRemoteRepoRedirect(
            fromUrl = fromUrl,
            toUrl = toUrl,
            allowInsecureLocalhost = allowInsecureLocalhost
        )
    }

    private suspend fun buildIndexedEntities(
        trimmedUrl: String,
        index: RepoIndex,
        trustedPublicKey: String?
    ): Pair<List<ExtensionPlugin>, List<ExtensionFlow>> = coroutineScope {
        val isLocal = isLocalUrl(trimmedUrl)
        val baseLocation = getBaseLocation(trimmedUrl)
        val pluginsFolder = index.pluginsFolder ?: "plugins"

        val updatedPlugins = index.plugins.map { plugin ->
            async {
                val manifestPath = if (isLocal) {
                    val localBase = normalizeLocalPath(baseLocation)
                    val candidate = "$localBase/$pluginsFolder/${plugin.pkg}/manifest.json"
                    assertPathContainedIn(localBase, candidate, allowEqual = false)
                    candidate
                } else {
                    val encodedPluginsFolder = encodeRelativePathSegments(pluginsFolder)
                    "$baseLocation/$encodedPluginsFolder/${plugin.pkg.encodeURLPathPart()}/manifest.json"
                }
                val manifestContent = fetchText(manifestPath)
                val manifest = manifestContent?.let { content ->
                    try {
                        jsonConfig.decodeFromString<PluginManifest>(content)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val pSig = plugin.signature
                val pHash = plugin.hash
                val isSignatureValid = if (trustedPublicKey != null && pSig != null && pHash != null) {
                    PluginSecurity.verifyDetached(pHash, pSig, trustedPublicKey)
                } else {
                    null
                }
                plugin.copy(
                    repoUrl = trimmedUrl,
                    manifest = manifest,
                    isSignatureValid = isSignatureValid
                )
            }
        }.awaitAll()

        val updatedFlows = index.flows.map { flow ->
            val fSig = flow.signature
            val fHash = flow.hash
            val isSignatureValid = if (trustedPublicKey != null && fSig != null && fHash != null) {
                PluginSecurity.verifyDetached(fHash, fSig, trustedPublicKey)
            } else {
                null
            }
            flow.copy(repoUrl = trimmedUrl, isSignatureValid = isSignatureValid)
        }

        updatedPlugins to updatedFlows
    }

    private suspend fun loadRepoIndex(urlOrPath: String): RepoIndex {
        val rawContent = if (isLocalUrl(urlOrPath)) {
            val normalizedPath = normalizeLocalPath(urlOrPath)
            if (!fileSystem.exists(normalizedPath)) {
                throw Exception("File does not exist: $normalizedPath")
            }
            if (fileSystem is RealFileSystem) {
                readLocalFileBytesCapped(normalizedPath, maxTextBytes)?.decodeToString()
                    ?: throw Exception("Could not read file content: $normalizedPath")
            } else {
                fileSystem.readFile(normalizedPath)
                    ?: throw Exception("Could not read file content: $normalizedPath")
            }
        } else {
            validateRemoteUrl(urlOrPath)
            val bytes = fetchRemoteBytesStrict(urlOrPath, maxTextBytes)
            bytes.decodeToString()
        }
        val index = jsonConfig.decodeFromString<RepoIndex>(rawContent)
        validateRepoIndex(index)
        return index
    }

    private fun validateRepoIndex(index: RepoIndex) {
        index.pluginsFolder?.let { PluginPathValidation.requireValidRelativeFolder(it) }
        index.flowsFolder?.let { PluginPathValidation.requireValidRelativeFolder(it) }
        index.plugins.forEach { plugin ->
            PluginPathValidation.requireValidPackageId(plugin.pkg)
            PluginPathValidation.requireValidPlainFileName(plugin.fileName)
        }
        index.flows.forEach { flow ->
            PluginPathValidation.requireValidPlainFileName(flow.fileName)
        }
    }

    private fun saveReposToSettings(repos: List<ExtensionRepo>) {
        settingsRepository.updateSettings {
            it.copy(extensions = it.extensions.copy(repositories = repos))
        }
    }

    suspend fun fetchText(url: String): String? {
        return if (isLocalUrl(url)) {
            try {
                val normalizedPath = normalizeLocalPath(url)
                if (fileSystem is RealFileSystem) {
                    readLocalFileBytesCapped(normalizedPath, maxTextBytes)?.decodeToString()
                } else {
                    fileSystem.readFile(normalizedPath)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to read local text from: $url" }
                null
            }
        } else {
            try {
                validateRemoteUrl(url)
                fetchRemoteBytesStrict(url, maxTextBytes).decodeToString()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch text from: $url" }
                null
            }
        }
    }

    suspend fun fetchBytes(url: String): ByteArray? = fetchBytes(url, maxFetchBytes)

    suspend fun fetchBytes(url: String, maxBytes: Long): ByteArray? {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
        return if (isLocalUrl(url)) {
            try {
                val normalizedPath = normalizeLocalPath(url)
                if (fileSystem is RealFileSystem) {
                    readLocalFileBytesCapped(normalizedPath, maxBytes)
                } else {
                    val bytes = fileSystem.readFile(normalizedPath)?.encodeToByteArray() ?: return null
                    if (bytes.size.toLong() > maxBytes) {
                        throw IllegalStateException(
                            "Local file '$normalizedPath' size (${bytes.size} bytes) exceeds limit of $maxBytes bytes"
                        )
                    }
                    bytes
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to read local bytes from: $url" }
                null
            }
        } else {
            try {
                validateRemoteUrl(url)
                fetchRemoteBytesStrict(url, maxBytes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch bytes from: $url" }
                null
            }
        }
    }

    private suspend fun fetchRemoteBytesStrict(url: String, maxBytes: Long): ByteArray {
        var currentUrl = url
        var redirects = 0
        while (true) {
            validateRemoteUrl(currentUrl)
            val outcome: FetchOutcome = noRedirectClient.prepareGet(currentUrl) {
                timeout {
                    requestTimeoutMillis = FETCH_REQUEST_TIMEOUT_MS
                    connectTimeoutMillis = FETCH_CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = FETCH_SOCKET_TIMEOUT_MS
                }
            }.execute { response ->
                val finalUrl = response.call.request.url.toString()
                validateRemoteRedirectUrl(currentUrl, finalUrl)

                val statusCode = response.status.value
                val location = response.headers[HttpHeaders.Location]?.takeIf { it.isNotBlank() }
                if (statusCode in REDIRECT_STATUS_CODES && location != null) {
                    if (redirects >= MAX_REDIRECTS) {
                        throw SecurityException("Exceeded maximum HTTP redirects ($MAX_REDIRECTS) for $url")
                    }
                    FetchOutcome.Redirect(location)
                } else {
                    if (!response.status.isSuccess()) {
                        val errorSnippet = runCatching {
                            readStreamCapped(response, MAX_ERROR_BODY_BYTES).decodeToString()
                        }.getOrDefault("")
                        throw Exception("Server returned ${response.status}: $errorSnippet")
                    }
                    FetchOutcome.Completed(readStreamCapped(response, maxBytes))
                }
            }
            when (outcome) {
                is FetchOutcome.Completed -> return outcome.bytes
                is FetchOutcome.Redirect -> {
                    redirects++
                    val nextUrl = try {
                        resolveRedirectUrl(currentUrl, outcome.location)
                    } catch (e: IllegalArgumentException) {
                        throw SecurityException(e.message ?: "Invalid redirect Location header", e)
                    }
                    validateRemoteRedirectUrl(currentUrl, nextUrl)
                    currentUrl = nextUrl
                }
            }
        }
    }

    private suspend fun readStreamCapped(response: HttpResponse, maxBytes: Long): ByteArray {
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes) {
            throw IllegalStateException(
                "Response Content-Length ($contentLength bytes) exceeds maximum allowed limit ($maxBytes bytes)"
            )
        }
        val channel = response.bodyAsChannel()
        val chunk = ByteArray(STREAM_BUFFER_SIZE)
        val buffer = Buffer()
        var totalRead = 0L

        while (!channel.isClosedForRead) {
            val read = channel.readAvailable(chunk)
            if (read == -1) break
            if (read > 0) {
                totalRead += read
                if (totalRead > maxBytes) {
                    throw IllegalStateException(
                        "Response body exceeded maximum allowed limit ($maxBytes bytes)"
                    )
                }
                buffer.write(chunk, 0, read)
            }
        }
        return buffer.readByteArray()
    }

    fun setPackageSourceOverride(pkg: String, repoUrl: String) {
        settingsRepository.updateSettings {
            it.copy(
                extensions = it.extensions.copy(
                    packageSourceOverrides = it.extensions.packageSourceOverrides + (pkg to repoUrl)
                )
            )
        }
    }

    fun getPackageSourceOverride(pkg: String): String? {
        return settingsRepository.settings.value.extensions.packageSourceOverrides[pkg]
    }

    suspend fun fetchRemoteChangelog(pkg: String): String? {
        if (!PluginPathValidation.isValidPackageId(pkg)) {
            Logger.w { "Refusing to fetch changelog for invalid package ID: '$pkg'" }
            return null
        }
        val remote = _plugins.value.values.flatten().find { it.pkg == pkg } ?: return null
        val repoUrl = remote.repoUrl ?: return null
        val baseLocation = getBaseLocation(repoUrl)
        val repo = _repositories.value.find { it.url == repoUrl }
        val pluginsFolder = repo?.pluginsFolder ?: "plugins"
        if (!PluginPathValidation.isValidRelativeFolder(pluginsFolder)) {
            Logger.w { "Refusing to fetch changelog with invalid pluginsFolder: '$pluginsFolder'" }
            return null
        }
        val changelogPath = if (isLocalUrl(repoUrl)) {
            val localBase = normalizeLocalPath(baseLocation)
            val candidate = "$localBase/$pluginsFolder/$pkg/changelog.md"
            try {
                assertPathContainedIn(localBase, candidate, allowEqual = false)
            } catch (e: SecurityException) {
                Logger.w(e) { "Blocked changelog path traversal for package '$pkg'" }
                return null
            }
            candidate
        } else {
            val encodedPluginsFolder = encodeRelativePathSegments(pluginsFolder)
            "$baseLocation/$encodedPluginsFolder/${pkg.encodeURLPathPart()}/changelog.md"
        }
        return fetchText(changelogPath)
    }

    private fun emitToast(message: String) {
        val service = notificationService ?: runCatching {
            getKoin().getOrNull<NotificationService>()
        }.getOrNull()
        service?.toast(message.localized)
    }

    private sealed interface FetchOutcome {
        data class Completed(val bytes: ByteArray) : FetchOutcome
        data class Redirect(val location: String) : FetchOutcome
    }

    companion object {
        const val DEFAULT_MAX_FETCH_BYTES: Long = 50L * 1024L * 1024L
        const val DEFAULT_MAX_TEXT_BYTES: Long = 10L * 1024L * 1024L
        private const val MAX_ERROR_BODY_BYTES: Long = 64L * 1024L
        private const val STREAM_BUFFER_SIZE: Int = 16_384
        private const val MAX_REDIRECTS: Int = 5
        private const val FETCH_REQUEST_TIMEOUT_MS: Long = 60_000L
        private const val FETCH_CONNECT_TIMEOUT_MS: Long = 15_000L
        private const val FETCH_SOCKET_TIMEOUT_MS: Long = 30_000L
        private val ZERO_WIDTH_REGEX = Regex("[\\u200B-\\u200D\\uFEFF]")
        private val URL_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
        private val WINDOWS_DRIVE_PREFIX_REGEX = Regex("^/[a-zA-Z]:/.*")
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val LOCALHOST_HOSTS = setOf("localhost", "127.0.0.1", "::1")

        internal fun cleanUrl(url: String): String = url.trim().replace(ZERO_WIDTH_REGEX, "")

        internal fun isLocalUrl(url: String): Boolean {
            val trimmed = cleanUrl(url)
            if (trimmed.startsWith("file://", ignoreCase = true)) return true
            if (URL_SCHEME_REGEX.containsMatchIn(trimmed)) return false
            return true
        }

        internal fun normalizeLocalPath(urlOrPath: String): String {
            val cleaned = cleanUrl(urlOrPath)
            val withoutScheme = when {
                cleaned.startsWith("file://localhost/", ignoreCase = true) -> cleaned.substring("file://localhost".length)
                cleaned.startsWith("file://", ignoreCase = true) -> cleaned.substring("file://".length)
                cleaned.startsWith("file:/", ignoreCase = true) -> cleaned.substring("file:".length)
                else -> cleaned
            }
            val normalizedSlashes = withoutScheme.replace('\\', '/')
            return if (WINDOWS_DRIVE_PREFIX_REGEX.matches(normalizedSlashes)) {
                normalizedSlashes.substring(1)
            } else {
                withoutScheme
            }
        }

        internal fun getBaseLocation(urlOrPath: String): String {
            val normalized = urlOrPath.replace('\\', '/')
            return if (normalized.contains('/')) normalized.substringBeforeLast("/") else normalized
        }

        internal fun extractDefaultRepoName(urlOrPath: String): String {
            val normalized = if (isLocalUrl(urlOrPath)) urlOrPath.replace('\\', '/') else urlOrPath
            return normalized.substringAfterLast("/").substringBeforeLast(".")
        }

        internal fun validateRemoteRepoUrl(url: String, allowInsecureLocalhost: Boolean = false) {
            val parsed = parseHttpUrl(url)
            if (parsed.host.contains("..")) {
                throw SecurityException("Malformed repository host '${parsed.host}' in URL '$url'")
            }
            when (parsed.scheme) {
                "https" -> Unit
                "http" -> {
                    val normalizedHost = parsed.host
                        .lowercase()
                        .removePrefix("[")
                        .removeSuffix("]")
                        .removeSuffix(".")
                    if (!allowInsecureLocalhost || normalizedHost !in LOCALHOST_HOSTS) {
                        throw SecurityException(
                            "Remote repositories must use HTTPS (rejected insecure URL: '$url')"
                        )
                    }
                }
                else -> throw SecurityException(
                    "Unsupported repository URL scheme '${parsed.scheme}'; remote repositories must use HTTPS"
                )
            }
        }

        internal fun encodeRelativePathSegments(folder: String): String =
            folder.split('/').joinToString("/") { it.encodeURLPathPart() }

        /**
         * Validates a redirect hop for repository/plugin downloads, rejecting any `https` -> non-`https`
         * scheme downgrade even when [allowInsecureLocalhost] is enabled.
         */
        internal fun validateRemoteRepoRedirect(
            fromUrl: String,
            toUrl: String,
            allowInsecureLocalhost: Boolean = false
        ) {
            val fromParsed = try {
                parseHttpUrl(fromUrl)
            } catch (e: IllegalArgumentException) {
                throw SecurityException(e.message ?: "Invalid source URL: '$fromUrl'", e)
            }
            val toParsed = try {
                parseHttpUrl(toUrl)
            } catch (e: IllegalArgumentException) {
                throw SecurityException(e.message ?: "Invalid redirect target URL: '$toUrl'", e)
            }
            if (fromParsed.scheme == "https" && toParsed.scheme != "https") {
                throw SecurityException(
                    "Blocked insecure HTTPS to ${toParsed.scheme.uppercase()} redirect downgrade from '$fromUrl' to '$toUrl'"
                )
            }
            validateRemoteRepoUrl(toUrl, allowInsecureLocalhost = allowInsecureLocalhost)
        }
    }
}

sealed class AddRepoResult {
    object Success : AddRepoResult()
    object AlreadyAdded : AddRepoResult()
    data class Error(val message: String) : AddRepoResult()
}

/**
 * Rich outcome returned by [RepoManager.addRepositoryWithResult] that includes the created
 * [ExtensionRepo] directly without requiring a secondary `StateFlow` lookup.
 */
sealed class AddRepoOutcome {
    data class Success(val repo: ExtensionRepo) : AddRepoOutcome()
    data object AlreadyAdded : AddRepoOutcome()
    data class Error(val message: String) : AddRepoOutcome()
}
