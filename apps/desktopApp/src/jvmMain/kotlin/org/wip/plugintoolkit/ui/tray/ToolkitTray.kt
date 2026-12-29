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
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import kotlin.math.roundToInt

private const val TRAY_ICON_SIZE_WINDOWS = 16f
private const val TRAY_ICON_SIZE_LINUX_MAC = 22f
private const val TRAY_ICON_SIZE_FALLBACK = 32f
private const val MIN_DPI_SCALE = 1f
private const val MAX_DPI_SCALE = 4f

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
 * Resolves the active display DPI scaling factor for crisp system tray rendering,
 * falling back cleanly to `1f` in headless environments.
 */
internal fun resolveDisplayDpiScale(): Float = try {
    if (GraphicsEnvironment.isHeadless()) {
        MIN_DPI_SCALE
    } else {
        val transform = GraphicsEnvironment.getLocalGraphicsEnvironment()
            .defaultScreenDevice
            .defaultConfiguration
            .defaultTransform
        val raw = maxOf(transform.scaleX, transform.scaleY).toFloat()
        if (!raw.isFinite()) MIN_DPI_SCALE else raw.coerceIn(MIN_DPI_SCALE, MAX_DPI_SCALE)
    }
} catch (_: Throwable) {
    MIN_DPI_SCALE
}

/**
 * Scales the logical platform tray icon [baseSize] by [dpiScale] (clamped to `[1f, 4f]`).
 */
internal fun computeScaledTrayIconSize(baseSize: Size, dpiScale: Float): Size {
    val safeScale = if (!dpiScale.isFinite()) {
        MIN_DPI_SCALE
    } else {
        dpiScale.coerceIn(MIN_DPI_SCALE, MAX_DPI_SCALE)
    }
    return Size(
        width = (baseSize.width * safeScale).roundToInt().toFloat(),
        height = (baseSize.height * safeScale).roundToInt().toFloat()
    )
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
    val dpiScale = remember { resolveDisplayDpiScale() }
    val iconSize = remember(dpiScale) { computeScaledTrayIconSize(platformTrayIconSize(), dpiScale) }

    val awtImage = remember(icon, dpiScale, iconSize) {
        icon.toAwtImage(Density(dpiScale), LayoutDirection.Ltr, iconSize)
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
