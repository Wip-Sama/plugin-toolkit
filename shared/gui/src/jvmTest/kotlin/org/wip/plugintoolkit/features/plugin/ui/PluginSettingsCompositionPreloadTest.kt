package org.wip.plugintoolkit.features.plugin.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.features.navigation.GlobalRouter
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PluginSettingsCompositionPreloadTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val pluginId = "org.test.preload"
    private val testCapability = Capability(
        name = "inspect",
        description = "Inspect input",
        returnType = DataType.Primitive(PrimitiveType.STRING)
    )
    private val testManifest = PluginManifest(
        manifestVersion = "1.0",
        plugin = PluginInfo(
            id = pluginId,
            name = "Preload Test Plugin",
            version = "1.0.0",
            description = "Tests async settings preloading"
        ),
        requirements = Requirements(
            minMemoryMb = 128,
            minExecutionTimeMs = 50
        ),
        capabilities = listOf(testCapability)
    )

    private lateinit var settingsStateFlow: MutableStateFlow<Map<String, PluginSettingsStore>>
    private lateinit var locksStateFlow: MutableStateFlow<Map<String, Map<String, Boolean>>>
    private lateinit var pluginManager: PluginManager
    private lateinit var pluginEntry: PluginEntry
    private lateinit var router: GlobalRouter

    @Before
    fun setUp() {
        settingsStateFlow = MutableStateFlow(emptyMap())
        locksStateFlow = MutableStateFlow(emptyMap())
        pluginManager = mockk(relaxed = true)
        pluginEntry = mockk(relaxed = true)
        router = mockk(relaxed = true)

        every { pluginEntry.getManifest() } returns Result.success(testManifest)
        every { pluginManager.pluginSettingsState } returns settingsStateFlow
        every { pluginManager.pluginLocksState } returns locksStateFlow

        stopKoin()
        startKoin {
            modules(
                module {
                    single<PluginManager> { pluginManager }
                }
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    @Test
    fun directExecutionSidebarPreloadsMissingSettingsOffCompositionThread() {
        val inComposition = AtomicBoolean(false)
        val calledDuringComposition = AtomicBoolean(false)
        val compositionThread = AtomicReference<String?>(null)
        val loadThread = AtomicReference<String?>(null)
        val loadCount = AtomicInteger(0)
        val loadLatch = CountDownLatch(1)
        val loadedStore = PluginSettingsStore(
            settings = mapOf("apiKey" to JsonPrimitive("configured"))
        )

        every { pluginManager.loadPluginSettings(pluginId) } answers {
            if (inComposition.get()) {
                calledDuringComposition.set(true)
            }
            loadThread.set(Thread.currentThread().name)
            loadCount.incrementAndGet()
            settingsStateFlow.value = settingsStateFlow.value + (pluginId to loadedStore)
            loadLatch.countDown()
            loadedStore
        }

        composeTestRule.setContent {
            AppTheme(appearance = AppearanceSettings()) {
                compositionThread.set(Thread.currentThread().name)
                inComposition.set(true)
                DirectExecutionSidebar(
                    loadedPlugins = listOf(pluginEntry),
                    selectedPluginId = pluginId,
                    onPluginSelected = {},
                    onBackToPlugins = {},
                    selectedCapability = null,
                    onCapabilitySelected = {},
                    router = router
                )
                inComposition.set(false)
            }
        }

        assertTrue(loadLatch.await(5, TimeUnit.SECONDS), "Expected async loadPluginSettings call via LaunchedEffect")
        composeTestRule.waitForIdle()

        assertFalse(calledDuringComposition.get(), "loadPluginSettings must not run synchronously during composition")
        assertNotEquals(
            compositionThread.get(),
            loadThread.get(),
            "loadPluginSettings must execute off the composition thread on Dispatchers.IO"
        )
        assertEquals(1, loadCount.get(), "Expected exactly one preload call for missing plugin settings")
        composeTestRule.onNodeWithText("inspect").assertExists()

        // Updating settingsStateFlow recomposes without triggering another loadPluginSettings call
        composeTestRule.runOnIdle {
            settingsStateFlow.value = settingsStateFlow.value + (
                pluginId to loadedStore.copy(settings = mapOf("apiKey" to JsonPrimitive("updated")))
            )
        }
        composeTestRule.waitForIdle()
        assertEquals(1, loadCount.get(), "Subsequent recompositions must read cached pluginSettingsState only")
    }

    @Test
    fun directExecutionSidebarSkipsLoadWhenSettingsAlreadyCached() {
        val loadCount = AtomicInteger(0)
        settingsStateFlow.value = mapOf(
            pluginId to PluginSettingsStore(settings = mapOf("mode" to JsonPrimitive("cached")))
        )
        every { pluginManager.loadPluginSettings(pluginId) } answers {
            loadCount.incrementAndGet()
            PluginSettingsStore()
        }

        composeTestRule.setContent {
            AppTheme(appearance = AppearanceSettings()) {
                DirectExecutionSidebar(
                    loadedPlugins = listOf(pluginEntry),
                    selectedPluginId = pluginId,
                    onPluginSelected = {},
                    onBackToPlugins = {},
                    selectedCapability = null,
                    onCapabilitySelected = {},
                    router = router
                )
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(0, loadCount.get(), "Cached plugin settings must not trigger loadPluginSettings")
        composeTestRule.onNodeWithText("inspect").assertExists()
    }
}
