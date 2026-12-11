package org.wip.plugintoolkit.shared.components.menu

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.junit.Rule
import org.wip.plugintoolkit.shared.components.settings.ExpressiveMenu
import org.wip.plugintoolkit.shared.components.settings.MultiSelectExpressiveMenu
import org.wip.plugintoolkit.shared.components.settings.partitionMenuGroups
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.nav_more_options
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    @Test
    fun toolkitDropdownMenuScrollsInsideRoundedGroupWhenBounded() {
        var expanded by mutableStateOf(false)
        var picked by mutableStateOf("")

        composeTestRule.setContent {
            MaterialTheme {
                Box {
                    Button(onClick = { expanded = true }) {
                        Text("Open Long Menu")
                    }
                    ToolkitDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        maxHeight = 160.dp
                    ) {
                        (1..25).forEach { idx ->
                            val label = "Version 1.$idx.0"
                            ToolkitDropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    picked = label
                                    expanded = false
                                }
                            )
                        }
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("Open Long Menu").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Version 1.1.0").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals("Version 1.1.0", picked)
    }

    @Test
    fun toolkitAppBarRowOverflowsIntoExpressiveMenuAndExecutesActions() {
        var refreshClicked by mutableStateOf(false)
        var foldersChecked by mutableStateOf(false)
        var overflowLabel = ""

        composeTestRule.setContent {
            overflowLabel = stringResource(Res.string.nav_more_options)
            MaterialTheme {
                ToolkitAppBarRow(maxItemCount = 2) {
                    clickableItem(
                        onClick = {},
                        icon = { Icon(Icons.Default.Add, contentDescription = "Add") },
                        label = "Add"
                    )
                    toggleableItem(
                        checked = foldersChecked,
                        onCheckedChange = { foldersChecked = it },
                        icon = { Icon(Icons.Default.Folder, contentDescription = "Folders") },
                        label = "Toggle Folders"
                    )
                    clickableItem(
                        onClick = { refreshClicked = true },
                        icon = { Icon(Icons.Default.Refresh, contentDescription = "Refresh") },
                        label = "Refresh List"
                    )
                }
            }
        }

        // First item stays inline; remaining two overflow behind the MoreVert button
        composeTestRule.onNodeWithContentDescription("Add").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription(overflowLabel).assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Toggle Folders").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertTrue(foldersChecked)

        composeTestRule.onNodeWithContentDescription(overflowLabel).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Refresh List").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertTrue(refreshClicked)
    }
}
