package org.wip.plugintoolkit.shared.components.menu

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.wip.plugintoolkit.shared.components.settings.ExpressiveMenu
import org.wip.plugintoolkit.shared.components.settings.MultiSelectExpressiveMenu
import org.wip.plugintoolkit.shared.components.settings.partitionMenuGroups
import kotlin.test.Test
import kotlin.test.assertEquals

class ExpressiveMenusTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun partitionMenuGroupsSplitsOnlyOnNonTrailingGaps() {
        assertEquals(emptyList(), partitionMenuGroups(emptyList<String>()) { true })
        assertEquals(
            listOf(listOf("System", "Light", "Dark")),
            partitionMenuGroups(listOf("System", "Light", "Dark")) { false }
        )
        assertEquals(
            listOf(listOf("System", "Light"), listOf("Dark", "Amoled")),
            partitionMenuGroups(listOf("System", "Light", "Dark", "Amoled")) { it == "Light" || it == "Amoled" }
        )
    }

    @Test
    fun expressiveMenuOpensGroupedItemsAndSelectsOption() {
        var selected by mutableStateOf("System")

        composeTestRule.setContent {
            MaterialTheme {
                ExpressiveMenu(
                    options = listOf("System", "Light", "Dark", "Amoled"),
                    selectedOption = selected,
                    onOptionSelected = { selected = it },
                    labelProvider = { it },
                    gapAfter = { it == "Light" }
                )
            }
        }

        composeTestRule.onNodeWithText("System").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Dark").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        assertEquals("Dark", selected)
    }

    @Test
    fun multiSelectExpressiveMenuTogglesChecksAndRespectsDisabled() {
        var selected by mutableStateOf(setOf("Alpha"))

        composeTestRule.setContent {
            MaterialTheme {
                MultiSelectExpressiveMenu(
                    options = listOf("Alpha", "Beta", "Gamma"),
                    selectedOptions = selected,
                    onOptionsChange = { selected = it },
                    labelProvider = { it },
                    disabledOptions = setOf("Gamma"),
                    gapAfter = { it == "Alpha" }
                )
            }
        }

        composeTestRule.onNodeWithText("Alpha").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Beta").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals(setOf("Alpha", "Beta"), selected)

        composeTestRule.onNodeWithText("Gamma").performClick()
        composeTestRule.waitForIdle()
        assertEquals(setOf("Alpha", "Beta"), selected)
    }

    @Test
    fun toolkitDropdownMenuRendersItemsAndInvokesClick() {
        var expanded by mutableStateOf(false)
        var lastAction by mutableStateOf("")

        composeTestRule.setContent {
            MaterialTheme {
                Box {
                    Button(onClick = { expanded = true }) {
                        Text("Open Menu")
                    }
                    ToolkitDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false }
                    ) {
                        ToolkitDropdownMenuItem(
                            text = { Text("Rename") },
                            onClick = {
                                lastAction = "Rename"
                                expanded = false
                            },
                            isSelected = true
                        )
                        ToolkitDropdownDivider()
                        ToolkitDropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                lastAction = "Delete"
                                expanded = false
                            },
                            isDestructive = true
                        )
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("Open Menu").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Rename").assertIsDisplayed()
        composeTestRule.onNodeWithText("Delete").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        assertEquals("Delete", lastAction)
    }
}
