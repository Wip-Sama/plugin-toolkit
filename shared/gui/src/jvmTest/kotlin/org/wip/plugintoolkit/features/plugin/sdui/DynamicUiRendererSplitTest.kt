package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.jetbrains.compose.resources.stringResource
import org.junit.Rule
import org.wip.plugintoolkit.api.sdui.AlertBannerNode
import org.wip.plugintoolkit.api.sdui.BadgeNode
import org.wip.plugintoolkit.api.sdui.ButtonNode
import org.wip.plugintoolkit.api.sdui.CheckboxNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.EmptyStateNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.ListItemNode
import org.wip.plugintoolkit.api.sdui.ProgressBarNode
import org.wip.plugintoolkit.api.sdui.RowNode
import org.wip.plugintoolkit.api.sdui.ScaffoldNode
import org.wip.plugintoolkit.api.sdui.SemanticColor
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.TabItem
import org.wip.plugintoolkit.api.sdui.TabsNode
import org.wip.plugintoolkit.api.sdui.TextInputNode
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.sdui_hide_secret
import plugintoolkit.composeapp.generated.resources.sdui_show_secret
import kotlin.test.Test
import kotlin.test.assertTrue

class DynamicUiRendererSplitTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun safeUiNodeRendererRendersAllSplitNodeFamiliesAndDispatchesEvents() {
        val events = mutableListOf<UiEvent>()

        val tree = ScaffoldNode(
            id = "scaffold",
            topBar = RowNode(
                id = "top_row",
                children = listOf(
                    TextNode(id = "header_title", text = "Split Header"),
                    BadgeNode(id = "header_badge", text = "READY", color = SemanticColor.SUCCESS)
                )
            ),
            content = SplitPaneNode(
                id = "split",
                resizable = false,
                first = ColumnNode(
                    id = "left_col",
                    children = listOf(
                        ButtonNode(id = "btn_run", label = "Run Action", action = "run"),
                        TextInputNode(id = "input_name", label = "Name", text = ""),
                        TextInputNode(id = "input_secret", label = "Token", text = "s3cr3t", isSecret = true),
                        SliderNode(id = "slider_vol", label = "Volume", value = 0.5, min = 0.0, max = 1.0),
                        CheckboxNode(id = "chk_ok", label = "Accept", checked = false),
                        ProgressBarNode(id = "prog_main", label = "Progress", progress = 0.4f),
                        ListItemNode(id = "list_item", title = "Sample Row", subtitle = "Row detail")
                    )
                ),
                second = TabsNode(
                    id = "tabs_main",
                    tabs = listOf(TabItem(key = "a", label = "Overview")),
                    selectedTabKey = "a",
                    content = ColumnNode(
                        id = "right_col",
                        children = listOf(
                            AlertBannerNode(
                                id = "banner_info",
                                title = "Notice",
                                message = "Split renderer active",
                                severity = SemanticColor.INFO
                            ),
                            EmptyStateNode(id = "empty_box", title = "No Items"),
                            ErrorBoundaryNode(id = "err_box", errorMessage = "Sample boundary error")
                        )
                    )
                )
            )
        )

        lateinit var showSecretLabel: String
        lateinit var hideSecretLabel: String

        composeTestRule.setContent {
            showSecretLabel = stringResource(Res.string.sdui_show_secret)
            hideSecretLabel = stringResource(Res.string.sdui_hide_secret)
            AppTheme(appearance = AppearanceSettings()) {
                SafeUiNodeRenderer(node = tree, onEvent = { events += it })
            }
        }

        // Verify chrome, data, layout, and error boundary nodes render
        composeTestRule.onNodeWithText("Split Header").assertIsDisplayed()
        composeTestRule.onNodeWithText("READY").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sample Row").assertIsDisplayed()
        composeTestRule.onNodeWithText("Notice").assertIsDisplayed()
        composeTestRule.onNodeWithText("Split renderer active").assertIsDisplayed()
        composeTestRule.onNodeWithText("No Items").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sample boundary error").assertIsDisplayed()

        // Verify button click event dispatch
        composeTestRule.onNodeWithText("Run Action").performClick()
        assertTrue(events.any { it is UiEvent.Click && it.nodeId == "btn_run" && it.action == "run" })

        // Verify checkbox event dispatch
        composeTestRule.onNodeWithText("Accept").performClick()
        assertTrue(events.any { it is UiEvent.ToggleChanged && it.nodeId == "chk_ok" && it.checked })

        // Verify text input dispatches TextChanged
        composeTestRule.onNodeWithText("Name").performTextInput("Alice")
        composeTestRule.waitForIdle()
        assertTrue(events.any { it is UiEvent.TextChanged && it.nodeId == "input_name" && it.text == "Alice" })

        // Verify secret field toggle button renders and can be toggled without crashing
        composeTestRule.onNodeWithContentDescription(showSecretLabel).performClick()
        composeTestRule.onNodeWithContentDescription(hideSecretLabel).assertIsDisplayed()
    }
}
