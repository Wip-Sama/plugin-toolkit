package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.jetbrains.compose.resources.stringResource
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.FileAccess
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_hide_advanced
import plugintoolkit.composeapp.generated.resources.action_show_advanced
import plugintoolkit.composeapp.generated.resources.advanced_parameters_section
import plugintoolkit.composeapp.generated.resources.plugin_access_delete
import plugintoolkit.composeapp.generated.resources.plugin_access_read
import plugintoolkit.composeapp.generated.resources.plugin_access_write
import plugintoolkit.composeapp.generated.resources.plugin_execution_inputs
import kotlin.test.Test
import kotlin.test.assertTrue

class ExecutionParametersCardTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun setUp() {
        stopKoin()
        startKoin {
            modules(
                module {
                    single<SemanticRegistry> { DefaultSemanticRegistry() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun executionParametersCardDisplaysHeaderGroupsAndAdvancedToggle() {
        var saveResults by mutableStateOf(false)
        var chapterNumber by mutableStateOf("76")
        var advancedFlag by mutableStateOf("false")

        val params = listOf(
            ExecutionParameter(
                name = "Chapter Number",
                value = chapterNumber,
                metadata = ParameterMetadata(
                    description = "Chapter index",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    required = true,
                    role = ParameterRole.STANDARD
                ),
                onValueChange = { chapterNumber = it }
            ),
            ExecutionParameter(
                name = "Debug Trace",
                value = advancedFlag,
                metadata = ParameterMetadata(
                    description = "Enable verbose trace",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    required = false,
                    role = ParameterRole.STANDARD,
                    isAdvanced = true
                ),
                onValueChange = { advancedFlag = it }
            )
        )

        var executionInputsLabel = ""
        var readFilesLabel = ""
        var writeFilesLabel = ""
        var deleteFilesLabel = ""
        var showAdvancedLabel = ""
        var hideAdvancedLabel = ""
        var advancedSectionLabel = ""

        composeTestRule.setContent {
            executionInputsLabel = stringResource(Res.string.plugin_execution_inputs)
            readFilesLabel = stringResource(Res.string.plugin_access_read)
            writeFilesLabel = stringResource(Res.string.plugin_access_write)
            deleteFilesLabel = stringResource(Res.string.plugin_access_delete)
            showAdvancedLabel = stringResource(Res.string.action_show_advanced)
            hideAdvancedLabel = stringResource(Res.string.action_hide_advanced)
            advancedSectionLabel = stringResource(Res.string.advanced_parameters_section)

            MaterialExpressiveTheme {
                ExecutionParametersCard(
                    title = "Run Flow: Demo Pipeline",
                    icon = Icons.Default.PlayArrow,
                    description = "Executes all nodes in topological order.",
                    fileAccess = FileAccess(readsFiles = true, writesFiles = true, isDestructive = true),
                    isDestructive = true,
                    saveResults = saveResults,
                    onSaveResultsChange = { saveResults = it },
                    parameters = params
                )
            }
        }

        composeTestRule.onNodeWithText("Run Flow: Demo Pipeline").assertIsDisplayed()
        composeTestRule.onNodeWithText("Executes all nodes in topological order.").assertIsDisplayed()
        composeTestRule.onNodeWithText(executionInputsLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(readFilesLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(writeFilesLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(deleteFilesLabel).assertIsDisplayed()

        // Toggle advanced parameters section
        composeTestRule.onNodeWithText(showAdvancedLabel).assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(hideAdvancedLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(advancedSectionLabel).assertIsDisplayed()
        assertTrue(chapterNumber == "76")
    }
}
