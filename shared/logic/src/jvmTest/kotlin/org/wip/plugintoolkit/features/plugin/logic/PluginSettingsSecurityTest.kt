package org.wip.plugintoolkit.features.plugin.logic

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.api.SettingMetadata
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PluginSettingsSecurityTest {

    private class FakeFileSystem : FileSystem {
        val files = mutableMapOf<String, String>()
        var manifestJson: String? = null

        override fun exists(path: String): Boolean = files.containsKey(path)
        override fun mkdirs(path: String): Boolean = true
        override fun copyFile(source: String, destination: String) {}
        override fun deleteDirectory(path: String): Boolean = true
        override fun readFileFromZip(zipPath: String, fileName: String): String? = manifestJson
        override fun listFiles(path: String): List<String> = emptyList()
        override fun saveFile(path: String, content: ByteArray) {
            files[path] = content.decodeToString()
        }

        override fun readFile(path: String): String? = files[path]
        override fun writeFile(path: String, content: String) {
            files[path] = content
        }
    }

    private class FakeSettingsPersistence : SettingsPersistence {
        var settings = AppSettings()
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = "/tmp"
        override fun getJobsDir(): String = "/tmp/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    @Test
    fun testSecretSettingsEncryption() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.plugin.secret"
        val tempDir = System.getProperty("java.io.tmpdir").replace("\\", "/")
        val installPath = "$tempDir/test.plugin.secret"

        // Setup manifest with a secret setting
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = pkg, name = "Secret Plugin", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
            settings = mapOf(
                "apiKey" to SettingMetadata(
                    description = "A secret API key",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    secret = true
                ),
                "publicSetting" to SettingMetadata(
                    description = "A public setting",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    secret = false
                )
            )
        )
        fileSystem.manifestJson = json.encodeToString(manifest)

        // registry.initialize() is skipped because it uses real IO via FileUtils
        // We manually add the plugin to the registry for the test
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Secret Plugin",
                version = "1.0.0",
                installPath = installPath
            )
        )

        // Save settings
        val clearApiKey = "sk-1234567890abcdef"
        val publicVal = "hello-world"
        val store = PluginSettingsStore(
            settings = mapOf(
                "apiKey" to JsonPrimitive(clearApiKey),
                "publicSetting" to JsonPrimitive(publicVal)
            )
        )

        lifecycleManager.savePluginSettings(pkg, store)

        // Verify that the file on disk is encrypted
        val savedContent = fileSystem.readFile("$installPath/settings.json")
        assertNotNull(savedContent, "Settings file should exist")

        val savedStore = json.decodeFromString<PluginSettingsStore>(savedContent)
        val savedApiKey = (savedStore.settings["apiKey"] as JsonPrimitive).content
        val savedPublic = (savedStore.settings["publicSetting"] as JsonPrimitive).content

        assertNotEquals(clearApiKey, savedApiKey, "API Key should be encrypted on disk")
        assertTrue(
            savedApiKey.startsWith("ENC[aes-gcm:"),
            "API Key should use AES-GCM encryption prefix: $savedApiKey"
        )
        assertEquals(publicVal, savedPublic, "Public setting should NOT be encrypted")

        // Load settings back
        val loadedStore = lifecycleManager.loadPluginSettings(pkg)
        val loadedApiKey = (loadedStore.settings["apiKey"] as JsonPrimitive).content
        val loadedPublic = (loadedStore.settings["publicSetting"] as JsonPrimitive).content

        assertEquals(clearApiKey, loadedApiKey, "Loaded API Key should be decrypted")
        assertEquals(publicVal, loadedPublic, "Loaded public setting should be correct")
    }

    @Test
    fun testNonStringSecretSettings() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.plugin.secret.nonstring"
        val tempDir = System.getProperty("java.io.tmpdir").replace("\\", "/")
        val installPath = "$tempDir/test.plugin.secret.nonstring"

        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = pkg, name = "Secret Plugin", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
            settings = mapOf(
                "secretNumber" to SettingMetadata(
                    description = "A secret number",
                    type = DataType.Primitive(PrimitiveType.INT),
                    secret = true
                ),
                "secretFlag" to SettingMetadata(
                    description = "A secret boolean",
                    type = DataType.Primitive(PrimitiveType.BOOLEAN),
                    secret = true
                ),
                "secretObj" to SettingMetadata(
                    description = "A secret object",
                    type = DataType.Primitive(PrimitiveType.ANY),
                    secret = true
                ),
                "secretArray" to SettingMetadata(
                    description = "A secret array",
                    type = DataType.Primitive(PrimitiveType.ANY),
                    secret = true
                )
            )
        )
        fileSystem.manifestJson = json.encodeToString(manifest)

        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Secret Plugin",
                version = "1.0.0",
                installPath = installPath
            )
        )

        val objValue = JsonObject(mapOf("token" to JsonPrimitive("nested-secret-xyz")))
        val arrayValue = JsonArray(listOf(JsonPrimitive("item-a"), JsonPrimitive(7)))
        val store = PluginSettingsStore(
            settings = mapOf(
                "secretNumber" to JsonPrimitive(42),
                "secretFlag" to JsonPrimitive(true),
                "secretObj" to objValue,
                "secretArray" to arrayValue
            )
        )

        lifecycleManager.savePluginSettings(pkg, store)

        val savedContent = fileSystem.readFile("$installPath/settings.json")
        assertNotNull(savedContent)
        assertTrue(!savedContent.contains("nested-secret-xyz"), "Nested object secret plaintext must not appear on disk")
        assertTrue(!savedContent.contains("item-a"), "Array secret plaintext must not appear on disk")

        val savedStore = json.decodeFromString<PluginSettingsStore>(savedContent)
        for (key in listOf("secretNumber", "secretFlag", "secretObj", "secretArray")) {
            val raw = (savedStore.settings[key] as JsonPrimitive).content
            assertTrue(
                raw.startsWith("ENC_JSON[aes-gcm:") && raw.endsWith("]"),
                "Secret '$key' must be encrypted with ENC_JSON[aes-gcm:...], got: $raw"
            )
        }

        // Load via a fresh PluginLifecycleManager to verify full decryption from disk
        val reloadedManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)
        val loadedStore = reloadedManager.loadPluginSettings(pkg)
        assertEquals(JsonPrimitive(42), loadedStore.settings["secretNumber"])
        assertEquals(JsonPrimitive(true), loadedStore.settings["secretFlag"])
        assertEquals(objValue, loadedStore.settings["secretObj"])
        assertEquals(arrayValue, loadedStore.settings["secretArray"])
    }

    @Test
    fun testUpdateAndClearSettingsPatchMergesDefaultsAndEncryptsSecrets() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.plugin.patch.sync"
        val tempDir = System.getProperty("java.io.tmpdir").replace("\\", "/")
        val installPath = "$tempDir/test.plugin.patch.sync"

        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = pkg, name = "Patch Sync Plugin", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
            settings = mapOf(
                "apiKey" to SettingMetadata(
                    description = "Secret token",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    secret = true
                ),
                "previewHours" to SettingMetadata(
                    description = "Cubari preview window",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    defaultValue = JsonPrimitive("24")
                )
            )
        )
        fileSystem.manifestJson = json.encodeToString(manifest)

        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Patch Sync Plugin",
                version = "1.0.0",
                installPath = installPath
            )
        )

        val ctx = lifecycleManager.createPluginContext(pkg, manifest = manifest)
        assertEquals(JsonPrimitive("24"), ctx.settings["previewHours"])

        ctx.updateSetting("previewHours", JsonPrimitive("48"))
        ctx.updateSetting("apiKey", JsonPrimitive("ghp_live_token"))

        val liveStore = lifecycleManager.pluginSettingsState.value[pkg]
        assertNotNull(liveStore)
        assertEquals(JsonPrimitive("48"), liveStore.settings["previewHours"])
        assertEquals(JsonPrimitive("ghp_live_token"), liveStore.settings["apiKey"])

        val diskStore = json.decodeFromString<PluginSettingsStore>(fileSystem.readFile("$installPath/settings.json")!!)
        val diskSecret = (diskStore.settings["apiKey"] as JsonPrimitive).content
        assertTrue(diskSecret.startsWith("ENC[aes-gcm:"))

        ctx.clearSetting("previewHours")
        val afterClearStore = lifecycleManager.pluginSettingsState.value[pkg]
        assertNotNull(afterClearStore)
        assertTrue(!afterClearStore.settings.containsKey("previewHours"))

        val effectiveAfterClear = lifecycleManager.resolveEffectiveSettings(pkg, afterClearStore)
        assertEquals(JsonPrimitive("24"), effectiveAfterClear["previewHours"])
        assertEquals(JsonPrimitive("ghp_live_token"), effectiveAfterClear["apiKey"])
    }
}
