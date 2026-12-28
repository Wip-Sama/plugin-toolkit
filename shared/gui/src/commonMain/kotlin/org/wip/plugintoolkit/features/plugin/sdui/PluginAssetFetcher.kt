package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import co.touchlab.kermit.Logger
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import okio.Buffer
import org.wip.plugintoolkit.api.HostFileSystem
import org.wip.plugintoolkit.api.HttpMethod
import org.wip.plugintoolkit.api.HttpRequest
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.PluginNetworkClient
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.api.sdui.AssetReference
import java.io.File
import java.net.URI
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal const val MAX_ASSET_BYTES: Int = 25 * 1024 * 1024
private val ALLOWED_REMOTE_SCHEMES: Set<String> = setOf("http", "https")
private val WINDOWS_DRIVE_URI_REGEX = Regex("^/[a-zA-Z]:[/\\\\].*")
private val WINDOWS_DRIVE_PATH_REGEX = Regex("^[a-zA-Z]:[/\\\\].+")
private val ABSOLUTE_LOCAL_PATH_REGEX = Regex("^([a-zA-Z]:[/\\\\]|/).+")
private val EXPLICIT_URI_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")

/**
 * Scoped asset context providing the active plugin session's storage, granted [HostFileSystem],
 * and [PluginNetworkClient] to SDUI image and board renderers.
 */
data class PluginAssetContext(
    val fileSystem: PluginFileSystem? = null,
    val cacheFileSystem: PluginFileSystem? = null,
    val hostFileSystem: HostFileSystem? = null,
    val networkClient: PluginNetworkClient? = null
)

val LocalPluginAssetContext = staticCompositionLocalOf { PluginAssetContext() }

/**
 * Shared remembered [ImageLoader] for the active SDUI session so grids of images reuse
 * memory/disk caches and decoder threads instead of instantiating per-image loaders.
 */
val LocalPluginImageLoader = staticCompositionLocalOf<ImageLoader?> { null }

private fun hexDigitValue(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun decodePercentEncodedPath(path: String): String {
    if ('%' !in path) return path
    val inputBytes = path.encodeToByteArray()
    val outputBytes = ByteArray(inputBytes.size)
    var outIndex = 0
    var i = 0
    while (i < inputBytes.size) {
        val b = inputBytes[i]
        if (b == '%'.code.toByte() && i + 2 < inputBytes.size) {
            val high = hexDigitValue(inputBytes[i + 1].toInt().toChar())
            val low = hexDigitValue(inputBytes[i + 2].toInt().toChar())
            if (high >= 0 && low >= 0) {
                outputBytes[outIndex++] = ((high shl 4) or low).toByte()
                i += 3
                continue
            }
        }
        outputBytes[outIndex++] = b
        i++
    }
    return outputBytes.decodeToString(0, outIndex)
}

/**
 * Validates that [rawUrl] is an absolute `http` or `https` URL with a non-empty host
 * and no userinfo, whitespace, backslashes, or control characters.
 */
internal fun isSafeRemoteAssetUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.any { ch -> ch.isWhitespace() || ch == '\\' || ch.isISOControl() }) {
        return false
    }
    val parsed = try {
        URI(trimmed)
    } catch (_: Exception) {
        return false
    }
    if (!parsed.isAbsolute || parsed.isOpaque) return false
    val scheme = parsed.scheme?.lowercase() ?: return false
    if (scheme !in ALLOWED_REMOTE_SCHEMES) return false
    if (parsed.rawUserInfo != null) return false
    if (parsed.port != -1 && parsed.port !in 1..65535) return false
    return !parsed.host.isNullOrBlank()
}

internal fun extractLocalFilePath(uri: String): String? {
    val trimmed = uri.trim()
    if (trimmed.startsWith("file:", ignoreCase = true)) {
        var stripped = trimmed.substring("file:".length)
        if (stripped.startsWith("//localhost/", ignoreCase = true)) {
            stripped = stripped.substring("//localhost".length)
        } else if (stripped.startsWith("///")) {
            stripped = stripped.substring(2)
        } else if (stripped.startsWith("//")) {
            // Reject remote/UNC authority hosts (e.g., file://attacker/share/img.png)
            Logger.w { "PluginAssetFetcher: Rejecting file URI with remote authority host" }
            return null
        }
        if (WINDOWS_DRIVE_URI_REGEX.matches(stripped)) {
            stripped = stripped.drop(1)
        }
        val decoded = decodePercentEncodedPath(stripped)
        if (decoded.isBlank() ||
            decoded.any { ch -> ch == '\u0000' || ch.isISOControl() } ||
            decoded.startsWith("//") ||
            decoded.startsWith("\\\\") ||
            !ABSOLUTE_LOCAL_PATH_REGEX.matches(decoded)
        ) {
            Logger.w { "PluginAssetFetcher: Rejecting malformed or non-local file URI path" }
            return null
        }
        return decoded
    }
    // Reject UNC network paths (\\server\share or //server/share)
    if (trimmed.startsWith("//") || trimmed.startsWith("\\\\")) {
        return null
    }
    if (trimmed.any { ch -> ch == '\u0000' || ch.isISOControl() }) {
        return null
    }
    return if (ABSOLUTE_LOCAL_PATH_REGEX.matches(trimmed)) trimmed else null
}

private fun computeUtf8ByteLengthCapped(text: String, start: Int, end: Int, maxBytes: Int): Int {
    var byteCount = 0
    var i = start
    while (i < end) {
        val ch = text[i]
        val charBytes = when {
            ch.code <= 0x7F -> 1
            ch.code <= 0x7FF -> 2
            Character.isHighSurrogate(ch) && i + 1 < end && Character.isLowSurrogate(text[i + 1]) -> {
                i++
                4
            }
            else -> 3
        }
        byteCount += charBytes
        if (byteCount > maxBytes) return -1
        i++
    }
    return byteCount
}

/**
 * Decodes an inline `data:` URI while enforcing [maxBytes] BEFORE slicing or allocating
 * the decoded byte buffer. Returns `null` for malformed, empty, or oversized payloads.
 */
internal fun decodeDataUri(uri: String, maxBytes: Int = MAX_ASSET_BYTES): ByteArray? {
    val trimmed = uri.trim()
    if (maxBytes <= 0 || !trimmed.startsWith("data:", ignoreCase = true)) return null
    val commaIndex = trimmed.indexOf(',')
    if (commaIndex < 0) return null
    val payloadStart = commaIndex + 1
    val payloadLength = trimmed.length - payloadStart
    if (payloadLength <= 0) return null

    val header = trimmed.substring(0, commaIndex)
    return if (header.trimEnd().endsWith(";base64", ignoreCase = true)) {
        val maxEncodedChars = ((maxBytes.toLong() + 2L) / 3L) * 4L
        if (payloadLength.toLong() > maxEncodedChars) {
            Logger.w {
                "PluginAssetFetcher: Rejecting oversized base64 data URI " +
                    "($payloadLength chars exceeds cap $maxEncodedChars for $maxBytes bytes)"
            }
            return null
        }
        var padding = 0
        if (trimmed[trimmed.length - 1] == '=') {
            padding++
            if (payloadLength >= 2 && trimmed[trimmed.length - 2] == '=') {
                padding++
            }
        }
        val estimatedDecodedBytes = ((payloadLength.toLong() * 3L) / 4L) - padding
        if (estimatedDecodedBytes <= 0L || estimatedDecodedBytes > maxBytes.toLong()) {
            Logger.w {
                "PluginAssetFetcher: Rejecting oversized base64 data URI " +
                    "(estimated $estimatedDecodedBytes bytes > $maxBytes)"
            }
            return null
        }
        val payload = trimmed.substring(payloadStart)
        @OptIn(ExperimentalEncodingApi::class)
        val decoded = runCatching { Base64.decode(payload) }.getOrNull() ?: return null
        if (decoded.isEmpty() || decoded.size > maxBytes) null else decoded
    } else {
        if (payloadLength > maxBytes) {
            Logger.w {
                "PluginAssetFetcher: Rejecting oversized data URI " +
                    "($payloadLength chars > $maxBytes bytes)"
            }
            return null
        }
        val utf8Bytes = computeUtf8ByteLengthCapped(trimmed, payloadStart, trimmed.length, maxBytes)
        if (utf8Bytes <= 0 || utf8Bytes > maxBytes) {
            Logger.w { "PluginAssetFetcher: Rejecting oversized UTF-8 data URI (> $maxBytes bytes)" }
            return null
        }
        val decoded = trimmed.substring(payloadStart).encodeToByteArray()
        if (decoded.isEmpty() || decoded.size > maxBytes) null else decoded
    }
}

private suspend fun readScopedFileCapped(
    fileSystem: PluginFileSystem?,
    relPath: RelativePath,
    maxBytes: Int
): ByteArray? {
    if (fileSystem == null) return null
    val basePath = fileSystem.getBasePath()
    if (basePath.isNotBlank()) {
        val candidate = File(basePath, relPath.value)
        if (candidate.isFile && candidate.length() > maxBytes.toLong()) {
            Logger.w {
                "PluginAssetFetcher: Rejecting oversized plugin asset '${relPath.value}' " +
                    "(${candidate.length()} bytes > $maxBytes)"
            }
            return null
        }
    }
    val bytes = fileSystem.readFile(relPath) ?: return null
    if (bytes.isEmpty() || bytes.size > maxBytes) {
        Logger.w {
            "PluginAssetFetcher: Rejecting plugin asset '${relPath.value}' with invalid size ${bytes.size}"
        }
        return null
    }
    return bytes
}

private sealed interface HostAssetReadResult {
    data class Found(val bytes: ByteArray) : HostAssetReadResult
    data object Rejected : HostAssetReadResult
    data object NotFound : HostAssetReadResult
}

private suspend fun readHostFileCapped(
    hostFileSystem: HostFileSystem,
    localPath: String,
    maxBytes: Int
): HostAssetReadResult {
    val allowedAndExists = try {
        hostFileSystem.exists(localPath)
    } catch (_: SecurityException) {
        return HostAssetReadResult.Rejected
    } catch (e: Throwable) {
        Logger.w(e) { "Failed checking host asset $localPath" }
        return HostAssetReadResult.Rejected
    }
    if (!allowedAndExists) return HostAssetReadResult.NotFound

    val candidate = File(localPath)
    if (candidate.isFile && candidate.length() > maxBytes.toLong()) {
        Logger.w {
            "PluginAssetFetcher: Rejecting oversized host asset '$localPath' " +
                "(${candidate.length()} bytes > $maxBytes)"
        }
        return HostAssetReadResult.Rejected
    }

    val hostBytes = try {
        hostFileSystem.readFile(localPath)
    } catch (_: SecurityException) {
        return HostAssetReadResult.Rejected
    } catch (e: Throwable) {
        Logger.w(e) { "Failed reading host asset $localPath" }
        return HostAssetReadResult.Rejected
    } ?: return HostAssetReadResult.NotFound

    if (hostBytes.isEmpty() || hostBytes.size > maxBytes) {
        Logger.w {
            "PluginAssetFetcher: Rejecting host asset '$localPath' with invalid size ${hostBytes.size}"
        }
        return HostAssetReadResult.Rejected
    }
    return HostAssetReadResult.Found(hostBytes)
}

/**
 * Resolves raw bytes for an [AssetReference] from the plugin's [PluginFileSystem],
 * cache [PluginFileSystem], granted [HostFileSystem] (`file://` or absolute path),
 * safe remote `http(s)://` URLs via [PluginNetworkClient], or inline `data:` URI,
 * enforcing [maxBytes] before full allocation where possible.
 */
@OptIn(ExperimentalEncodingApi::class)
suspend fun resolveAssetBytes(
    data: AssetReference,
    fileSystem: PluginFileSystem?,
    cacheFileSystem: PluginFileSystem? = null,
    hostFileSystem: HostFileSystem? = null,
    networkClient: PluginNetworkClient? = null,
    maxBytes: Int = MAX_ASSET_BYTES
): ByteArray? {
    if (maxBytes <= 0) return null
    return when (data) {
        is AssetReference.Relative -> {
            val relPath = RelativePath.from(data.path).getOrNull() ?: return null
            readScopedFileCapped(fileSystem, relPath, maxBytes)
                ?: readScopedFileCapped(cacheFileSystem, relPath, maxBytes)
        }
        is AssetReference.Cached -> {
            val relPath = RelativePath.from(data.assetId).getOrNull() ?: return null
            readScopedFileCapped(cacheFileSystem, relPath, maxBytes)
                ?: readScopedFileCapped(fileSystem, relPath, maxBytes)
        }
        is AssetReference.Uri -> {
            val uri = data.uriString.trim()
            if (uri.isEmpty()) return null
            when {
                uri.startsWith("data:", ignoreCase = true) -> decodeDataUri(uri, maxBytes)
                uri.startsWith("http:", ignoreCase = true) || uri.startsWith("https:", ignoreCase = true) -> {
                    if (!isSafeRemoteAssetUrl(uri)) {
                        Logger.w { "PluginAssetFetcher: Rejecting unsafe remote SDUI asset URL" }
                        return null
                    }
                    if (networkClient == null) return null
                    val response = try {
                        networkClient.request(HttpRequest(url = uri, method = HttpMethod.GET))
                    } catch (e: Throwable) {
                        Logger.w(e) { "Failed to fetch remote SDUI image $uri" }
                        return null
                    }
                    val contentLength = response.headers.entries
                        .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                        ?.value?.firstOrNull()?.toLongOrNull()
                    if (contentLength != null && contentLength > maxBytes.toLong()) {
                        Logger.w {
                            "PluginAssetFetcher: Rejecting remote SDUI image with Content-Length=$contentLength > $maxBytes"
                        }
                        return null
                    }
                    if (!response.isSuccess || response.body.isEmpty() || response.body.size > maxBytes) {
                        null
                    } else {
                        response.body
                    }
                }
                EXPLICIT_URI_SCHEME_REGEX.matches(uri) &&
                    !uri.startsWith("file:", ignoreCase = true) &&
                    !WINDOWS_DRIVE_PATH_REGEX.matches(uri) -> {
                    Logger.w { "PluginAssetFetcher: Rejecting SDUI asset URI with disallowed scheme" }
                    null
                }
                else -> {
                    val localPath = extractLocalFilePath(uri)
                    if (localPath != null && hostFileSystem != null) {
                        when (val hostResult = readHostFileCapped(hostFileSystem, localPath, maxBytes)) {
                            is HostAssetReadResult.Found -> return hostResult.bytes
                            HostAssetReadResult.Rejected -> return null
                            HostAssetReadResult.NotFound -> Unit
                        }
                    }
                    if (uri.startsWith("file:", ignoreCase = true)) {
                        // Do not fall back to plugin relative paths for rejected file:// URIs
                        return null
                    }
                    val relPath = RelativePath.from(uri.removePrefix("/")).getOrNull()
                    if (relPath != null) {
                        readScopedFileCapped(fileSystem, relPath, maxBytes)
                            ?: readScopedFileCapped(cacheFileSystem, relPath, maxBytes)
                    } else {
                        null
                    }
                }
            }
        }
    }
}

/**
 * Custom Coil 3 fetcher that loads images from the plugin's [PluginFileSystem],
 * cache [PluginFileSystem], granted [HostFileSystem], or [PluginNetworkClient]
 * out-of-band without serializing image bytes over SDUI JSON streams.
 */
class PluginAssetFetcher(
    private val data: AssetReference,
    private val options: Options,
    private val fileSystem: PluginFileSystem?,
    private val cacheFileSystem: PluginFileSystem? = null,
    private val hostFileSystem: HostFileSystem? = null,
    private val networkClient: PluginNetworkClient? = null
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bytes = resolveAssetBytes(data, fileSystem, cacheFileSystem, hostFileSystem, networkClient) ?: return null
        val buffer = Buffer().apply { write(bytes) }
        val isNetwork = data is AssetReference.Uri && isSafeRemoteAssetUrl(data.uriString)
        return SourceFetchResult(
            source = ImageSource(source = buffer, fileSystem = options.fileSystem),
            mimeType = null,
            dataSource = if (isNetwork) DataSource.NETWORK else DataSource.DISK
        )
    }

    class Factory(
        private val fileSystem: PluginFileSystem?,
        private val cacheFileSystem: PluginFileSystem? = null,
        private val hostFileSystem: HostFileSystem? = null,
        private val networkClient: PluginNetworkClient? = null
    ) : Fetcher.Factory<AssetReference> {
        override fun create(
            data: AssetReference,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher {
            return PluginAssetFetcher(data, options, fileSystem, cacheFileSystem, hostFileSystem, networkClient)
        }
    }
}

internal fun createPluginAssetImageLoader(
    platformContext: PlatformContext,
    assetContext: PluginAssetContext
): ImageLoader {
    return ImageLoader.Builder(platformContext)
        .components {
            add(
                PluginAssetFetcher.Factory(
                    fileSystem = assetContext.fileSystem,
                    cacheFileSystem = assetContext.cacheFileSystem,
                    hostFileSystem = assetContext.hostFileSystem,
                    networkClient = assetContext.networkClient
                )
            )
        }
        .build()
}

/**
 * Creates a remembered Coil [ImageLoader] scoped to [assetContext] and shuts it down
 * automatically when the composition disposes or [assetContext] changes.
 */
@Composable
fun rememberPluginAssetImageLoader(assetContext: PluginAssetContext): ImageLoader {
    return rememberPluginAssetImageLoader(
        assetContext = assetContext,
        loaderFactory = ::createPluginAssetImageLoader
    )
}

@Composable
internal fun rememberPluginAssetImageLoader(
    assetContext: PluginAssetContext,
    loaderFactory: (PlatformContext, PluginAssetContext) -> ImageLoader
): ImageLoader {
    val platformContext = LocalPlatformContext.current
    val imageLoader = remember(
        platformContext,
        assetContext.fileSystem,
        assetContext.cacheFileSystem,
        assetContext.hostFileSystem,
        assetContext.networkClient
    ) {
        loaderFactory(platformContext, assetContext)
    }
    DisposableEffect(imageLoader) {
        onDispose {
            imageLoader.shutdown()
        }
    }
    return imageLoader
}

/**
 * Renders an [AssetReference] using a shared session Coil [ImageLoader] wired to [LocalPluginAssetContext].
 */
@Composable
fun PluginAssetImage(
    asset: AssetReference,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    alpha: Float = 1f
) {
    val assetContext = LocalPluginAssetContext.current
    val imageLoader = LocalPluginImageLoader.current ?: rememberPluginAssetImageLoader(assetContext)

    AsyncImage(
        model = asset,
        contentDescription = contentDescription,
        imageLoader = imageLoader,
        contentScale = contentScale,
        alpha = alpha,
        modifier = modifier
    )
}
