package org.wip.plugintoolkit.ui.tray

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.TrayState
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.wip.plugintoolkit.core.utils.PlatformUtils
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent

private const val TRAY_ICON_SIZE_WINDOWS = 16f
private const val TRAY_ICON_SIZE_LINUX_MAC = 22f
private const val TRAY_ICON_SIZE_FALLBACK = 32f

/**
 * Determines whether a mouse click event on the system tray icon should immediately open
 * and focus the application window.
 *
 * On Windows and Linux, a single left-click ([MouseEvent.BUTTON1]) opens the app while
 * right-click opens the context menu. On macOS, left-click natively opens the menu bar popup.
 */
internal fun shouldOpenOnTrayMouseClick(
    button: Int,
    clickCount: Int,
    isMacOS: Boolean = PlatformUtils.isMac
): Boolean = !isMacOS && button == MouseEvent.BUTTON1 && clickCount == 1

private fun platformTrayIconSize(): Size = when {
    PlatformUtils.isWindows -> Size(TRAY_ICON_SIZE_WINDOWS, TRAY_ICON_SIZE_WINDOWS)
    PlatformUtils.isLinux || PlatformUtils.isMac -> Size(TRAY_ICON_SIZE_LINUX_MAC, TRAY_ICON_SIZE_LINUX_MAC)
    else -> Size(TRAY_ICON_SIZE_FALLBACK, TRAY_ICON_SIZE_FALLBACK)
}

/**
 * Desktop system tray integration supporting single left-click to open/focus the application
 * alongside the standard right-click context menu ("Open" / "Exit") and tray notifications.
 */
@Composable
fun ToolkitTray(
    icon: Painter,
    state: TrayState,
    tooltip: String,
    openLabel: String,
    exitLabel: String,
    onOpen: () -> Unit,
    onExit: () -> Unit
) {
    val isSupported = remember {
        try {
            SystemTray.isSupported()
        } catch (_: Throwable) {
            false
        }
    }
    if (!isSupported) return

    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnExit by rememberUpdatedState(onExit)
    val iconSize = remember { platformTrayIconSize() }

    val awtImage = remember(icon, iconSize) {
        icon.toAwtImage(Density(1f), LayoutDirection.Ltr, iconSize)
    }

    val openMenuItem = remember {
        MenuItem(openLabel).apply {
            addActionListener { currentOnOpen() }
        }
    }
    val exitMenuItem = remember {
        MenuItem(exitLabel).apply {
            addActionListener { currentOnExit() }
        }
    }
    val popupMenu = remember {
        PopupMenu().apply {
            add(openMenuItem)
            addSeparator()
            add(exitMenuItem)
        }
    }

    val trayIcon = remember {
        TrayIcon(awtImage, tooltip, popupMenu).apply {
            isImageAutoSize = true
            addActionListener {
                Logger.d { "Tray: Action event received, opening window" }
                currentOnOpen()
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (shouldOpenOnTrayMouseClick(e.button, e.clickCount)) {
                        Logger.d { "Tray: Single left-click received, opening window" }
                        currentOnOpen()
                    }
                }
            })
        }
    }

    SideEffect {
        if (trayIcon.image != awtImage) trayIcon.image = awtImage
        if (trayIcon.toolTip != tooltip) trayIcon.toolTip = tooltip
        if (openMenuItem.label != openLabel) openMenuItem.label = openLabel
        if (exitMenuItem.label != exitLabel) exitMenuItem.label = exitLabel
    }

    val coroutineScope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        try {
            SystemTray.getSystemTray().add(trayIcon)
        } catch (t: Throwable) {
            Logger.w(t) { "Tray: Failed to add icon to system tray" }
        }

        val notificationJob = state.notificationFlow
            .onEach { notification ->
                val messageType = when (notification.type) {
                    Notification.Type.None -> TrayIcon.MessageType.NONE
                    Notification.Type.Info -> TrayIcon.MessageType.INFO
                    Notification.Type.Warning -> TrayIcon.MessageType.WARNING
                    Notification.Type.Error -> TrayIcon.MessageType.ERROR
                }
                trayIcon.displayMessage(notification.title, notification.message, messageType)
            }
            .launchIn(coroutineScope)

        onDispose {
            notificationJob.cancel()
            try {
                SystemTray.getSystemTray().remove(trayIcon)
            } catch (t: Throwable) {
                Logger.w(t) { "Tray: Failed to remove icon from system tray" }
            }
        }
    }
}
