package org.wip.plugintoolkit.features.plugin.logic

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.readByteArray
import org.wip.plugintoolkit.api.HttpMethod
import org.wip.plugintoolkit.api.HttpRequest
import org.wip.plugintoolkit.api.MultipartPart
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TrackedPluginNetworkClientHardeningTest {

    @Test
    fun `blocks non-http schemes and loopback link-local RFC1918 and obfuscated IP targets`() = runTest {
        val requestsReachedEngine = AtomicInteger(0)
        val mockEngine = MockEngine {
            requestsReachedEngine.incrementAndGet()
            respond("should-never-run", HttpStatusCode.OK)
        }

        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker()
        )

        val blockedUrls = listOf(
            "file:///etc/passwd",
            "ftp://example.com/file.bin",
            "gopher://example.com/1",
            "http://localhost/admin",
            "http://sub.localhost/secret",
            "http://127.0.0.1:8080/internal",
            "http://0.0.0.0/internal",
            "http://10.0.0.5/private",
            "http://172.16.10.20/private",
            "http://192.168.1.1/router",
            "http://169.254.169.254/latest/meta-data/",
            "http://metadata.google.internal/computeMetadata/v1/",
            "http://[::1]:8080/loopback",
            "http://[::ffff:127.0.0.1]/mapped",
            "http://[fe80::1]/link-local",
            "http://[fc00::1]/ula",
            "http://2130706433/decimal-loopback",
            "http://0177.0.0.1/octal-loopback",
            "http://0x7f000001/hex-loopback",
            "http://127.1/short-loopback"
        )

        for (url in blockedUrls) {
            assertFailsWith<SecurityException>("Expected get('$url') to throw SecurityException") {
                networkClient.get(url)
            }
            val resp = networkClient.request(HttpRequest(url = url, method = HttpMethod.GET))
            assertEquals(0, resp.statusCode, "Expected request('$url') to be blocked")
            assertNotNull(resp.errorMessage)
        }

        assertEquals(0, requestsReachedEngine.get(), "Blocked SSRF requests must never reach the HTTP engine")
    }

    @Test
    fun `blocks DNS rebinding to private or metadata IP addresses`() = runTest {
        val requestsReachedEngine = AtomicInteger(0)
        val mockEngine = MockEngine {
            requestsReachedEngine.incrementAndGet()
            respond("ok", HttpStatusCode.OK)
        }

        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker(),
            hostAddressResolver = { host ->
                when (host) {
                    "rebind-loopback.example" -> listOf("127.0.0.1")
                    "rebind-metadata.example" -> listOf("93.184.216.34", "169.254.169.254")
                    "public.example" -> listOf("93.184.216.34")
                    else -> emptyList()
                }
            }
        )

        assertFailsWith<SecurityException> {
            networkClient.get("https://rebind-loopback.example/data")
        }
        assertFailsWith<SecurityException> {
            networkClient.get("https://rebind-metadata.example/data")
        }
        assertEquals(0, requestsReachedEngine.get())

        val okBytes = networkClient.get("https://public.example/data")
        assertEquals("ok", okBytes.decodeToString())
        assertEquals(1, requestsReachedEngine.get())
    }

    @Test
    fun `blocks HTTP redirects to loopback metadata or disallowed schemes and strips auth on cross-origin redirect`() = runTest {
        val seenUrls = mutableListOf<String>()
        var forwardedAuthOnTarget: String? = null

        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            seenUrls.add(url)
            when (url) {
                "https://public.example/to-loopback" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://127.0.0.1:9999/secret")
                )
                "https://public.example/to-metadata" -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data/")
                )
                "https://public.example/to-file" -> respond(
                    content = "",
                    status = HttpStatusCode.MovedPermanently,
                    headers = headersOf(HttpHeaders.Location, "file:///etc/passwd")
                )
                "https://public.example/loop" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://public.example/loop")
                )
                "https://origin-a.example/start" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://origin-b.example/final")
                )
                "https://origin-b.example/final" -> {
                    forwardedAuthOnTarget = request.headers[HttpHeaders.Authorization]
                    respond("redirected-ok", HttpStatusCode.OK)
                }
                else -> respond("unexpected", HttpStatusCode.NotFound)
            }
        }

        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker(),
            maxRedirects = 3
        )

        assertFailsWith<SecurityException> { networkClient.get("https://public.example/to-loopback") }
        assertFailsWith<SecurityException> { networkClient.get("https://public.example/to-metadata") }
        assertFailsWith<SecurityException> { networkClient.get("https://public.example/to-file") }
        assertFailsWith<SecurityException> { networkClient.get("https://public.example/loop") }

        assertFalse(seenUrls.any { it.contains("127.0.0.1") }, "Redirect target 127.0.0.1 must never be requested")
        assertFalse(seenUrls.any { it.contains("169.254.169.254") }, "Redirect target metadata IP must never be requested")
        assertFalse(seenUrls.any { it.startsWith("file:") }, "Redirect target file:// must never be requested")

        // Legitimate cross-origin public redirect succeeds and strips Authorization header
        val resp = networkClient.request(
            HttpRequest(
                url = "https://origin-a.example/start",
                method = HttpMethod.GET,
                headers = mapOf(HttpHeaders.Authorization to "Bearer super-secret")
            )
        )
        assertEquals(200, resp.statusCode)
        assertEquals("redirected-ok", resp.bodyAsText())
        assertEquals(null, forwardedAuthOnTarget, "Authorization header must be stripped on cross-origin redirect")
    }

    @Test
    fun `real localhost socket is blocked by default and allowed only when allowPrivateNetworkEgress is opted in`() = runTest {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = "hello-local"
                    val httpResp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    socket.getOutputStream().write(httpResp.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Socket closed during teardown
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val cioClient = HttpClient(CIO)
        try {
            val localUrl = "http://127.0.0.1:${server.localPort}/ping"

            val strictClient = TrackedPluginNetworkClient(
                httpClient = cioClient,
                tracker = ResourceUsageTracker(),
                allowPrivateNetworkEgress = false
            )
            assertFailsWith<SecurityException>("Default config must block real localhost connections") {
                strictClient.get(localUrl)
            }

            val optInClient = TrackedPluginNetworkClient(
                httpClient = cioClient,
                tracker = ResourceUsageTracker(),
                allowPrivateNetworkEgress = true
            )
            val body = optInClient.getText(localUrl)
            assertEquals("hello-local", body)
        } finally {
            cioClient.close()
            server.close()
        }
    }

    @Test
    fun `multipart Content-Disposition strips CR LF and escapes quotes and backslashes on wire`() = runTest {
        var capturedMultipart: MultiPartFormDataContent? = null
        val mockEngine = MockEngine { request ->
            capturedMultipart = request.body as? MultiPartFormDataContent
            respond("uploaded", HttpStatusCode.OK)
        }

        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker()
        )

        val resp = networkClient.request(
            HttpRequest(
                url = "https://api.example.com/upload",
                method = HttpMethod.POST,
                multipartParts = listOf(
                    MultipartPart(
                        name = "field\"\r\nX-Injected: evil",
                        data = "payload".encodeToByteArray(),
                        filename = "a\"b\\c\r\nEvil-Header: injected.png",
                        contentType = "image/png\r\nX-Evil-CT: bad"
                    )
                )
            )
        )
        assertEquals(200, resp.statusCode)
        val content = capturedMultipart
        assertNotNull(content, "Expected MultiPartFormDataContent")

        val wireChannel = ByteChannel(autoFlush = true)
        val writerJob = launch(Dispatchers.Default) {
            content.writeTo(wireChannel)
            wireChannel.close()
        }
        val wireText = wireChannel.readBuffer().readByteArray().decodeToString()
        writerJob.join()

        assertFalse(wireText.contains("\r\nX-Injected:"), "CR/LF header injection in part.name must be stripped")
        assertFalse(wireText.contains("\r\nEvil-Header:"), "CR/LF header injection in part.filename must be stripped")
        assertFalse(wireText.contains("\r\nX-Evil-CT:"), "CR/LF header injection in part.contentType must be stripped")
        assertTrue(
            wireText.contains("name=\"field\\\"X-Injected: evil\""),
            "Quotes in part.name must be escaped and CR/LF stripped; got:\n$wireText"
        )
        assertTrue(
            wireText.contains("filename=\"a\\\"b\\\\cEvil-Header: injected.png\""),
            "Quotes and backslashes in part.filename must be escaped and CR/LF stripped; got:\n$wireText"
        )
    }

    @Test
    fun `enforces streaming response byte cap for both Content-Length and unbounded responses`() = runTest {
        val largePayload = ByteArray(4096) { 0x5A }
        val mockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/with-length" -> respond(
                    content = largePayload,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentLength, largePayload.size.toString())
                )
                "/without-length" -> respond(
                    content = largePayload,
                    status = HttpStatusCode.OK
                )
                else -> respond("small", HttpStatusCode.OK)
            }
        }

        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker(),
            maxResponseBytes = 512L
        )

        assertFailsWith<IllegalStateException>("Oversized Content-Length must be rejected before buffering") {
            networkClient.get("https://api.example.com/with-length")
        }
        assertFailsWith<IllegalStateException>("Oversized streamed body must be aborted at byte cap") {
            networkClient.get("https://api.example.com/without-length")
        }

        val reqResp = networkClient.request(
            HttpRequest(url = "https://api.example.com/without-length", method = HttpMethod.GET)
        )
        assertEquals(0, reqResp.statusCode)
        assertTrue(reqResp.errorMessage?.contains("exceeded maximum allowed limit") == true)

        assertEquals("small", networkClient.getText("https://api.example.com/small"))
    }

    @Test
    fun `blocks malformed double-dot hostnames even under MockEngine`() = runTest {
        val requestsReachedEngine = AtomicInteger(0)
        val mockEngine = MockEngine {
            requestsReachedEngine.incrementAndGet()
            respond("should-never-run", HttpStatusCode.OK)
        }
        val networkClient = TrackedPluginNetworkClient(
            httpClient = HttpClient(mockEngine),
            tracker = ResourceUsageTracker()
        )

        val malformedUrls = listOf(
            "http://93.184.216.34../test",
            "http://127.0.0.1../test",
            "https://example..com/test"
        )
        for (url in malformedUrls) {
            assertFailsWith<SecurityException>("Malformed double-dot host '$url' must be rejected") {
                networkClient.get(url)
            }
        }
        assertEquals(0, requestsReachedEngine.get())
    }
}
