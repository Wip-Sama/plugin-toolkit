package org.wip.plugintoolkit.control

import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.control.model.GuiNavigationTarget

/**
 * Bridge invoked by the control plane to drive Desktop GUI window focus, navigation,
 * and interactive SDUI tool launches without coupling `:shared:control` to Compose.
 */
interface GuiBridge {
    val isGuiAvailable: Boolean

    suspend fun focusWindow(): Boolean

    suspend fun navigate(target: GuiNavigationTarget): Boolean

    suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String? = null,
        initialParameters: Map<String, JsonElement> = emptyMap()
    ): Boolean
}

/**
 * Default [GuiBridge] used in headless standalone CLI/daemon/MCP sessions.
 */
object NoOpGuiBridge : GuiBridge {
    override val isGuiAvailable: Boolean = false
    override suspend fun focusWindow(): Boolean = false
    override suspend fun navigate(target: GuiNavigationTarget): Boolean = false
    override suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean = false
}
