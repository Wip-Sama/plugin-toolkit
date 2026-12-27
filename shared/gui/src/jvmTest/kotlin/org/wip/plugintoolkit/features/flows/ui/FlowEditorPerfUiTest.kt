package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.ConditionGroup
import org.wip.plugintoolkit.api.ConditionOperator
import org.wip.plugintoolkit.api.ConditionSource
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterCondition
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.ui.canvas.BoardGridAndConnectionsCanvas
import org.wip.plugintoolkit.features.flows.ui.canvas.BoardInteractionState
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorState
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import org.wip.plugintoolkit.shared.components.LocalOverlayHost
import org.wip.plugintoolkit.shared.components.OverlayHost
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class FlowEditorPerfUiTest {

    @AfterTest
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun orderBadgeDoesNotHideOverlayOnInitialCompositionAndUsesSingleScaledBounds() = runComposeUiTest {
        var hideCount = 0
        var lastShownBounds: Rect? = null
        var lastOnDismiss: (() -> Unit)? = null

        val spyOverlay = object : OverlayHost {
            override fun show(bounds: Rect, onDismiss: () -> Unit, content: @Composable () -> Unit) {
                lastShownBounds = bounds
                lastOnDismiss = onDismiss
            }

            override fun hide() {
                hideCount++
            }
        }

        val scale = 2f
        val boardOffset = Offset(100f, 50f)
        val sourcePos = Offset(100f, 200f)
        val targetPos = Offset(300f, 400f)
        val conn = Connection(
            sourceNodeId = 1L,
            sourcePortId = "out",
            targetNodeId = 2L,
            targetPortId = "in",
            orderIndex = 1
        )
        val flow = Flow(name = "OrderTest", connections = listOf(conn))
        val state = FlowEditorState(
            flow = flow,
            scale = scale,
            offset = ModelOffset(boardOffset.x, boardOffset.y)
        )

        setContent {
            AppTheme(AppearanceSettings()) {
                CompositionLocalProvider(LocalOverlayHost provides spyOverlay) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        BoardCanvas(
                            state = state,
                            flow = flow,
                            onPan = {},
                            onZoom = { _, _, _ -> },
                            isDrawingConnection = false,
                            draggingNodeFromPalette = null,
                            getPortBoardPosition = { nodeId, _, isOutput ->
                                when {
                                    nodeId == 1L && isOutput -> sourcePos
                                    nodeId == 2L && !isOutput -> targetPos
                                    else -> null
                                }
                            },
                            highlightedPortId = null,
                            highlightedNodeId = null,
                            connectionStartNodeId = null,
                            connectionStartPortId = null,
                            connectionStartIsOutput = true,
                            connectionCurrentPos = Offset.Zero,
                            onBoardLayoutCoordinatesChanged = {},
                            onBoardSizeChanged = {},
                            onDeleteConnection = {},
                            onDetachConnection = { _, _, _ -> },
                            onConnectionDrag = {},
                            onConnectionDrop = {},
                            onMoveConnectionFirst = {},
                            onMoveConnectionLast = {},
                            selectedNodeIds = emptySet(),
                            onSelectNodes = {},
                            onClearSelection = {},
                            onDeleteSelectedNodes = {},
                            onCopy = {},
                            onPaste = {},
                            onUndo = {},
                            onRedo = {},
                            nodeSizes = emptyMap(),
                            content = { _, _, _ -> }
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertEquals(0, hideCount, "Order badge must not call overlay.hide() on initial showMenu=false composition")

        onNodeWithTag("order_badge_1_2").performClick()
        waitForIdle()

        val expected = computeOrderBadgeScreenMidpoint(sourcePos, targetPos, scale, boardOffset)
        val shownBounds = lastShownBounds
        assertNotNull(shownBounds)
        assertEquals(expected.x, shownBounds.left, absoluteTolerance = 0.5f)
        assertEquals(expected.y, shownBounds.top, absoluteTolerance = 0.5f)

        lastOnDismiss?.invoke()
        waitForIdle()
        assertEquals(1, hideCount)
    }

    @Test
    fun nodeComponentAndInputPortRowComposeWithoutPluginManagerInKoin() = runComposeUiTest {
        stopKoin()
        startKoin {
            modules(
                module {
                    single<SemanticRegistry> { mockk(relaxed = true) }
                }
            )
        }

        val pluginInfo = PluginInfo(id = "test.plugin", name = "Test Plugin", version = "1.0.0", description = "Desc")
        val stringType = DataType.Primitive(PrimitiveType.STRING)
        val capability = Capability(
            name = "sample_cap",
            description = "Sample",
            parameters = mapOf(
                "mode" to ParameterMetadata(type = stringType, description = "Mode"),
                "detail" to ParameterMetadata(type = stringType, description = "Detail")
            ),
            returnType = stringType
        )
        val node = Node.CapabilityNode(
            id = 42L,
            position = ModelOffset(10f, 20f),
            pluginInfo = pluginInfo,
            capability = capability,
            inputs = listOf(
                InputPort(id = "mode", name = "Mode", dataType = stringType, value = "advanced"),
                InputPort(
                    id = "detail",
                    name = "Detail",
                    dataType = stringType,
                    condition = ConditionGroup.of(
                        ParameterCondition(
                            source = ConditionSource.LOCK,
                            target = "feature_lock",
                            operator = ConditionOperator.EQUALS,
                            value = "true"
                        )
                    )
                )
            ),
            outputs = listOf(OutputPort(id = "out", name = "Out", dataType = stringType))
        )

        setContent {
            AppTheme(AppearanceSettings()) {
                NodeComponent(
                    node = node,
                    connectedInputPortIds = emptySet(),
                    connectedOutputPortIds = emptySet(),
                    providedSettings = mapOf("api_mode" to JsonPrimitive("fast")),
                    providedLocks = mapOf("feature_lock" to true),
                    onMove = { _, _, _, _ -> },
                    onEndMove = {},
                    onDelete = {},
                    onExpand = {},
                    onUpdateValue = { _, _, _ -> },
                    onStartConnection = { _, _, _ -> },
                    stateScale = 1f,
                    stateOffset = Offset.Zero
                )
            }
        }

        waitForIdle()
        onNodeWithTag("node_card_42").assertExists()
        onNodeWithTag("port_row_42_detail").assertExists()
    }

    @Test
    fun incrementingPortLayoutVersionDoesNotRecomposeBoardGridCanvas() = runComposeUiTest {
        val version = mutableLongStateOf(0L)
        var parentCompositionCount = 0

        val flow = Flow(name = "PerfTest")
        val state = FlowEditorState(flow = flow)

        setContent {
            val interactionState = remember { BoardInteractionState() }
            AppTheme(AppearanceSettings()) {
                SideEffect {
                    parentCompositionCount++
                }
                BoardGridAndConnectionsCanvas(
                    state = state,
                    flow = flow,
                    interactionState = interactionState,
                    isDrawingConnection = false,
                    connectionStartNodeId = null,
                    connectionStartPortId = null,
                    connectionStartIsOutput = true,
                    highlightedPortId = null,
                    highlightedNodeId = null,
                    getPortBoardPosition = { _, _, _ -> null },
                    portLayoutVersion = version
                )
            }
        }

        waitForIdle()
        val baselineCount = parentCompositionCount

        runOnIdle {
            version.longValue++
            version.longValue++
            version.longValue++
        }
        waitForIdle()

        assertEquals(
            baselineCount,
            parentCompositionCount,
            "Incrementing draw-phase portLayoutVersion must not trigger recomposition"
        )
    }
}
