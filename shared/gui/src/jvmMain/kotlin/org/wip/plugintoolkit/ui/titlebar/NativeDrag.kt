package org.wip.plugintoolkit.ui.titlebar

import co.touchlab.kermit.Logger
import org.wip.plugintoolkit.core.utils.PlatformUtils
import java.awt.Window
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * JNI bridge to the bundled toolkit-win-drag.dll native library.
 *
 * Provides native Windows window dragging (Aero Snap) by calling
 * PostMessage(WM_NCLBUTTONDOWN, HTCAPTION) directly in Win32, which triggers
 * the OS modal move loop (TrackMoveSize) without requiring WS_CAPTION style or
 * any WndProc subclassing.
 *
 * The DLL is bundled as a classpath resource at /windows/toolkit-win-drag.dll,
 * verified against its build-time SHA-256 hash, and extracted into a private
 * temporary directory on first use.
 *
 * On non-Windows platforms all methods are no-ops that return false/Unit.
 */
object NativeDrag {

    private const val DLL_RESOURCE_PATH = "/windows/toolkit-win-drag.dll"
    private const val DLL_FILE_NAME = "toolkit-win-drag.dll"
    private const val TEMP_DIR_PREFIX = "plugintoolkit-native-"

    /**
     * Build-time SHA-256 digest of `src/jvmMain/resources/windows/toolkit-win-drag.dll`.
     * Recompute via `./gradlew :shared:gui:buildNativeDll` whenever `toolkit_drag.cpp` changes.
     */
    internal const val EXPECTED_DLL_SHA256 =
        "e2cbe3d55785efa732ea0caad13e37b88a26180d5affce6431ede441cda12fdc"

    @Volatile private var loadState: LoadState = LoadState.UNLOADED

    private sealed interface LoadState {
        data object UNLOADED : LoadState
        data object LOADED : LoadState
        data object FAILED : LoadState
    }

    // ── JNI external declarations (internal-only) ──────────────────────────────

    /**
     * Initializes the window for custom title bar rendering with native Aero Snap support:
     * enables necessary Win32 styles, subclasses WndProc for WM_NCCALCSIZE (removing native title bar),
     * enables WM_NCHITTEST title bar hit-testing, and activates DWM drop shadow + rounded corners.
     */
    @JvmStatic
    @JvmName("initWindow")
    internal external fun initWindow(hwnd: Long, titleBarHeightDp: Int, rightControlsWidthDp: Int): Boolean

    /**
     * Initiates the native OS interactive window move loop (Aero Snap).
     * Triggers SC_MOVE + 2 in DefWindowProc to enter TrackMoveSize.
     *
     * @param hwnd  Raw Win32 HWND as a Long (from [WindowFrameUtils.getHwndAsLong]).
     * @return true if the move was initiated, false on error.
     */
    @JvmStatic
    @JvmName("startWindowMove")
    internal external fun startWindowMove(hwnd: Long): Boolean

    /**
     * Enables the DWM drop shadow for an undecorated window (1px margin trick).
     * @param hwnd  Raw Win32 HWND as a Long.
     */
    @JvmStatic
    @JvmName("enableDropShadow")
    internal external fun enableDropShadow(hwnd: Long)

    /**
     * Enables Windows 11 rounded corners (DWMWCP_ROUND). No-op on Windows 10.
     * @param hwnd  Raw Win32 HWND as a Long.
     */
    @JvmStatic
    @JvmName("enableRoundedCorners")
    internal external fun enableRoundedCorners(hwnd: Long)

    /**
     * Sets the left offset of the draggable title bar in DP.
     * Any area to the left of this offset returns HTCLIENT (allowing normal Compose interactions).
     */
    @JvmStatic
    @JvmName("setLeftOffset")
    internal external fun setLeftOffset(hwnd: Long, leftOffsetDp: Int): Boolean

    /**
     * Sets non-draggable (interactive) exclusion rectangles in DP.
     * Points within these rectangles return HTCLIENT so Compose handles interaction.
     *
     * @param rects Flat array of [x, y, width, height, ...] in DP.
     */
    @JvmStatic
    @JvmName("setNonDraggableRects")
    internal external fun setNonDraggableRects(hwnd: Long, rects: IntArray): Boolean

    /**
     * Sets explicit draggable rectangles in DP.
     * When non-empty, ONLY points within these rectangles return HTCAPTION.
     */
    @JvmStatic
    @JvmName("setDraggableRects")
    internal external fun setDraggableRects(hwnd: Long, rects: IntArray): Boolean

    /**
     * Sets the Maximize/Restore button bounds in physical client pixels for Windows 11 Snap Layouts (`HTMAXBUTTON`).
     * Passing `widthPx <= 0` or `heightPx <= 0` clears the registered maximize button region.
     */
    @JvmStatic
    @JvmName("setMaximizeButtonRect")
    internal external fun setMaximizeButtonRect(
        hwnd: Long,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int
    ): Boolean

    // ── High-level safe wrappers ───────────────────────────────────────────────

    /**
     * Initializes the AWT window with custom chrome styles, WndProc subclassing,
     * title bar hit testing, drop shadow, and rounded corners.
     */
    fun initWindowFor(
        window: Window,
        titleBarHeightDp: Int = 38,
        rightControlsWidthDp: Int = 138
    ): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        return try {
            initWindow(hwnd, titleBarHeightDp, rightControlsWidthDp)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: initWindow failed" }
            false
        }
    }

    /**
     * Initiates the native OS window move loop for the given AWT Window.
     * Extracts and loads the DLL on first call. Falls back gracefully on failure.
     *
     * @return true if the move was initiated, false if unsupported or failed.
     */
    fun startWindowMoveFor(window: Window): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        return try {
            startWindowMove(hwnd)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: startWindowMove failed" }
            false
        }
    }

    /**
     * Enables DWM drop shadow for the given AWT Window.
     * Extracts and loads the DLL on first call.
     */
    fun enableDropShadowFor(window: Window) {
        if (!PlatformUtils.isWindows) return
        if (!ensureLoaded()) return
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return
        try {
            enableDropShadow(hwnd)
            enableRoundedCorners(hwnd)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: enableDropShadow failed" }
        }
    }

    // ── Dynamic draggable & non-draggable title bar area management ───────────

    data class TitleBarRect(val x: Int, val y: Int, val width: Int, val height: Int)

    private val nonDraggableRectsMap = ConcurrentHashMap<Window, ConcurrentHashMap<Any, TitleBarRect>>()

    /**
     * Dynamically sets the left offset of the draggable title bar in DP.
     * Anything to the left of this offset (e.g. sidebar width) returns HTCLIENT so Compose handles it.
     */
    fun setLeftOffsetFor(window: Window, leftOffsetDp: Int): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        return try {
            setLeftOffset(hwnd, leftOffsetDp)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: setLeftOffset failed" }
            false
        }
    }

    /**
     * Sets non-draggable exclusion rectangles in DP for the window.
     */
    fun setNonDraggableRectsFor(window: Window, rects: List<TitleBarRect>): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        val flatArray = IntArray(rects.size * 4)
        for (i in rects.indices) {
            val r = rects[i]
            val base = i * 4
            flatArray[base] = r.x
            flatArray[base + 1] = r.y
            flatArray[base + 2] = r.width
            flatArray[base + 3] = r.height
        }
        return try {
            setNonDraggableRects(hwnd, flatArray)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: setNonDraggableRects failed" }
            false
        }
    }

    /**
     * Sets explicit draggable rectangles in DP for the window.
     */
    fun setDraggableRectsFor(window: Window, rects: List<TitleBarRect>): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        val flatArray = IntArray(rects.size * 4)
        for (i in rects.indices) {
            val r = rects[i]
            val base = i * 4
            flatArray[base] = r.x
            flatArray[base + 1] = r.y
            flatArray[base + 2] = r.width
            flatArray[base + 3] = r.height
        }
        return try {
            setDraggableRects(hwnd, flatArray)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: setDraggableRects failed" }
            false
        }
    }

    /**
     * Sets the Maximize/Restore button bounds in DP so Windows 11 displays native Snap Layouts
     * when hovering over the button (`HTMAXBUTTON`).
     */
    fun setMaximizeButtonRectFor(window: Window, rect: TitleBarRect): Boolean {
        if (!PlatformUtils.isWindows) return false
        if (!ensureLoaded()) return false
        val hwnd = WindowFrameUtils.getHwndAsLong(window)
        if (hwnd == 0L) return false
        return try {
            setMaximizeButtonRect(hwnd, rect.x, rect.y, rect.width, rect.height)
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: setMaximizeButtonRect failed" }
            false
        }
    }

    /**
     * Clears the registered Maximize/Restore button bounds for the given window.
     */
    fun clearMaximizeButtonRectFor(window: Window): Boolean {
        return setMaximizeButtonRectFor(window, TitleBarRect(0, 0, 0, 0))
    }

    /**
     * Registers a non-draggable (interactive) component bounds in DP.
     */
    fun registerNonDraggableArea(window: Window, key: Any, rect: TitleBarRect) {
        nonDraggableRectsMap.compute(window) { _, existing ->
            (existing ?: ConcurrentHashMap()).apply {
                this[key] = rect
            }
        }
        syncNonDraggableRects(window)
    }

    /**
     * Unregisters a non-draggable area when a component is disposed, removing the outer
     * [Window] entry automatically once its last area is unregistered to prevent AWT leaks.
     */
    fun unregisterNonDraggableArea(window: Window, key: Any) {
        var removed = false
        nonDraggableRectsMap.computeIfPresent(window) { _, windowMap ->
            if (windowMap.remove(key) != null) {
                removed = true
            }
            if (windowMap.isEmpty()) null else windowMap
        }
        if (removed) {
            syncNonDraggableRects(window)
        }
    }

    /**
     * Removes all tracked state for [window] so disposed AWT windows (e.g., on titlebar mode
     * toggle or window close) are never retained in [nonDraggableRectsMap].
     */
    fun clearWindow(window: Window) {
        nonDraggableRectsMap.remove(window)
        if (window.isDisplayable) {
            setNonDraggableRectsFor(window, emptyList())
            clearMaximizeButtonRectFor(window)
        }
    }

    internal fun isWindowTracked(window: Window): Boolean = nonDraggableRectsMap.containsKey(window)

    internal fun trackedWindowCount(): Int = nonDraggableRectsMap.size

    private fun syncNonDraggableRects(window: Window) {
        if (!window.isDisplayable) return
        val rects = nonDraggableRectsMap[window]?.values?.toList() ?: emptyList()
        setNonDraggableRectsFor(window, rects)
    }

    // ── DLL loading ───────────────────────────────────────────────────────────

    /**
     * Ensures the native DLL is loaded. Thread-safe and idempotent.
     * @return true if the DLL is loaded and usable.
     */
    fun ensureLoaded(): Boolean {
        return when (loadState) {
            LoadState.LOADED -> true
            LoadState.FAILED -> false
            LoadState.UNLOADED -> synchronized(this) {
                if (loadState != LoadState.UNLOADED) {
                    loadState == LoadState.LOADED
                } else {
                    val success = extractAndLoad()
                    loadState = if (success) LoadState.LOADED else LoadState.FAILED
                    success
                }
            }
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    /**
     * Extracts the bundled native DLL into a private [Files.createTempDirectory] directory and
     * verifies its SHA-256 digest against [expectedSha256] both before writing and on disk
     * immediately prior to returning. Fails fast and cleans up temporary files on any mismatch
     * or missing resource stream.
     */
    internal fun extractAndVerifyDll(
        resourceProvider: () -> InputStream?,
        expectedSha256: String = EXPECTED_DLL_SHA256,
        tempDirParent: Path? = null
    ): File? {
        val stream = resourceProvider() ?: run {
            Logger.e { "NativeDrag: Resource not found on classpath: $DLL_RESOURCE_PATH" }
            return null
        }

        val bytes = stream.use { it.readBytes() }
        if (bytes.isEmpty()) {
            Logger.e { "NativeDrag: Resource stream was empty for $DLL_RESOURCE_PATH" }
            return null
        }

        val resourceHash = sha256Hex(bytes)
        if (!resourceHash.equals(expectedSha256, ignoreCase = true)) {
            Logger.e {
                "NativeDrag: Refusing to extract $DLL_FILE_NAME due to SHA-256 mismatch " +
                    "(expected=$expectedSha256, actual=$resourceHash)"
            }
            return null
        }

        val tempDir = if (tempDirParent != null) {
            Files.createTempDirectory(tempDirParent, TEMP_DIR_PREFIX)
        } else {
            Files.createTempDirectory(TEMP_DIR_PREFIX)
        }
        val dllPath = tempDir.resolve(DLL_FILE_NAME)

        return try {
            Files.write(dllPath, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            if (Files.isSymbolicLink(dllPath)) {
                Logger.e { "NativeDrag: Refusing to load $DLL_FILE_NAME because extracted path is a symlink" }
                cleanupTempExtraction(dllPath, tempDir)
                return null
            }
            val diskHash = sha256Hex(Files.readAllBytes(dllPath))
            if (!diskHash.equals(expectedSha256, ignoreCase = true)) {
                Logger.e {
                    "NativeDrag: Refusing to load $DLL_FILE_NAME; on-disk SHA-256 verification failed " +
                        "(expected=$expectedSha256, actual=$diskHash)"
                }
                cleanupTempExtraction(dllPath, tempDir)
                null
            } else {
                val dllFile = dllPath.toFile()
                dllFile.deleteOnExit()
                tempDir.toFile().deleteOnExit()
                dllFile
            }
        } catch (e: Throwable) {
            cleanupTempExtraction(dllPath, tempDir)
            throw e
        }
    }

    private fun cleanupTempExtraction(dllPath: Path, tempDir: Path) {
        runCatching { Files.deleteIfExists(dllPath) }
        runCatching { Files.deleteIfExists(tempDir) }
    }

    private fun extractAndLoad(): Boolean {
        return try {
            val verifiedDll = extractAndVerifyDll(
                resourceProvider = { NativeDrag::class.java.getResourceAsStream(DLL_RESOURCE_PATH) },
                expectedSha256 = EXPECTED_DLL_SHA256
            ) ?: return false

            System.load(verifiedDll.absolutePath)
            Logger.d { "NativeDrag: Verified and loaded $DLL_FILE_NAME from ${verifiedDll.absolutePath}" }
            true
        } catch (e: Throwable) {
            Logger.w(e) { "NativeDrag: Failed to extract/load $DLL_FILE_NAME" }
            false
        }
    }
}
