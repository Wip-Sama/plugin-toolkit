package org.wip.plugintoolkit.features.plugin.logic

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.koin.core.module.Module
import org.koin.dsl.module
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.HttpMethod
import org.wip.plugintoolkit.api.HttpRequest
import org.wip.plugintoolkit.api.ManifestLoader
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignedProbeModuleProvider : PluginModuleProvider {
    override fun getKoinModule(settings: Map<String, JsonElement>): Module = module {
        single<PluginEntry> { SignedProbePluginEntry() }
    }
}

class SignedProbeStubProcessor : DataProcessor {
    override suspend fun process(
        request: PluginRequest,
        context: PluginContext
    ): ExecutionResult = ExecutionResult.Success(PluginResponse(result = JsonNull))
}

class SignedProbePluginEntry : PluginEntry {
    override fun getManifest(): Result<PluginManifest> = runCatching {
        ManifestLoader.loadFromResources(SignedProbePluginEntry::class.java)
    }

    override fun getProcessor(): Result<DataProcessor> = Result.success(SignedProbeStubProcessor())
    override fun setDebug(isDebug: Boolean) {}
}

class W2B1AuditRegressionTest {

    private lateinit var tempDir: File
    private lateinit var pluginsDir: File

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private class FakeSettingsPersistence(
        var settings: AppSettings = AppSettings(),
        private val settingsDir: String
    ) : SettingsPersistence {
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = settingsDir
        override fun getJobsDir(): String = "$settingsDir/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("w2b1_audit_regression_").toFile()
        pluginsDir = File(tempDir, "plugins").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        PluginLoader.unloadAll()
        unmockkAll()
        deleteFileOrDirectoryQuietly(tempDir.absolutePath)
    }

    private fun jdkTool(name: String): String {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name", "").lowercase().contains("win")
        val exeName = if (isWin) "$name.exe" else name
        val binFile = File(File(javaHome, "bin"), exeName)
        assertTrue(binFile.exists(), "Expected JDK tool at ${binFile.absolutePath}")
        return binFile.absolutePath
    }

    private fun runTool(vararg args: String) {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "Tool failed (${args.joinToString(" ")}):\n$output")
    }

    private fun generateRsaKeystore(name: String): Triple<File, String, String> {
        val keystore = File(tempDir, "$name.p12")
        val alias = "key-$name"
        val pass = "changeit123"
        runTool(
            jdkTool("keytool"), "-genkeypair",
            "-storetype", "PKCS12",
            "-keystore", keystore.absolutePath,
            "-storepass", pass, "-keypass", pass,
            "-alias", alias,
            "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=Probe-$name, O=PluginToolkit, C=US",
            "-validity", "365"
        )
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystore).use { ks.load(it, pass.toCharArray()) }
        val cert = ks.getCertificate(alias)
        val pemCert = buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            Base64.getEncoder().encodeToString(cert.encoded).chunked(64).forEach { appendLine(it) }
            appendLine("-----END CERTIFICATE-----")
        }
        return Triple(keystore, alias, pemCert)
    }

    private fun signJar(jarFile: File, keystore: File, alias: String) {
        runTool(
            jdkTool("jarsigner"),
            "-keystore", keystore.absolutePath,
            "-storepass", "changeit123",
            "-keypass", "changeit123",
            "-digestalg", "SHA-256",
            "-sigalg", "SHA256withRSA",
            jarFile.absolutePath,
            alias
        )
    }

    private fun createBasicJar(target: File, pkg: String, payload: String = "v1"): File {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        }
        JarOutputStream(FileOutputStream(target), manifest).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/manifest.json"))
            jos.write(
                """{"manifestVersion":"1.0","plugin":{"id":"$pkg","name":"Probe","version":"1.0.0","description":"desc"},"requirements":{"minMemoryMb":0,"minExecutionTimeMs":0}}""".toByteArray()
            )
            jos.closeEntry()
            jos.putNextEntry(JarEntry("payload.txt"))
            jos.write(payload.toByteArray())
            jos.closeEntry()
        }
        return target
    }

    @Test
    fun `attack 1 - PluginSecurity rejects backslash META-INF signature exemption bypass and PEM comments`() {
        val (ks, alias, pemCert) = generateRsaKeystore("backslash")
        val signedJar = createBasicJar(File(tempDir, "signed.jar"), "org.probe.sec")
        signJar(signedJar, ks, alias)
        assertTrue(PluginSecurity.verify(signedJar.absolutePath, pemCert))

        // Inject unsigned entry with backslash under META-INF/
        val backslashJar = File(tempDir, "backslash-injected.jar")
        JarFile(signedJar).use { inputJar ->
            JarOutputStream(FileOutputStream(backslashJar)).use { out ->
                val entries = inputJar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    out.putNextEntry(JarEntry(entry.name))
                    if (!entry.isDirectory) {
                        inputJar.getInputStream(entry).use { it.copyTo(out) }
                    }
                    out.closeEntry()
                }
                out.putNextEntry(JarEntry("META-INF/sub\\payload.RSA"))
                out.write("unsigned-backslash-payload".toByteArray())
                out.closeEntry()
            }
        }
        assertFalse(
            PluginSecurity.verify(backslashJar.absolutePath, pemCert),
            "Unsigned META-INF/sub\\payload.RSA with backslash must be rejected"
        )

        // PEM certificate with leading Bag Attributes / OpenSSL text or chained certificate
        val pemWithLeadingComments = "Bag Attributes\n    friendlyName: mykey\n$pemCert\n$pemCert"
        assertTrue(
            PluginSecurity.verify(signedJar.absolutePath, pemWithLeadingComments),
            "PEM certificate with leading comments or chain must still parse leaf certificate"
        )

        // Windows reserved names and illegal folder segment whitespace rejected
        assertFalse(PluginPathValidation.isValidPackageId("CON"))
        assertFalse(PluginPathValidation.isValidPlainFileName("NUL.jar"))
        assertFalse(PluginPathValidation.isValidRelativeFolder("plugins /sub"))
        assertFailsWith<SecurityException> {
            assertPathContainedIn(tempDir.absolutePath, "${tempDir.absolutePath}/evil.jar:ads")
        }
    }

    @Test
    fun `attack 7 - TrackedPluginNetworkClient handles 307 308 POST redirects and blocks scheme-relative and zone-id redirects`() = runTest {
        var received307Body: String? = null
        var received307Method: String? = null
        val seenUrls = mutableListOf<String>()

        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            seenUrls.add(url)
            when (url) {
                "https://public.example/post-307" -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "https://public.example/post-307-target")
                )
                "https://public.example/post-307-target" -> {
                    received307Method = request.method.value
                    received307Body = String((request.body as ByteArrayContent).bytes(), Charsets.UTF_8)
                    respond("preserved", HttpStatusCode.OK)
                }
                "https://public.example/post-308-ssrf" -> respond(
                    content = "",
                    status = HttpStatusCode.PermanentRedirect,
                    headers = headersOf(HttpHeaders.Location, "http://127.0.0.1:9000/internal")
                )
                "https://public.example/scheme-rel-ssrf" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "//127.0.0.1/secret")
                )
                "https://public.example/ipv6-zone-ssrf" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://[fe80::1%25eth0]/secret")
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val net = TrackedPluginNetworkClient(HttpClient(mockEngine), ResourceUsageTracker())

        val ok307 = net.postText("https://public.example/post-307", "payload-307")
        assertEquals("preserved", ok307)
        assertEquals("POST", received307Method)
        assertEquals("payload-307", received307Body)

        assertFailsWith<SecurityException> {
            net.postText("https://public.example/post-308-ssrf", "secret-body")
        }
        assertFailsWith<SecurityException> {
            net.get("https://public.example/scheme-rel-ssrf")
        }
        assertFailsWith<SecurityException> {
            net.get("https://public.example/ipv6-zone-ssrf")
        }
        assertFalse(seenUrls.any { it.contains("127.0.0.1") || it.contains("fe80") })
    }

    @Test
    fun `attack 8 - PluginInstaller preserves existing plugin on missing local JAR and emits monotonic progress`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), eq("pinned-key-1")) } returns true

        val jarFile = createBasicJar(File(tempDir, "good.jar"), "org.probe.local")
        val jarBytes = jarFile.readBytes()
        val mockEngine = MockEngine { request ->
            when {
                request.url.toString() == "https://repo.example/index.json" -> respond(
                    content = """{"name":"Repo","signPublicKey":"pinned-key-1","plugins":[{"name":"P","pkg":"org.probe.local","version":"1.0.0","fileName":"good.jar"}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                request.url.toString().endsWith(".jar") -> respond(
                    content = jarBytes,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentLength, jarBytes.size.toString())
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope, fs)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        val installer = PluginInstaller(registry, repoManager, lifecycleManager, settingsRepo, jobManager, client, fs)

        // Install valid local JAR first
        assertTrue(installer.installLocal(jarFile.absolutePath, pluginsDir.absolutePath).isSuccess)
        val installedJar = File(pluginsDir, "org.probe.local/good.jar")
        assertTrue(installedJar.exists())

        // Attempt local install from non-existent file must fail without deleting existing installed JAR
        val missingRes = installer.installLocal(File(tempDir, "does-not-exist.jar").absolutePath, pluginsDir.absolutePath)
        assertTrue(missingRes.isFailure)
        assertTrue(installedJar.exists(), "Failed installLocal with missing source must NOT delete pre-existing JAR")

        // Remote install progress callbacks must be strictly monotonic (never regress from 1.0 back to 0.90)
        repoManager.addRepository("https://repo.example/index.json")
        val remotePlugin = repoManager.plugins.value["https://repo.example/index.json"]!!.single()
        val progressValues = mutableListOf<Float>()
        val remoteRes = installer.installRemote(remotePlugin, pluginsDir.absolutePath) { p ->
            progressValues.add(p)
        }
        assertTrue(remoteRes.isSuccess)
        assertTrue(progressValues.size >= 2)
        for (i in 1 until progressValues.size) {
            assertTrue(
                progressValues[i] >= progressValues[i - 1],
                "Progress went backwards: $progressValues"
            )
        }
        assertEquals(1.0f, progressValues.last())
    }

    @Test
    fun `attack 2 - PluginScanner does not bless tampered repo JAR hash and LifecycleManager blocks unsigned swap in non-strict mode`() = runTest {
        val persistence = FakeSettingsPersistence(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = false)),
            settingsDir = tempDir.absolutePath
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        every { appConfig.PLUGINS_DIR_NAME } returns "plugins"
        every { appConfig.INSTALLED_PLUGINS_FILE_NAME } returns "installed_plugins.json"

        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val scanner = PluginScanner(registry, appConfig, fs)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)

        val pkg = "org.probe.tampered"
        val pluginDir = File(pluginsDir, pkg).apply { mkdirs() }
        val jarFile = File(pluginDir, "probe.jar")
        createBasicJar(jarFile, pkg, "good-v1")
        val originalSha = PluginSecurity.computeFileSha256(jarFile.absolutePath)!!

        PluginTrustStore.write(
            pluginDir = pluginDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = pkg,
                repoUrl = "https://repo.example/index.json",
                pinnedPublicKey = "pinned-key-a",
                pinnedKeyFingerprint = PluginSecurity.publicKeyFingerprint("pinned-key-a"),
                jarFileName = jarFile.name,
                jarSha256 = originalSha,
                jarSizeBytes = jarFile.length()
            ),
            fileSystem = fs
        )

        val installed = InstalledPlugin(
            pkg = pkg,
            name = "Probe",
            version = "1.0.0",
            installPath = pluginDir.absolutePath.replace('\\', '/'),
            jarFileName = jarFile.name,
            repoUrl = "https://repo.example/index.json",
            isEnabled = true,
            isValidated = true,
            status = PluginLifecycleStatus.VALIDATED
        )
        File(pluginsDir, "installed_plugins.json").writeText(json.encodeToString(listOf(installed)))

        // Attacker swaps the repo-backed JAR on disk with an unsigned tampered JAR
        createBasicJar(jarFile, pkg, "EVIL-UNSIGNED-PAYLOAD")

        scanner.rescanManagedFolders()
        assertFalse(registry.getPlugin(pkg)!!.isValidated, "Scanner must reset isValidated = false on tampered repo JAR")

        // Trust metadata MUST retain the original installed SHA-256, NOT bless the tampered JAR's hash!
        val trustAfterScan = PluginTrustStore.read(pluginDir.absolutePath, fs)
        assertNotNull(trustAfterScan)
        assertEquals(
            originalSha,
            trustAfterScan.jarSha256,
            "PluginScanner must NOT overwrite a repo-backed plugin's trusted jarSha256 with a tampered JAR's hash"
        )

        // Even with strictSignatureChecking = false, LifecycleManager must fail closed when the on-disk JAR digest mismatches trust metadata!
        val loadRes = lifecycleManager.loadPlugin(pkg)
        assertTrue(loadRes.isFailure, "LifecycleManager must reject unsigned/tampered JAR whose digest mismatches recorded trust metadata even in non-strict mode")
        assertTrue(
            loadRes.exceptionOrNull()?.message?.contains("digest mismatch", ignoreCase = true) == true,
            "Expected digest mismatch error, got: ${loadRes.exceptionOrNull()?.message}"
        )
    }

    @Test
    fun `attack 3 - PluginInstaller rejects silent pinned-key removal on reinstall even in non-strict mode`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), eq("pinned-key-1")) } returns true

        var servedKey: String? = "pinned-key-1"
        val jarFile = createBasicJar(File(tempDir, "src.jar"), "org.probe.pin")
        val jarBytes = jarFile.readBytes()

        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url == "https://repo.example/index.json" -> {
                    val keyField = servedKey?.let { "\"signPublicKey\": \"$it\"," } ?: ""
                    respond(
                        content = """{"name":"Repo",$keyField"plugins":[{"name":"Pin","pkg":"org.probe.pin","version":"1.0.0","fileName":"pin.jar"}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                url.endsWith(".jar") -> respond(jarBytes, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val persistence = FakeSettingsPersistence(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = false)),
            settingsDir = tempDir.absolutePath
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope, fs)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        val installer = PluginInstaller(registry, repoManager, lifecycleManager, settingsRepo, jobManager, client, fs)

        repoManager.addRepository("https://repo.example/index.json")
        val plugin = repoManager.plugins.value["https://repo.example/index.json"]!!.single()
        assertTrue(installer.installRemote(plugin, pluginsDir.absolutePath).isSuccess)

        // Simulate key stripped from repo settings (or repo removed and re-added without signPublicKey)
        servedKey = null
        repoManager.removeRepository("https://repo.example/index.json")
        repoManager.addRepository("https://repo.example/index.json")
        val downgradedPlugin = repoManager.plugins.value["https://repo.example/index.json"]!!.single()

        val downgradeInstall = installer.installRemote(downgradedPlugin, pluginsDir.absolutePath)
        assertTrue(
            downgradeInstall.isFailure,
            "Reinstalling a pinned plugin from the same repoUrl after its signing key was removed MUST fail closed"
        )
        val preservedTrust = PluginTrustStore.read(File(pluginsDir, "org.probe.pin").absolutePath, fs)
        assertEquals("pinned-key-1", preservedTrust?.pinnedPublicKey, "Pinned key must NOT be wiped to null")
    }

    @Test
    fun `attack 4a - TrackedPluginNetworkClient blocks trailing-dot IPv4 and Teredo SIIT local-NAT64 IPv6`() = runTest {
        val reached = AtomicInteger(0)
        val mockEngine = MockEngine {
            reached.incrementAndGet()
            respond("ok", HttpStatusCode.OK)
        }
        val net = TrackedPluginNetworkClient(HttpClient(mockEngine), ResourceUsageTracker())

        val bypassUrls = listOf(
            "http://127.0.0.1./secret",
            "http://2130706433./secret",
            "http://0x7f000001./secret",
            "http://[2001:0000:0000:0000:0000:0000:80ff:fffe]/teredo-loopback",
            "http://[::ffff:0:127.0.0.1]/siit-loopback",
            "http://[64:ff9b:1::127.0.0.1]/local-nat64-loopback"
        )
        for (url in bypassUrls) {
            assertFailsWith<SecurityException>("Expected '$url' to be blocked by SSRF filter") {
                net.get(url)
            }
        }
        assertEquals(0, reached.get(), "None of the SSRF bypass URLs may reach the HTTP engine")
    }

    @Test
    fun `attack 4b - TrackedPluginNetworkClient does not leak child Jobs on shared HttpClient and blocks real CIO redirects`() = runTest {
        val secretHits = AtomicInteger(0)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@use
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val resp = if (requestLine.contains("/secret")) {
                            secretHits.incrementAndGet()
                            "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nSECRET"
                        } else {
                            val loc = "http://127.0.0.1:${server.localPort}/secret"
                            "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        }
                        socket.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                }
            } catch (_: Exception) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val baseCio = HttpClient(CIO) {
            install(HttpRedirect)
        }
        try {
            // Check 1: creating 50 TrackedPluginNetworkClient instances must NOT leak 50 child Jobs on baseCio.engine
            val beforeChildren = baseCio.engine.coroutineContext[Job]?.children?.count() ?: 0
            repeat(50) {
                TrackedPluginNetworkClient(baseCio, ResourceUsageTracker())
            }
            val afterChildren = baseCio.engine.coroutineContext[Job]?.children?.count() ?: 0
            assertTrue(
                afterChildren - beforeChildren <= 2,
                "TrackedPluginNetworkClient leaked ${afterChildren - beforeChildren} HttpClient child Jobs on shared engine!"
            )

            // Check 2: even when baseCio explicitly installed HttpRedirect, redirect to 127.0.0.1 MUST be blocked by manual loop!
            // Here we simulate redirect from a public host that resolves to loopback only on hop 2 by using MockEngine
            // AND we also test against real CIO with allowPrivateNetworkEgress=false blocking redirect when hop 1 is allowed via custom resolver
            // Wait: with real CIO, if hop 1 is 127.0.0.1 with allowPrivateNetworkEgress=true, check that maxRedirects=0 blocks it
            // (if Ktor's built-in HttpRedirect ran first, maxRedirects=0 wouldn't catch it and /secret WOULD be hit!)
            val zeroRedirectClient = TrackedPluginNetworkClient(
                httpClient = baseCio,
                tracker = ResourceUsageTracker(),
                allowPrivateNetworkEgress = true,
                maxRedirects = 0
            )
            assertFailsWith<SecurityException>("maxRedirects=0 must abort BEFORE Ktor auto-follows redirect to /secret") {
                zeroRedirectClient.get("http://127.0.0.1:${server.localPort}/start")
            }
            assertEquals(0, secretHits.get(), "Ktor built-in HttpRedirect MUST NOT auto-follow redirects behind TrackedPluginNetworkClient's back!")
        } finally {
            baseCio.close()
            server.close()
        }
    }

    @Test
    fun `attack 4c - TrackedPluginNetworkClient strips Content-Type on POST-to-GET redirect and preserves HEAD on 303`() = runTest {
        var redirectedMethod: String? = null
        var redirectedContentType: String? = null
        var headRedirectMethod: String? = null

        val mockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/post-start" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://public.example/post-end")
                )
                "/post-end" -> {
                    redirectedMethod = request.method.value
                    redirectedContentType = request.headers[HttpHeaders.ContentType]
                    respond("done", HttpStatusCode.OK)
                }
                "/head-start" -> respond(
                    content = "",
                    status = HttpStatusCode.SeeOther,
                    headers = headersOf(HttpHeaders.Location, "https://public.example/head-end")
                )
                "/head-end" -> {
                    headRedirectMethod = request.method.value
                    respond("", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val net = TrackedPluginNetworkClient(HttpClient(mockEngine), ResourceUsageTracker())

        val postResp = net.request(
            HttpRequest(
                url = "https://public.example/post-start",
                method = HttpMethod.POST,
                headers = mapOf(HttpHeaders.ContentType to "application/json"),
                body = """{"a":1}""".encodeToByteArray()
            )
        )
        assertEquals(200, postResp.statusCode)
        assertEquals("GET", redirectedMethod)
        assertNull(redirectedContentType, "Content-Type header must be stripped when 302 redirects POST to GET")

        val headResp = net.request(
            HttpRequest(url = "https://public.example/head-start", method = HttpMethod.HEAD)
        )
        assertEquals(200, headResp.statusCode)
        assertEquals("HEAD", headRedirectMethod, "303 See Other for HEAD request must remain HEAD, not switch to GET")
    }

    @Test
    fun `attack 5 - RepoManager handles uppercase file URI Windows path and prevents remove-vs-refresh race`() = runTest {
        // 5a: Windows file:/// normalization (case-insensitive scheme and stripping leading slash before drive letter)
        assertEquals("C:/repo/index.json", RepoManager.normalizeLocalPath("FILE:///C:/repo/index.json"))
        assertEquals("C:/repo/index.json", RepoManager.normalizeLocalPath("file:///C:/repo/index.json"))
        assertEquals("/home/user/repo/index.json", RepoManager.normalizeLocalPath("file:///home/user/repo/index.json"))

        // 5b: removeRepository while refreshRepository is in-flight must NOT revive removed repo's plugins/flows
        val fetchStarted = CompletableDeferred<Unit>()
        val allowFetchFinish = CompletableDeferred<Unit>()
        var callNum = 0
        val mockEngine = MockEngine { request ->
            if (request.url.toString() == "https://race.example/index.json") {
                callNum++
                if (callNum == 2) {
                    fetchStarted.complete(Unit)
                    allowFetchFinish.await()
                }
                respond(
                    content = """{"name":"Race","plugins":[{"name":"P","pkg":"org.race.p","version":"1.0","fileName":"p.jar"}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(settingsDir = tempDir.absolutePath), backgroundScope)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope)

        repoManager.addRepository("https://race.example/index.json")
        assertEquals(1, repoManager.plugins.value["https://race.example/index.json"]?.size)

        val refreshJob = async { repoManager.refreshRepository("https://race.example/index.json") }
        fetchStarted.await()

        // Remove repository (with surrounding whitespace to also verify cleanUrl normalization!)
        repoManager.removeRepository("  https://race.example/index.json  ")
        allowFetchFinish.complete(Unit)
        refreshJob.await()

        assertTrue(repoManager.repositories.value.isEmpty(), "Removed repo must stay removed")
        assertNull(
            repoManager.plugins.value["https://race.example/index.json"],
            "In-flight refresh MUST NOT revive plugins for a repository removed concurrently"
        )
    }

    @Test
    fun `attack 6 - PluginLifecycleManager real signed PluginEntry JAR end-to-end load and clean unload on Windows`() = runTest {
        val (ks, alias, pemCert) = generateRsaKeystore("e2e")
        val pkg = "org.probe.e2e"
        val pluginDir = File(pluginsDir, pkg).apply { mkdirs() }
        val jarFile = File(pluginDir, "e2e.jar")

        val manifestJson = """
            {
              "manifestVersion": "1.0",
              "plugin": {
                "id": "$pkg",
                "name": "Signed E2E Plugin",
                "version": "1.0.0",
                "description": "End-to-end signed JAR test"
              },
              "requirements": {
                "minMemoryMb": 0,
                "minExecutionTimeMs": 0
              }
            }
        """.trimIndent()

        val jarManifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        }
        JarOutputStream(FileOutputStream(jarFile), jarManifest).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/manifest.json"))
            jos.write(manifestJson.toByteArray(Charsets.UTF_8))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("META-INF/services/org.wip.plugintoolkit.api.PluginModuleProvider"))
            jos.write(SignedProbeModuleProvider::class.java.name.toByteArray(Charsets.UTF_8))
            jos.closeEntry()

            for (clazz in listOf(
                SignedProbeModuleProvider::class.java,
                SignedProbePluginEntry::class.java,
                SignedProbeStubProcessor::class.java
            )) {
                val resPath = clazz.name.replace('.', '/') + ".class"
                val bytes = clazz.classLoader.getResourceAsStream(resPath)?.readBytes()
                    ?: error("Missing class bytes for $resPath")
                jos.putNextEntry(JarEntry(resPath))
                jos.write(bytes)
                jos.closeEntry()
            }
            jos.putNextEntry(JarEntry("assets/verified.txt"))
            jos.write("TRUSTED_RESOURCE_CONTENT".toByteArray(Charsets.UTF_8))
            jos.closeEntry()
        }
        signJar(jarFile, ks, alias)

        val jarSha = PluginSecurity.computeFileSha256(jarFile.absolutePath)!!
        val fs = RealFileSystem()
        PluginTrustStore.write(
            pluginDir = pluginDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = pkg,
                repoUrl = "https://trusted.example/index.json",
                pinnedPublicKey = pemCert,
                pinnedKeyFingerprint = PluginSecurity.publicKeyFingerprint(pemCert),
                jarFileName = jarFile.name,
                jarSha256 = jarSha,
                jarSizeBytes = jarFile.length()
            ),
            fileSystem = fs
        )

        val persistence = FakeSettingsPersistence(
            settings = AppSettings(
                extensions = ExtensionSettings(
                    strictSignatureChecking = true,
                    repositories = listOf(
                        ExtensionRepo(name = "Trusted", url = "https://trusted.example/index.json", signPublicKey = pemCert)
                    )
                )
            ),
            settingsDir = tempDir.absolutePath
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)

        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Signed E2E Plugin",
                version = "1.0.0",
                installPath = pluginDir.absolutePath,
                jarFileName = jarFile.name,
                repoUrl = "https://trusted.example/index.json",
                isEnabled = true,
                isValidated = true
            )
        )

        val loadRes = lifecycleManager.loadPlugin(pkg)
        assertTrue(loadRes.isSuccess, "Real signed JAR should load via read-only staged copy: ${loadRes.exceptionOrNull()}")
        val loadedJarPath = PluginLoader.getPluginJarPath(pkg)
        assertNotNull(loadedJarPath)
        assertFalse(
            File(loadedJarPath).canonicalPath == jarFile.canonicalPath,
            "PluginLoader must load from the isolated read-only staged copy, not the mutable on-disk JAR"
        )
        assertFalse(File(loadedJarPath).canWrite(), "Staged JAR loaded by PluginLoader must be read-only")
        val stagedDir = File(loadedJarPath).parentFile!!

        // Tamper the mutable on-disk JAR after loadPlugin; createPluginContext() must still extract from
        // the isolated read-only staged copy, eliminating verify-to-use TOCTOU for resources.
        createBasicJar(jarFile, pkg, "TAMPERED_ON_DISK")
        val ctx = lifecycleManager.createPluginContext(pkg)
        val outPath = RelativePath.from("out.txt").getOrThrow()
        val extracted = ctx.fileSystem.extractResource("assets/verified.txt", outPath)
        assertTrue(extracted.isSuccess, "extractResource must succeed against read-only staged JAR: ${extracted.exceptionOrNull()}")
        assertEquals(
            "TRUSTED_RESOURCE_CONTENT",
            ctx.fileSystem.readTextFile(outPath),
            "extractResource must read from the verified staged JAR, not the tampered on-disk JAR"
        )

        lifecycleManager.unloadPlugin(pkg)
        assertNull(PluginLoader.getPluginById(pkg))
        assertFalse(
            stagedDir.exists(),
            "Unloading plugin must release the Windows JAR handle and delete staged directory ${stagedDir.absolutePath}"
        )
    }

    @Test
    fun `attack 9 - RepoManager and PluginInstaller encode spaces in pluginsFolder and reject ftp scheme even on ExtensionRepo`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), eq("pinned-key-1")) } returns true

        val jarFile = createBasicJar(File(tempDir, "spaced.jar"), "org.probe.spaced")
        val jarBytes = jarFile.readBytes()
        val requestedUrls = mutableListOf<String>()

        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            requestedUrls.add(url)
            when (url) {
                "https://repo.example/index.json" -> respond(
                    content = """
                        {
                          "name": "Spaced Repo",
                          "signPublicKey": "pinned-key-1",
                          "pluginsFolder": "my plugins/v2",
                          "plugins": [
                            {
                              "name": "Spaced",
                              "pkg": "org.probe.spaced",
                              "version": "1.0.0",
                              "fileName": "spaced.jar"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                "https://repo.example/my%20plugins/v2/org.probe.spaced/spaced.jar" -> respond(
                    content = jarBytes,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentLength, jarBytes.size.toString())
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val persistence = FakeSettingsPersistence(
            settings = AppSettings(
                extensions = ExtensionSettings(
                    repositories = listOf(
                        ExtensionRepo(name = "BadFtp", url = "ftp://evil.example/index.json", signPublicKey = "pinned-key-1")
                    )
                )
            ),
            settingsDir = tempDir.absolutePath
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope, fs)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        val installer = PluginInstaller(registry, repoManager, lifecycleManager, settingsRepo, jobManager, client, fs)

        // 1. Valid multi-segment pluginsFolder with spaces encodes cleanly and installs
        repoManager.addRepository("https://repo.example/index.json")
        val plugin = repoManager.plugins.value["https://repo.example/index.json"]!!.single()
        val installRes = installer.installRemote(plugin, pluginsDir.absolutePath)
        assertTrue(installRes.isSuccess, "pluginsFolder with spaces should URL-encode cleanly: ${installRes.exceptionOrNull()}")
        assertTrue(requestedUrls.contains("https://repo.example/my%20plugins/v2/org.probe.spaced/spaced.jar"))

        // 2. Non-HTTP ftp:// repo URL in ExtensionRepo must NOT be misclassified as local by PluginInstaller
        val ftpPlugin = ExtensionPlugin(
            name = "Ftp",
            fileName = "spaced.jar",
            pkg = "org.probe.spaced",
            version = "1.0.0",
            repoUrl = "ftp://evil.example/index.json"
        )
        val ftpRes = installer.installRemote(ftpPlugin, pluginsDir.absolutePath)
        assertTrue(ftpRes.isFailure, "ftp:// repository URL must be rejected even if present in ExtensionRepo")
        assertTrue(
            ftpRes.exceptionOrNull() is SecurityException,
            "Expected SecurityException for ftp:// scheme, got: ${ftpRes.exceptionOrNull()}"
        )
    }
}
