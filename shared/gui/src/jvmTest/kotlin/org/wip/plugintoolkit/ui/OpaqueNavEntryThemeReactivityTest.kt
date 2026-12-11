package org.wip.plugintoolkit.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import org.junit.Rule
import org.wip.plugintoolkit.features.settings.ui.SettingNavConfig
import org.wip.plugintoolkit.features.settings.ui.SettingNavKey
import kotlin.test.Test
import kotlin.test.assertEquals

class OpaqueNavEntryThemeReactivityTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun opaqueNavEntryUpdatesContainerColorLiveWhenThemeChanges() {
        var useLightTheme by mutableStateOf(false)
        val amoledSurface = Color.Black
        val lightSurface = Color.White
        var observedContainerColor: Color? = null

        composeTestRule.setContent {
            val colorScheme = if (useLightTheme) {
                lightColorScheme(surfaceContainerLowest = lightSurface)
            } else {
                darkColorScheme(surfaceContainerLowest = amoledSurface)
            }

            MaterialTheme(colorScheme = colorScheme) {
                val backStack = rememberNavBackStack(SettingNavConfig, SettingNavKey.Appearance as SettingNavKey)
                NavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize(),
                    onBack = {},
                    transitionSpec = desktopNavTransitionSpec(),
                    popTransitionSpec = desktopNavTransitionSpec()
                ) { key ->
                    opaqueNavEntry(
                        key = key,
                        containerColor = {
                            val color = detailPaneSurfaceColor()
                            observedContainerColor = color
                            color
                        }
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Text("Appearance Settings")
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Appearance Settings").assertExists()
        assertEquals(amoledSurface, observedContainerColor, "Initial container color should match AMOLED theme")

        // Switch theme live without changing the Navigation 3 backStack
        composeTestRule.runOnIdle {
            useLightTheme = true
        }
        composeTestRule.waitForIdle()

        assertEquals(
            lightSurface,
            observedContainerColor,
            "Cached NavEntry containerColor must update immediately when switching from AMOLED to Light theme"
        )
    }
}
