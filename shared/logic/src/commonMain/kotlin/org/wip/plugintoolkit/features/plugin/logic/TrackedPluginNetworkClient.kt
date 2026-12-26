package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import io.ktor.util.toMap
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import org.wip.plugintoolkit.api.HttpMethod
import org.wip.plugintoolkit.api.HttpRequest
import org.wip.plugintoolkit.api.HttpResponse
import org.wip.plugintoolkit.api.MultipartPart
import org.wip.plugintoolkit.api.PluginNetworkClient
import kotlin.time.Clock

/**
 * Implementation of [PluginNetworkClient] that performs real HTTP requests via [HttpClient]
 * with SSRF egress filtering (including across redirects), multipart header sanitization,
 * streaming response byte limits, and transfer metrics recording in [ResourceUsageTracker].
 */
class TrackedPluginNetworkClient(
    private val httpClient: HttpClient?,
    private val tracker: ResourceUsageTracker,
    private val allowPrivateNetworkEgress: Boolean = false,
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    private val defaultRequestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val hostAddressResolver: ((String) -> List<String>)? = null
) : PluginNetworkClient {

    private val isMockEngine: Boolean =
        httpClient?.engine?.let { it::class.qualifiedName == MOCK_ENGINE_CLASS_NAME } == true

    private val configuredClient: HttpClient? = httpClient?.let { getOrCreateNoRedirectHttpClient(it) }

    init {
        require(maxResponseBytes >= 0L) { "maxResponseBytes must be non-negative" }
        require(maxRedirects >= 0) { "maxRedirects must be non-negative" }
        require(defaultRequestTimeoutMs > 0L) { "defaultRequestTimeoutMs must be positive" }
    }

    override suspend fun get(url: String, headers: Map<String, String>): ByteArray {
        val client = configuredClient ?: return ByteArray(0)
        val response = executeChecked(
            client = client,
            request = HttpRequest(
                url = url,
                method = HttpMethod.GET,
                headers = headers
            )
        )
        return response.body
    }

    override suspend fun getText(url: String, headers: Map<String, String>): String {
        val bytes = get(url, headers)
        return bytes.decodeToString()
    }

    override suspend fun post(url: String, body: ByteArray, headers: Map<String, String>): ByteArray {
        val client = configuredClient ?: return ByteArray(0)
        val response = executeChecked(
            client = client,
            request = HttpRequest(
                url = url,
                method = HttpMethod.POST,
                headers = headers,
                body = body
            )
        )
        return response.body
    }

    override suspend fun postText(url: String, body: String, headers: Map<String, String>): String {
        val reqBytes = body.encodeToByteArray()
        val resBytes = post(url, reqBytes, headers)
        return resBytes.decodeToString()
    }

    override suspend fun request(request: HttpRequest): HttpResponse {
        val client = configuredClient ?: return HttpResponse(
            statusCode = 0,
            errorMessage = "HTTP client is not available"
        )
        return try {
            executeChecked(client, request)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.w { "TrackedPluginNetworkClient request failed for '${request.url}': ${t.message}" }
            HttpResponse(
                statusCode = 0,
                errorMessage = t.message ?: t::class.simpleName
            )
        }
    }

    private suspend fun executeChecked(
        client: HttpClient,
        request: HttpRequest
    ): HttpResponse {
        val startTime = Clock.System.now().toEpochMilliseconds()
        var currentUrl = request.url
        var currentParsed = validateTargetUrl(currentUrl)
        var currentMethod = request.method
        var currentHeaders = sanitizeRequestHeaders(request.headers)
        var currentBody: ByteArray? = request.body
        var currentMultipart: List<MultipartPart> = request.multipartParts
        var redirects = 0
        var totalWrittenBytes = 0L

        while (true) {
            var hopWrittenBytes = 0L
            val hopResult: HopOutcome = client.prepareRequest(currentUrl) {
                method = currentMethod.toKtorMethod()
                val timeoutMs = request.timeoutMs ?: defaultRequestTimeoutMs
                require(timeoutMs > 0L) { "Request timeoutMs must be positive" }
                timeout {
                    requestTimeoutMillis = timeoutMs
                    connectTimeoutMillis = minOf(DEFAULT_CONNECT_TIMEOUT_MS, timeoutMs)
                    socketTimeoutMillis = minOf(DEFAULT_SOCKET_TIMEOUT_MS, timeoutMs)
                }

                val hasMultipart = currentMultipart.isNotEmpty()
                headers {
                    currentHeaders.forEach { (k, v) ->
                        if (!(hasMultipart && k.equals(HttpHeaders.ContentType, ignoreCase = true))) {
                            append(k, v)
                        }
                    }
                }

                when {
                    hasMultipart -> {
                        hopWrittenBytes = currentMultipart.sumOf { it.data.size.toLong() }
                        setBody(buildSanitizedMultipart(currentMultipart))
                    }
                    currentBody != null -> {
                        val rawBody = currentBody
                        hopWrittenBytes = rawBody.size.toLong()
                        val parsedType = currentHeaders.entries
                            .firstOrNull { it.key.equals(HttpHeaders.ContentType, ignoreCase = true) }
                            ?.value
                            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
                        setBody(ByteArrayContent(rawBody, contentType = parsedType))
                    }
                }
            }.execute { response ->
                val finalUrl = response.call.request.url.toString()
                if (finalUrl != currentUrl) {
                    validateTargetUrl(finalUrl)
                }
                totalWrittenBytes += hopWrittenBytes
                val statusCode = response.status.value
                val location = response.headers[HttpHeaders.Location]?.takeIf { it.isNotBlank() }

                if (statusCode in REDIRECT_STATUS_CODES && location != null) {
                    if (redirects >= maxRedirects) {
                        throw SecurityException(
                            "Exceeded maximum allowed HTTP redirects ($maxRedirects) for '${request.url}'"
                        )
                    }
                    HopOutcome.Redirect(statusCode = statusCode, location = location)
                } else {
                    val responseBytes = if (currentMethod == HttpMethod.HEAD) {
                        ByteArray(0)
                    } else {
                        readResponseBytesCapped(response, maxResponseBytes)
                    }
                    recordTransfer(
                        bytesRead = responseBytes.size.toLong(),
                        bytesWritten = totalWrittenBytes,
                        startTimeMs = startTime
                    )
                    HopOutcome.Completed(
                        HttpResponse(
                            statusCode = statusCode,
                            headers = response.headers.toMap(),
                            body = responseBytes
                        )
                    )
                }
            }

            when (hopResult) {
                is HopOutcome.Completed -> return hopResult.response
                is HopOutcome.Redirect -> {
                    redirects++
                    val nextUrl = try {
                        resolveRedirectUrl(currentUrl, hopResult.location)
                    } catch (e: IllegalArgumentException) {
                        throw SecurityException(e.message ?: "Invalid redirect Location header", e)
                    }
                    val nextParsed = validateTargetUrl(nextUrl)

                    val crossOrigin = !nextParsed.scheme.equals(currentParsed.scheme, ignoreCase = true) ||
                        !nextParsed.host.equals(currentParsed.host, ignoreCase = true) ||
                        nextParsed.port != currentParsed.port
                    if (crossOrigin) {
                        currentHeaders = currentHeaders.filterKeys { key ->
                            !key.equals(HttpHeaders.Authorization, ignoreCase = true) &&
                                !key.equals(HttpHeaders.ProxyAuthorization, ignoreCase = true) &&
                                !key.equals(HttpHeaders.Cookie, ignoreCase = true) &&
                                !key.equals(HttpHeaders.Host, ignoreCase = true)
                        }
                    }

                    val shouldSwitchToGet = (hopResult.statusCode == 303 &&
                        currentMethod != HttpMethod.GET &&
                        currentMethod != HttpMethod.HEAD) ||
                        ((hopResult.statusCode == 301 || hopResult.statusCode == 302) &&
                            currentMethod == HttpMethod.POST)
                    if (shouldSwitchToGet) {
                        currentMethod = HttpMethod.GET
                        currentBody = null
                        currentMultipart = emptyList()
                        currentHeaders = currentHeaders.filterKeys { key ->
                            !key.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                                !key.equals(HttpHeaders.ContentLength, ignoreCase = true) &&
                                !key.equals(HttpHeaders.ContentEncoding, ignoreCase = true) &&
                                !key.equals(HttpHeaders.TransferEncoding, ignoreCase = true)
                        }
                    }

                    currentUrl = nextUrl
                    currentParsed = nextParsed
                }
            }
        }
    }

    private fun validateTargetUrl(rawUrl: String): ParsedHttpUrl {
        val parsed = try {
            parseHttpUrl(rawUrl)
        } catch (e: IllegalArgumentException) {
            throw SecurityException(e.message ?: "Invalid URL: '$rawUrl'", e)
        }

        if (parsed.scheme !in ALLOWED_SCHEMES) {
            throw SecurityException(
                "Blocked network request with disallowed URL scheme '${parsed.scheme}'; only http and https are allowed"
            )
        }

        if (parsed.host.contains("..")) {
            throw SecurityException("Blocked network request with malformed host '${parsed.host}'")
        }

        if (allowPrivateNetworkEgress) {
            return parsed
        }

        val normalizedHost = parsed.host.lowercase().removeSuffix(".")
        if (isBlockedHostname(normalizedHost)) {
            throw SecurityException(
                "Blocked egress to restricted internal host '${parsed.host}'"
            )
        }

        val literalIp = parseIpLiteral(parsed.host)
        if (literalIp != null) {
            if (isBlockedNetworkAddress(literalIp)) {
                throw SecurityException(
                    "Blocked egress to private, loopback, or link-local IP address '${parsed.host}'"
                )
            }
            return parsed
        }

        val resolvedAddresses = when {
            hostAddressResolver != null -> hostAddressResolver.invoke(parsed.host)
            isMockEngine -> return parsed
            else -> try {
                resolveHostIpAddresses(parsed.host)
            } catch (e: Exception) {
                throw SecurityException(
                    "Failed to resolve host '${parsed.host}' during egress validation: ${e.message}",
                    e
                )
            }
        }

        if (resolvedAddresses.isEmpty()) {
            throw SecurityException("Host '${parsed.host}' resolved to no IP addresses")
        }
        for (address in resolvedAddresses) {
            if (isBlockedNetworkAddress(address)) {
                throw SecurityException(
                    "Blocked egress to host '${parsed.host}' resolving to restricted IP address '$address'"
                )
            }
        }
        return parsed
    }

    private fun isBlockedHostname(normalizedHost: String): Boolean {
        if (normalizedHost.isEmpty()) return true
        if (normalizedHost in BLOCKED_HOSTNAMES) return true
        return normalizedHost.endsWith(".localhost") || normalizedHost.endsWith(".localdomain")
    }

    private suspend fun readResponseBytesCapped(
        response: io.ktor.client.statement.HttpResponse,
        maxBytes: Long
    ): ByteArray {
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes) {
            throw IllegalStateException(
                "HTTP response Content-Length ($contentLength bytes) exceeds maximum allowed limit ($maxBytes bytes)"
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
                        "HTTP response body exceeded maximum allowed limit ($maxBytes bytes)"
                    )
                }
                buffer.write(chunk, 0, read)
            }
        }
        return buffer.readByteArray()
    }

    private fun buildSanitizedMultipart(parts: List<MultipartPart>): MultiPartFormDataContent {
        return MultiPartFormDataContent(
            formData {
                parts.forEach { part ->
                    val sanitizedName = sanitizeMultipartParam(part.name)
                    val sanitizedFilename = part.filename?.let { sanitizeMultipartParam(it) }
                    val disposition = buildContentDisposition(sanitizedName, sanitizedFilename)
                    val partHeaders = Headers.build {
                        append(HttpHeaders.ContentDisposition, disposition)
                        val sanitizedContentType = part.contentType?.let { sanitizeHeaderValue(it) }
                        if (!sanitizedContentType.isNullOrBlank()) {
                            append(HttpHeaders.ContentType, sanitizedContentType)
                        }
                    }
                    append(sanitizedName, part.data, partHeaders)
                }
            }
        )
    }

    private fun sanitizeRequestHeaders(headers: Map<String, String>): Map<String, String> {
        val sanitized = LinkedHashMap<String, String>(headers.size)
        for ((name, value) in headers) {
            if (name.isBlank() || name.any { it.code <= 0x20 || it.code == 0x7F || it == ':' }) {
                throw SecurityException("Invalid HTTP header name: '$name'")
            }
            sanitized[name] = sanitizeHeaderValue(value)
        }
        return sanitized
    }

    private fun HttpMethod.toKtorMethod(): io.ktor.http.HttpMethod = when (this) {
        HttpMethod.GET -> io.ktor.http.HttpMethod.Get
        HttpMethod.POST -> io.ktor.http.HttpMethod.Post
        HttpMethod.PUT -> io.ktor.http.HttpMethod.Put
        HttpMethod.PATCH -> io.ktor.http.HttpMethod.Patch
        HttpMethod.DELETE -> io.ktor.http.HttpMethod.Delete
        HttpMethod.HEAD -> io.ktor.http.HttpMethod.Head
    }

    private fun recordTransfer(bytesRead: Long, bytesWritten: Long, startTimeMs: Long) {
        val durationMs = (Clock.System.now().toEpochMilliseconds() - startTimeMs).coerceAtLeast(1L)
        val throughput = ((bytesRead + bytesWritten) * 1000L) / durationMs
        tracker.recordNetworkUsage(
            read = bytesRead,
            written = bytesWritten,
            throughputBytesPerSec = throughput
        )
    }

    private sealed interface HopOutcome {
        data class Completed(val response: HttpResponse) : HopOutcome
        data class Redirect(val statusCode: Int, val location: String) : HopOutcome
    }

    companion object {
        const val DEFAULT_MAX_RESPONSE_BYTES: Long = 50L * 1024L * 1024L
        const val DEFAULT_MAX_REDIRECTS: Int = 5
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000L
        private const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 15_000L
        private const val DEFAULT_SOCKET_TIMEOUT_MS: Long = 30_000L
        private const val STREAM_BUFFER_SIZE: Int = 16_384
        private const val MOCK_ENGINE_CLASS_NAME = "io.ktor.client.engine.mock.MockEngine"
        private val ALLOWED_SCHEMES = setOf("http", "https")
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val BLOCKED_HOSTNAMES = setOf(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback",
            "metadata",
            "metadata.google.internal",
            "metadata.goog",
            "host.docker.internal",
            "gateway.docker.internal"
        )

        /**
         * Strips CR, LF, and other ASCII control characters and escapes backslashes and
         * double-quotes for safe inclusion inside a quoted `Content-Disposition` parameter.
         */
        internal fun sanitizeMultipartParam(value: String): String {
            val sb = StringBuilder(value.length)
            for (ch in value) {
                when {
                    ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F -> continue
                    ch == '\\' -> sb.append("\\\\")
                    ch == '"' -> sb.append("\\\"")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        internal fun buildContentDisposition(sanitizedName: String, sanitizedFilename: String?): String {
            return if (sanitizedFilename != null) {
                "form-data; name=\"$sanitizedName\"; filename=\"$sanitizedFilename\""
            } else {
                "form-data; name=\"$sanitizedName\""
            }
        }

        internal fun sanitizeHeaderValue(value: String): String {
            val sb = StringBuilder(value.length)
            for (ch in value) {
                if (ch == '\r' || ch == '\n' || ch == '\u0000' || (ch.code < 0x20 && ch != '\t') || ch.code == 0x7F) {
                    continue
                }
                sb.append(ch)
            }
            return sb.toString()
        }
    }
}
