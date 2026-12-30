package org.wip.plugintoolkit.features.navigation

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.wip.plugintoolkit.features.navigation.model.Screen

/**
 * Process-local navigation event bus allowing external control-plane commands
 * (CLI, future MCP) to navigate the running Desktop GUI safely onto any [Screen].
 */
class GuiNavigationBus {
    private val _requests = MutableSharedFlow<Screen>(extraBufferCapacity = 8)
    val requests: SharedFlow<Screen> = _requests.asSharedFlow()

    fun navigateTo(screen: Screen): Boolean = _requests.tryEmit(screen)
}
