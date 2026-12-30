package org.wip.plugintoolkit.core.update

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.utils.FileUtils
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateServiceTest {

    private val expectedSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private fun createService(pinnedPublicKey: String? = null): UpdateService {
        val mockEngine = MockEngine { respondOk("{}") }
        return UpdateService(
            client = HttpClient(mockEngine),
            appConfig = null,
            pinnedReleasePublicKey = pinnedPublicKey
        )
    }

    private fun generateRsaKeyPairAndSign(payload: String): Pair<String, String> {
        val keyGen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = keyGen.generateKeyPair()
        val pubBase64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(pair.private)
            update(payload.toByteArray(Charsets.UTF_8))
        }.sign()
        val sigBase64 = Base64.getEncoder().encodeToString(sig)
        return pubBase64 to sigBase64
    }

    private fun currentPlatformInstallerName(): String = when {
        FileUtils.isWindows -> "PluginToolkit-99.0.0.msi"
        FileUtils.isLinux -> "PluginToolkit-99.0.0.AppImage"
        FileUtils.isMac -> "PluginToolkit-99.0.0.dmg"
        else -> "PluginToolkit-99.0.0.msi"
    }

    @Test
    fun `isNewer handles stable and alpha pre-release versions`() {
        val service = createService()

        assertTrue(service.isNewer("4.1.0-alpha01", "4.0.0"))
        assertTrue(service.isNewer("4.1.0-alpha02", "4.1.0-alpha01"))
        assertTrue(service.isNewer("4.1.0-beta01", "4.1.0-alpha05"))
        assertTrue(service.isNewer("4.1.0", "4.1.0-alpha01"))

        assertFalse(service.isNewer("4.1.0-alpha01", "4.1.0-alpha01"))
        assertFalse(service.isNewer("4.0.0", "4.1.0-alpha01"))
        assertFalse(service.isNewer("4.1.0-alpha01", "4.1.0"))
    }

    @Test
    fun `extractVersion extracts stable and pre-release suffixes without installer labels`() {
        val service = createService()

        assertEquals("4.1.0-alpha01", service.extractVersion("PluginToolkit-4.1.0-alpha01-setup.exe"))
        assertEquals("4.1.0-beta2", service.extractVersion("PluginToolkit-4.1.0-beta2.msi"))
        assertEquals("4.1.0-rc.1", service.extractVersion("PluginToolkit-4.1.0-rc.1.AppImage"))
        assertEquals("4.0.0", service.extractVersion("PluginToolkit-4.0.0-windows-x64.exe"))
        assertNull(service.extractVersion("PluginToolkit-installer.exe"))
    }

    @Test
    fun `findBestAsset matches macOS dmg and returns null on unknown OS instead of firstOrNull`() {
        val service = createService()
        val assets = listOf(
            GithubAsset("SHA256SUMS", "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/SHA256SUMS", 100),
            GithubAsset("PluginToolkit-99.0.0.dmg", "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/PluginToolkit-99.0.0.dmg", 1000),
            GithubAsset("PluginToolkit-99.0.0.msi", "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/PluginToolkit-99.0.0.msi", 2000),
            GithubAsset("PluginToolkit-99.0.0.AppImage", "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/PluginToolkit-99.0.0.AppImage", 3000)
        )

        assertEquals("PluginToolkit-99.0.0.dmg", service.findBestAsset(assets, isWindows = false, isLinux = false, isMac = true)?.name)
        assertEquals("PluginToolkit-99.0.0.msi", service.findBestAsset(assets, isWindows = true, isLinux = false, isMac = false)?.name)
        assertEquals("PluginToolkit-99.0.0.AppImage", service.findBestAsset(assets, isWindows = false, isLinux = true, isMac = false)?.name)
        assertNull(service.findBestAsset(assets, isWindows = false, isLinux = false, isMac = false))
    }

    @Test
    fun `checkForUpdates verifies signed SHA256 manifest and populates checksum`() = runTest {
        val installerName = currentPlatformInstallerName()
        val manifestText = "$expectedSha256  $installerName\n"
        val (pubKey, sigBase64) = generateRsaKeyPairAndSign(manifestText)
        val base = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0"

        val releaseJson = """
            {
              "tag_name": "v99.0.0",
              "name": "Release 99.0.0",
              "body": "Signed release notes",
              "assets": [
                { "name": "$installerName", "browser_download_url": "$base/$installerName", "size": 4096 },
                { "name": "SHA256SUMS", "browser_download_url": "$base/SHA256SUMS", "size": ${manifestText.length} },
                { "name": "SHA256SUMS.sig", "browser_download_url": "$base/SHA256SUMS.sig", "size": ${sigBase64.length} }
              ]
            }
        """.trimIndent()

        val client = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                UpdateSecurity.RELEASES_LATEST_URL -> respond(
                    content = releaseJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                "$base/SHA256SUMS" -> respondOk(manifestText)
                "$base/SHA256SUMS.sig" -> respondOk(sigBase64)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        val service = UpdateService(client = client, appConfig = null, pinnedReleasePublicKey = pubKey)
        val update = service.checkForUpdates()
        assertNotNull(update)
        assertEquals("99.0.0", update.version)
        assertEquals(installerName, update.fileName)
        assertEquals(expectedSha256, update.checksum)
    }

    @Test
    fun `checkForUpdates fails closed when pinned key missing or manifest signature invalid`() = runTest {
        val installerName = currentPlatformInstallerName()
        val manifestText = "$expectedSha256  $installerName\n"
        val (pubKey, _) = generateRsaKeyPairAndSign(manifestText)
        val (_, wrongSigBase64) = generateRsaKeyPairAndSign("tampered-manifest")
        val base = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0"

        val releaseJson = """
            {
              "tag_name": "v99.0.0",
              "name": "Release 99.0.0",
              "body": "Notes",
              "assets": [
                { "name": "$installerName", "browser_download_url": "$base/$installerName", "size": 4096 },
                { "name": "SHA256SUMS", "browser_download_url": "$base/SHA256SUMS", "size": ${manifestText.length} },
                { "name": "SHA256SUMS.sig", "browser_download_url": "$base/SHA256SUMS.sig", "size": ${wrongSigBase64.length} }
              ]
            }
        """.trimIndent()

        fun createMockClient(): HttpClient = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                UpdateSecurity.RELEASES_LATEST_URL -> respond(
                    content = releaseJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                "$base/SHA256SUMS" -> respondOk(manifestText)
                "$base/SHA256SUMS.sig" -> respondOk(wrongSigBase64)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        val noKeyService = UpdateService(client = createMockClient(), appConfig = null, pinnedReleasePublicKey = null)
        assertNull(noKeyService.checkForUpdates())

        val badSigService = UpdateService(client = createMockClient(), appConfig = null, pinnedReleasePublicKey = pubKey)
        assertNull(badSigService.checkForUpdates())
    }

    @Test
    fun `downloadUpdate rejects untrusted URLs and unsafe filenames`() = runTest {
        val service = createService()

        val httpResult = service.downloadUpdate(
            UpdateInfo(
                version = "99.0.0",
                changelog = null,
                downloadUrl = "http://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/app.msi",
                fileName = "app.msi",
                size = 10,
                checksum = expectedSha256
            ),
            destinationPath = "unused.msi"
        )
        assertTrue(httpResult.isFailure)

        val traversalResult = service.downloadUpdate(
            UpdateInfo(
                version = "99.0.0",
                changelog = null,
                downloadUrl = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/app.msi",
                fileName = "../evil.msi",
                size = 10,
                checksum = expectedSha256
            ),
            destinationPath = "unused.msi"
        )
        assertTrue(traversalResult.isFailure)
    }

    @Test
    fun `trusted URL validation rejects spoofing and accepts GitHub release domains`() {
        assertTrue(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v5.0.0/PluginToolkit-5.0.0.msi"
            )
        )
        assertTrue(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-2e65be/asset"
            )
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "http://github.com/Wip-Sama/plugin-toolkit/releases/download/v5.0.0/app.msi"
            )
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://github.com@evil.com/Wip-Sama/plugin-toolkit/releases/download/v5.0.0/app.msi"
            )
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://github.com/other-owner/other-repo/releases/download/v5.0.0/app.msi"
            )
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl("file:///etc/passwd")
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://api.github.com/repos/attacker/other-repo/releases/assets/123"
            )
        )
        assertFalse(
            UpdateSecurity.isTrustedReleaseDownloadUrl(
                "https://github.com/Wip-Sama/plugin-toolkit/releases/%2e%2e/%2e%2e/evil/repo/releases/download/v1/app.msi"
            )
        )
        assertTrue(
            UpdateSecurity.isTrustedReleaseDownloadUrl(UpdateSecurity.RELEASES_LATEST_URL)
        )
    }

    @Test
    fun `parseSha256Manifest rejects conflicting duplicate filename entries`() {
        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)
        val manifest = """
            $digestA  PluginToolkit-99.0.0.msi
            $digestB  plugintoolkit-99.0.0.msi
            $digestA  clean.dmg
        """.trimIndent()

        val parsed = UpdateSecurity.parseSha256Manifest(manifest)
        assertNull(parsed["PluginToolkit-99.0.0.msi"])
        assertNull(parsed["plugintoolkit-99.0.0.msi"])
        assertEquals(digestA, parsed["clean.dmg"])
    }

    @Test
    fun `downloadUpdate validates redirect hops and never contacts untrusted redirect targets`() = runTest {
        val tempDir = createTempDirectory("update-redirect-test-").toFile()
        try {
            val trustedStart = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/app.msi"
            val trustedFinal = "https://objects.githubusercontent.com/github-production-release-asset-1/app.msi"
            val evilTarget = "https://evil.example.com/malware.msi"

            // Case 1: Trusted hop github.com -> objects.githubusercontent.com succeeds
            val allowedClient = HttpClient(MockEngine { request ->
                when (request.url.toString()) {
                    trustedStart -> respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, trustedFinal)
                    )
                    trustedFinal -> respondOk("trusted-installer-bytes")
                    else -> respond("Unexpected", HttpStatusCode.NotFound)
                }
            })
            val allowedDest = File(tempDir, "ok.msi")
            val okResult = UpdateService(client = allowedClient).downloadUpdate(
                UpdateInfo("99.0.0", null, trustedStart, "app.msi", 23L, expectedSha256),
                destinationPath = allowedDest.absolutePath
            )
            assertTrue(okResult.isSuccess)
            assertEquals("trusted-installer-bytes", allowedDest.readText())

            // Case 2: Untrusted redirect github.com -> evil.example.com is blocked BEFORE contacting evil.example.com
            val contactedUrls = mutableListOf<String>()
            val evilRedirectClient = HttpClient(MockEngine { request ->
                contactedUrls.add(request.url.toString())
                when (request.url.toString()) {
                    trustedStart -> respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, evilTarget)
                    )
                    evilTarget -> respondOk("evil-payload")
                    else -> respond("Not found", HttpStatusCode.NotFound)
                }
            })
            val blockedDest = File(tempDir, "blocked.msi")
            val blockedResult = UpdateService(client = evilRedirectClient).downloadUpdate(
                UpdateInfo("99.0.0", null, trustedStart, "app.msi", 12L, expectedSha256),
                destinationPath = blockedDest.absolutePath
            )
            assertTrue(blockedResult.isFailure)
            assertFalse(blockedDest.exists())
            assertFalse(contactedUrls.contains(evilTarget), "Untrusted redirect target must never be requested")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `findChecksumManifestAsset prefers signed SHA256SUMS over earlier unsigned sha256 asset`() = runTest {
        val installerName = currentPlatformInstallerName()
        val manifestText = "$expectedSha256  $installerName\n"
        val (pubKey, sigBase64) = generateRsaKeyPairAndSign(manifestText)
        val base = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0"

        val releaseJson = """
            {
              "tag_name": "v99.0.0",
              "name": "Release 99.0.0",
              "body": "Notes",
              "assets": [
                { "name": "other-platform.dmg.sha256", "browser_download_url": "$base/other-platform.dmg.sha256", "size": 90 },
                { "name": "$installerName", "browser_download_url": "$base/$installerName", "size": 4096 },
                { "name": "SHA256SUMS", "browser_download_url": "$base/SHA256SUMS", "size": ${manifestText.length} },
                { "name": "SHA256SUMS.sig", "browser_download_url": "$base/SHA256SUMS.sig", "size": ${sigBase64.length} }
              ]
            }
        """.trimIndent()

        val client = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                UpdateSecurity.RELEASES_LATEST_URL -> respond(
                    content = releaseJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                "$base/SHA256SUMS" -> respondOk(manifestText)
                "$base/SHA256SUMS.sig" -> respondOk(sigBase64)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        val service = UpdateService(client = client, appConfig = null, pinnedReleasePublicKey = pubKey)
        val update = service.checkForUpdates()
        assertNotNull(update)
        assertEquals(expectedSha256, update.checksum)
    }

    @Test
    fun `downloadUpdate aborts and cleans up staging file when response exceeds declared size`() = runTest {
        val tempDir = createTempDirectory("update-sizecap-test-").toFile()
        try {
            val url = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v99.0.0/app.msi"
            val oversizedBody = "x".repeat(64)
            val client = HttpClient(MockEngine { respondOk(oversizedBody) })
            val dest = File(tempDir, "app.msi")

            val result = UpdateService(client = client).downloadUpdate(
                UpdateInfo("99.0.0", null, url, "app.msi", size = 16L, checksum = expectedSha256),
                destinationPath = dest.absolutePath
            )
            assertTrue(result.isFailure)
            assertFalse(dest.exists())
            assertFalse(File("${dest.absolutePath}.part").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
