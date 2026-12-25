package org.wip.plugintoolkit.features.plugin.logic

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterConstraints
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.api.SettingMetadata
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginSettingsServiceTest {

    private fun sampleManifest(): PluginManifest = PluginManifest(
        manifestVersion = "1.0",
        plugin = PluginInfo(id = "org.test.sec", name = "Sec", version = "1.0.0", description = ""),
        requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
        settings = mapOf(
            "apiKey" to SettingMetadata(
                description = "Secret API key",
                type = DataType.Primitive(PrimitiveType.STRING),
                required = true,
                secret = true
            ),
            "retries" to SettingMetadata(
                description = "Retry count",
                type = DataType.Primitive(PrimitiveType.INT),
                defaultValue = JsonPrimitive(3),
                constraints = ParameterConstraints(minValue = 1.0, maxValue = 5.0)
            )
        )
    )

    @Test
    fun testGetSettingsSnapshotMasksSecretsByDefault() {
        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.getManifest("org.test.sec") } returns sampleManifest()
        every { pluginManager.loadPluginSettings("org.test.sec") } returns PluginSettingsStore(
            settings = mapOf("apiKey" to JsonPrimitive("super-secret-value"))
        )
        every { pluginManager.pluginLocksState } returns MutableStateFlow(mapOf("org.test.sec" to mapOf("auth" to true)))

        val service = PluginSettingsService(pluginManager)
        val masked = service.getSettingsSnapshot("org.test.sec", revealSecrets = false)
        val maskedKey = masked.entries.first { it.key == "apiKey" }
        assertTrue(maskedKey.isMasked)
        assertEquals(JsonPrimitive(PluginSettingsService.SECRET_MASK_VALUE), maskedKey.value)
        assertEquals(JsonPrimitive(PluginSettingsService.SECRET_MASK_VALUE), masked.store.settings["apiKey"])

        val revealed = service.getSettingsSnapshot("org.test.sec", revealSecrets = true)
        val revealedKey = revealed.entries.first { it.key == "apiKey" }
        assertFalse(revealedKey.isMasked)
        assertEquals(JsonPrimitive("super-secret-value"), revealedKey.value)
    }

    @Test
    fun testSaveMergedSettingsAndValidatedSetClear() = runTest {
        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.getManifest("org.test.sec") } returns sampleManifest()

        val service = PluginSettingsService(pluginManager)
        val merged = service.saveMergedSettings(
            "org.test.sec",
            PluginSettingsStore(settings = mapOf("apiKey" to JsonPrimitive("abc"))),
            resumeSetup = true
        )
        assertEquals(JsonPrimitive(3), merged.settings["retries"])
        verify { pluginManager.savePluginSettings("org.test.sec", merged) }
        coVerify { pluginManager.checkAndResumeSetup("org.test.sec") }

        assertTrue(service.setSetting("org.test.sec", "retries", "99").isFailure)
        assertTrue(service.setSetting("org.test.sec", "retries", "4", resumeSetup = false).isSuccess)
        coVerify { pluginManager.updatePluginSettings("org.test.sec", mapOf("retries" to JsonPrimitive(4L))) }

        assertTrue(service.clearSetting("org.test.sec", "retries").isSuccess)
        coVerify { pluginManager.clearPluginSetting("org.test.sec", "retries") }
    }
}
