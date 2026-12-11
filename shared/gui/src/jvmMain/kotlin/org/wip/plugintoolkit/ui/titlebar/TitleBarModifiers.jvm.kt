package org.wip.plugintoolkit.ui.titlebar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import org.wip.plugintoolkit.core.utils.PlatformUtils
import kotlin.math.roundToInt

private const val WINDOWS_11_MIN_BUILD = 22000

private val isWindows11OrLater: Boolean by lazy {
    if (!PlatformUtils.isWindows) return@lazy false
    val osName = System.getProperty("os.name", "")
    if (osName.contains("Windows 11", ignoreCase = true)) return@lazy true
    runCatching {
        val buildStr = Advapi32Util.registryGetStringValue(
            WinReg.HKEY_LOCAL_MACHINE,
            "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion",
            "CurrentBuildNumber"
        )
        (buildStr.toIntOrNull() ?: 0) >= WINDOWS_11_MIN_BUILD
    }.getOrDefault(false)
}

@Composable
actual fun Modifier.nonDraggableTitleBar(key: Any?): Modifier {
    if (!PlatformUtils.isWindows) return this

    val window = LocalWindowScope.current?.window ?: return this
    val density = LocalDensity.current
    val itemKey = remember(key) { key ?: Any() }

    DisposableEffect(window, itemKey) {
        onDispose {
            NativeDrag.unregisterNonDraggableArea(window, itemKey)
        }
    }

    return this.onGloballyPositioned { coordinates ->
        if (coordinates.isAttached) {
            val pos = coordinates.positionInWindow()
            val size = coordinates.size
            val xDp = (pos.x / density.density).roundToInt()
            val yDp = (pos.y / density.density).roundToInt()
            val widthDp = (size.width / density.density).roundToInt()
            val heightDp = (size.height / density.density).roundToInt()

            NativeDrag.registerNonDraggableArea(
                window = window,
                key = itemKey,
                rect = NativeDrag.TitleBarRect(
                    x = xDp,
                    y = yDp,
                    width = widthDp,
                    height = heightDp
                )
            )
        }
    }
}

@Composable
actual fun TitleBarLeftOffsetSync(leftOffsetDp: Int) {
    if (!PlatformUtils.isWindows) return
    val window = LocalWindowScope.current?.window ?: return

    LaunchedEffect(window, leftOffsetDp) {
        NativeDrag.setLeftOffsetFor(window, leftOffsetDp)
    }
}

@Composable
actual fun Modifier.maximizeButtonHitTarget(): Modifier {
    if (!PlatformUtils.isWindows) return this

    val window = LocalWindowScope.current?.window ?: return this

    DisposableEffect(window) {
        onDispose {
            NativeDrag.clearMaximizeButtonRectFor(window)
        }
    }

    return this.onGloballyPositioned { coordinates ->
        if (coordinates.isAttached) {
            val pos = coordinates.positionInWindow()
            val size = coordinates.size
            // Pass physical client pixels directly so hit-testing stays exact regardless
            // of Windows DPI scaling or in-app LocalDensity scaling overrides.
            NativeDrag.setMaximizeButtonRectFor(
                window = window,
                rect = NativeDrag.TitleBarRect(
                    x = pos.x.roundToInt(),
                    y = pos.y.roundToInt(),
                    width = size.width,
                    height = size.height
                )
            )
        }
    }
}

actual fun supportsNativeSnapLayouts(): Boolean = isWindows11OrLater
