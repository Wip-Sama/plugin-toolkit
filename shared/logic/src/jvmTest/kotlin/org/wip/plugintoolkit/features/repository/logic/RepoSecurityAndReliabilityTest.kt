package org.wip.plugintoolkit.features.repository.logic

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.core.notification.NotificationEvent
import org.wip.plugintoolkit.core.notification.NotificationRecord
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginSecurity
import org.wip.plugintoolkit.features.repository.model.ExtensionFlow
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.model.RepoValidationResult
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepoSecurityAndReliabilityTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
    }

    private class FakeSettingsPersistence(var settings: AppSettings = AppSettings()) : SettingsPersistence {
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = ""
        override fun getJobsDir(): String = ""
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    private class RecordingNotificationService : NotificationService {
        val toasts = CopyOnWriteArrayList<String>()
        override val events: SharedFlow<NotificationEvent> = MutableSharedFlow()
        override val history: StateFlow<List<NotificationRecord>> = MutableStateFlow(emptyList())
        override fun notify(title: String, message: String, type: NotificationType) = Unit
        override fun toast(message: String, isNotification: Boolean) {
            toasts.add(message)
        }

        override fun toast(message: LocalizedString, isNotification: Boolean) {
            toasts.add(message.toString())
        }

        override fun clearHistory() = Unit
        override fun removeHistoryItem(id: String) = Unit
    }

    private fun generateRsaKeyPair(): Pair<String, PrivateKey> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        return pubB64 to kp.private
    }

    private fun signRsa(data: String, privateKey: PrivateKey): String {
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(data.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    @Test
    fun `rejects plain HTTP remote repositories and HTTP redirect downgrade while supporting explicit localhost opt-in`() = runTest {
        val seenUrls = CopyOnWriteArrayList<String>()
        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            seenUrls.add(url)
            when (url) {
                "https://downgrade.example/index.json" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://downgrade.example/index.json")
                )
                "http://127.0.0.1:8080/index.json" -> respond(
                    content = """{"name":"Localhost Dev Repo","plugins":[],"flows":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)

        val strictRepoManager = RepoManager(settingsRepo, client, json, backgroundScope)
        val httpAdd = strictRepoManager.addRepository("http://insecure.example/index.json")
        assertIs<AddRepoResult.Error>(httpAdd)
        assertTrue(httpAdd.message.contains("HTTPS", ignoreCase = true))

        val httpValidate = strictRepoManager.validateRepository("http://insecure.example/index.json")
        assertIs<RepoValidationResult.Invalid>(httpValidate)

        val downgradeAdd = strictRepoManager.addRepository("https://downgrade.example/index.json")
        assertIs<AddRepoResult.Error>(downgradeAdd)
        assertTrue(
            seenUrls.none { it.startsWith("http://downgrade.example") },
            "HTTPS->HTTP redirect downgrade must be blocked before sending plaintext HTTP request"
        )

        // Default manager blocks http://127.0.0.1 too
        assertIs<AddRepoResult.Error>(strictRepoManager.addRepository("http://127.0.0.1:8080/index.json"))

        // Explicit localhost opt-in permits http://127.0.0.1 while still blocking remote http://
        val devRepoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            allowInsecureLocalhost = true
        )
        val localOptInOutcome = devRepoManager.addRepositoryWithResult("http://127.0.0.1:8080/index.json")
        assertIs<AddRepoOutcome.Success>(localOptInOutcome)
        assertEquals("http://127.0.0.1:8080/index.json", localOptInOutcome.repo.url)
        assertIs<AddRepoResult.Error>(devRepoManager.addRepository("http://remote-plain.example/index.json"))
    }

    @Test
    fun `rejects HTTPS to HTTP localhost redirect downgrade even when allowInsecureLocalhost is true`() = runTest {
        val seenUrls = CopyOnWriteArrayList<String>()
        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            seenUrls.add(url)
            when (url) {
                "https://remote.example/to-local-ip/index.json" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://127.0.0.1:8080/downgraded.json")
                )
                "https://remote.example/to-localhost/index.json" -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "http://localhost:8080/downgraded.json")
                )
                "http://127.0.0.1:8080/upgrade-then-downgrade.json" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://remote.example/to-local-ip/index.json")
                )
                "http://127.0.0.1:8080/local-redirect.json" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://127.0.0.1:8080/local-target.json")
                )
                "http://127.0.0.1:8080/local-target.json" -> respond(
                    content = """{"name":"Local Redirect Repo","plugins":[],"flows":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val devRepoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            allowInsecureLocalhost = true
        )

        val ipDowngrade = devRepoManager.addRepository("https://remote.example/to-local-ip/index.json")
        assertIs<AddRepoResult.Error>(ipDowngrade)
        assertTrue(
            ipDowngrade.message.contains("downgrade", ignoreCase = true),
            "Expected scheme downgrade rejection, got: ${ipDowngrade.message}"
        )

        val localhostDowngrade = devRepoManager.addRepository("https://remote.example/to-localhost/index.json")
        assertIs<AddRepoResult.Error>(localhostDowngrade)
        assertTrue(
            localhostDowngrade.message.contains("downgrade", ignoreCase = true),
            "Expected scheme downgrade rejection, got: ${localhostDowngrade.message}"
        )

        // Even starting on http://127.0.0.1 -> https://remote.example -> http://127.0.0.1 must reject the HTTPS->HTTP hop
        val chainedDowngrade = devRepoManager.addRepository("http://127.0.0.1:8080/upgrade-then-downgrade.json")
        assertIs<AddRepoResult.Error>(chainedDowngrade)

        // Direct fetchBytes also blocks HTTPS -> HTTP localhost downgrade
        assertNull(devRepoManager.fetchBytes("https://remote.example/to-local-ip/index.json"))

        assertTrue(
            seenUrls.none { it.contains("downgraded.json") },
            "Downgraded plaintext localhost URL must never be requested; seen=$seenUrls"
        )

        // Plain HTTP localhost -> HTTP localhost redirect remains allowed under explicit localhost opt-in
        val localOk = devRepoManager.addRepositoryWithResult("http://127.0.0.1:8080/local-redirect.json")
        assertIs<AddRepoOutcome.Success>(localOk)
        assertEquals("Local Redirect Repo", localOk.repo.name)
    }

    @Test
    fun `pins signPublicKey on addRepository and rejects silent key rotation or removal on refreshRepository`() = runTest {
        val (keyA, _) = generateRsaKeyPair()
        val (keyB, _) = generateRsaKeyPair()
        var servedKey: String? = keyA
        var servedVersion = "1.0.0"

        val mockEngine = MockEngine { request ->
            if (request.url.toString() == "https://trusted.example/index.json") {
                val keyField = servedKey?.let { "\"signPublicKey\": \"$it\"," } ?: ""
                respond(
                    content = """
                        {
                          "name": "Trusted Repo",
                          $keyField
                          "plugins": [
                            {
                              "name": "Demo",
                              "pkg": "org.trusted.demo",
                              "version": "$servedVersion",
                              "fileName": "demo.jar"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val notifications = RecordingNotificationService()
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val repoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            notificationService = notifications
        )

        val addOutcome = repoManager.addRepositoryWithResult("https://trusted.example/index.json")
        assertIs<AddRepoOutcome.Success>(addOutcome)
        assertEquals(keyA, addOutcome.repo.signPublicKey)
        assertEquals("1.0.0", repoManager.plugins.value["https://trusted.example/index.json"]!!.single().version)

        // 1. Silent key rotation MUST be rejected and must NOT overwrite pinned key or plugin list
        servedKey = keyB
        servedVersion = "9.9.9"
        val rotationRefresh = repoManager.refreshRepositoryWithResult("https://trusted.example/index.json")
        assertTrue(rotationRefresh.isFailure, "Silent key rotation must be rejected")
        assertEquals(keyA, repoManager.repositories.value.single().signPublicKey, "Pinned key must remain unchanged")
        assertEquals("1.0.0", repoManager.plugins.value["https://trusted.example/index.json"]!!.single().version)

        // 2. Silent key removal MUST be rejected and must NOT strip pinned key
        servedKey = null
        val removalRefresh = repoManager.refreshRepositoryWithResult("https://trusted.example/index.json")
        assertTrue(removalRefresh.isFailure, "Silent key removal must be rejected")
        assertEquals(keyA, repoManager.repositories.value.single().signPublicKey, "Pinned key must remain intact")

        // 3. Matching pinned key succeeds and emits refresh toast
        servedKey = keyA
        servedVersion = "1.1.0"
        val validRefresh = repoManager.refreshRepositoryWithResult("https://trusted.example/index.json")
        assertTrue(validRefresh.isSuccess)
        assertEquals("1.1.0", repoManager.plugins.value["https://trusted.example/index.json"]!!.single().version)
        assertTrue(notifications.toasts.isNotEmpty(), "Refresh toasts must be emitted via NotificationService")
    }

    @Test
    fun `rejects path traversal entries in repository index pluginsFolder flowsFolder pkg and fileName`() = runTest {
        val maliciousPayloads = listOf(
            """{"name":"Bad1","pluginsFolder":"../secrets","plugins":[]}""",
            """{"name":"Bad2","flowsFolder":"a/../b","plugins":[]}""",
            """{"name":"Bad3","plugins":[{"name":"P","pkg":"../../evil","version":"1.0","fileName":"ok.jar"}]}""",
            """{"name":"Bad4","plugins":[{"name":"P","pkg":"org.ok","version":"1.0","fileName":"../evil.jar"}]}""",
            """{"name":"Bad5","flows":[{"name":"F","fileName":"../evil.json","version":"1.0"}]}"""
        )

        var currentIndex = ""
        val mockEngine = MockEngine {
            respond(
                content = currentIndex,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope)

        maliciousPayloads.forEachIndexed { idx, payload ->
            currentIndex = payload
            val url = "https://malicious.example/case-$idx/index.json"
            assertIs<AddRepoResult.Error>(repoManager.addRepository(url), "Payload #$idx must be rejected on add")
            assertIs<RepoValidationResult.Invalid>(repoManager.validateRepository(url), "Payload #$idx must be invalid")
        }
    }

    @Test
    fun `fetchBytes streams with size cap and refreshRepository propagates CancellationException`() = runTest {
        val oversized = ByteArray(2048) { 0x33 }
        val mockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/big.bin" -> respond(oversized, HttpStatusCode.OK)
                "/small.bin" -> respond(byteArrayOf(1, 2, 3, 4), HttpStatusCode.OK)
                "/cancel-index.json" -> throw CancellationException("caller cancelled")
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val repoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            maxFetchBytes = 512L
        )

        assertNull(repoManager.fetchBytes("https://files.example/big.bin"), "Oversized fetchBytes must be rejected at size cap")
        val small = repoManager.fetchBytes("https://files.example/small.bin")
        assertNotNull(small)
        assertEquals(4, small.size)

        assertFailsWith<CancellationException> {
            repoManager.addRepository("https://files.example/cancel-index.json")
        }
        assertFailsWith<CancellationException> {
            repoManager.refreshRepository("https://files.example/cancel-index.json")
        }
        assertFailsWith<CancellationException> {
            repoManager.fetchBytes("https://files.example/cancel-index.json")
        }
    }

    @Test
    fun `refreshAll uses atomic compareAndSet to prevent concurrent overlapping refreshes`() = runTest {
        val refreshCount = AtomicInteger(0)
        val mockEngine = MockEngine {
            refreshCount.incrementAndGet()
            delay(50)
            respond(
                content = """{"name":"Repo","plugins":[],"flows":[]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope)
        repoManager.addRepository("https://concurrent.example/index.json")
        refreshCount.set(0)

        val jobs = listOf(
            async { repoManager.refreshAll() },
            async { repoManager.refreshAll() },
            async { repoManager.refreshAll() }
        )
        jobs.awaitAll()

        assertEquals(1, refreshCount.get(), "Concurrent refreshAll calls must coalesce via atomic CAS")
    }

    @Test
    fun `RepoInstallService enforces flow hash signature and path validation under strict checking`() = runTest {
        val (pubKey, privKey) = generateRsaKeyPair()
        val repoUrl = "https://flows.example/index.json"
        val signedRepo = ExtensionRepo(name = "Signed", url = repoUrl, signPublicKey = pubKey, flowsFolder = "flows")

        val sampleFlow = Flow(
            name = "VerifiedFlow",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = Offset(0f, 0f),
                    flowName = "MissingUnused",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val flowBytes = json.encodeToString(Flow.serializer(), sampleFlow).encodeToByteArray()
        val actualHash = PluginSecurity.computeSha256Hex(flowBytes)
        val validSig = signRsa(actualHash, privKey)

        val repoManager = mockk<RepoManager>(relaxed = true)
        every { repoManager.repositories } returns MutableStateFlow(listOf(signedRepo))
        every { repoManager.flows } returns MutableStateFlow(emptyMap())
        coEvery { repoManager.fetchBytes("https://flows.example/flows/good.json") } returns flowBytes
        coEvery { repoManager.fetchBytes("https://flows.example/flows/tampered.json") } returns "{}".encodeToByteArray()

        val flowRepo = mockk<FlowRepository>(relaxed = true)
        every { flowRepo.flows } returns MutableStateFlow(emptyList())
        val transferService = FlowTransferService(flowRepo, json)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val strictSettingsRepo = SettingsRepository(
            FakeSettingsPersistence(AppSettings(extensions = ExtensionSettings(strictSignatureChecking = true))),
            backgroundScope
        )
        val service = RepoInstallService(repoManager, pluginManager, flowRepo, transferService, strictSettingsRepo, json)

        // 1. Path traversal in flow fileName rejected
        val traversalFlow = ExtensionFlow(
            name = "Traversal",
            fileName = "../secrets.json",
            version = "1.0",
            repoUrl = repoUrl,
            hash = actualHash,
            signature = validSig,
            isSignatureValid = true
        )
        assertTrue(service.installRemoteFlow(traversalFlow, FlowConflictPolicy.KEEP_IMPORTED).isFailure)

        // 2. Missing signature under strict checking rejected
        val unsignedFlow = ExtensionFlow(
            name = "Unsigned",
            fileName = "good.json",
            version = "1.0",
            repoUrl = repoUrl
        )
        assertTrue(service.installRemoteFlow(unsignedFlow, FlowConflictPolicy.KEEP_IMPORTED).isFailure)

        // 3. Invalid signature flag rejected
        val badSigFlow = ExtensionFlow(
            name = "BadSig",
            fileName = "good.json",
            version = "1.0",
            repoUrl = repoUrl,
            hash = actualHash,
            signature = validSig,
            isSignatureValid = false
        )
        assertTrue(service.installRemoteFlow(badSigFlow, FlowConflictPolicy.KEEP_IMPORTED).isFailure)

        // 4. Actual downloaded bytes mismatch claimed signed hash -> REJECTED!
        val tamperedBytesFlow = ExtensionFlow(
            name = "Tampered",
            fileName = "tampered.json",
            version = "1.0",
            repoUrl = repoUrl,
            hash = actualHash,
            signature = validSig,
            isSignatureValid = true
        )
        val tamperedResult = service.installRemoteFlow(tamperedBytesFlow, FlowConflictPolicy.KEEP_IMPORTED)
        assertTrue(tamperedResult.isFailure, "Downloaded flow bytes that do not match signed hash MUST fail")

        // 5. Validly hashed and signed flow succeeds under strict checking!
        val validFlow = ExtensionFlow(
            name = "VerifiedFlow",
            fileName = "good.json",
            version = "1.0",
            repoUrl = repoUrl,
            hash = actualHash,
            signature = validSig,
            isSignatureValid = true
        )
        val okResult = service.installRemoteFlow(validFlow, FlowConflictPolicy.KEEP_IMPORTED)
        assertTrue(okResult.isSuccess, "Valid signed & hashed flow should install cleanly: ${okResult.exceptionOrNull()}")
        assertEquals(listOf("VerifiedFlow"), okResult.getOrThrow().map { it.name })

        // 6. Forged isSignatureValid=true with invalid signature must be rejected BEFORE downloading bytes
        val downloadAttempts = AtomicInteger(0)
        coEvery { repoManager.fetchBytes("https://flows.example/flows/forged.json") } answers {
            downloadAttempts.incrementAndGet()
            flowBytes
        }
        val forgedFlow = ExtensionFlow(
            name = "ForgedFlow",
            fileName = "forged.json",
            version = "1.0",
            repoUrl = repoUrl,
            hash = actualHash,
            signature = Base64.getEncoder().encodeToString("forged-signature".toByteArray()),
            isSignatureValid = true
        )
        val forgedResult = service.installRemoteFlow(forgedFlow, FlowConflictPolicy.KEEP_IMPORTED)
        assertTrue(forgedResult.isFailure, "Forged signature must fail even when isSignatureValid=true")
        assertEquals(0, downloadAttempts.get(), "Forged flow signature must fail pre-download without fetching bytes")
    }

    @Test
    fun `rejects double-dot localhost repo URLs and does not revive unregistered repo on refreshRepository`() = runTest {
        val mockEngine = MockEngine { request ->
            respond(
                content = """{"name":"Repo","plugins":[{"name":"P","pkg":"org.ghost.p","version":"1.0","fileName":"p.jar"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val settingsRepo = SettingsRepository(FakeSettingsPersistence(), backgroundScope)
        val devRepoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            allowInsecureLocalhost = true
        )

        // Malformed double-trailing-dot localhost URL must be rejected even with allowInsecureLocalhost=true
        val malformedAdd = devRepoManager.addRepository("http://127.0.0.1..:8080/index.json")
        assertIs<AddRepoResult.Error>(malformedAdd)

        // Refreshing a repository that is not (or is no longer) registered must not pollute _plugins/_flows
        devRepoManager.refreshRepository("https://ghost.example/index.json")
        assertNull(
            devRepoManager.plugins.value["https://ghost.example/index.json"],
            "refreshRepository must not insert plugins for an unregistered/removed repository"
        )
        assertNull(
            devRepoManager.flows.value["https://ghost.example/index.json"],
            "refreshRepository must not insert flows for an unregistered/removed repository"
        )
    }
}
