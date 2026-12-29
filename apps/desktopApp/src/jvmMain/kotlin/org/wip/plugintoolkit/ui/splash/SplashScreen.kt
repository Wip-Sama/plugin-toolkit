package org.wip.plugintoolkit.ui.splash

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.awt.geom.Arc2D
import java.awt.geom.RoundRectangle2D
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.ImageIcon
import javax.swing.JWindow
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.math.floor
import kotlin.math.pow

internal const val SPLASH_LOGO_CLASSPATH_RESOURCE =
    "composeResources/plugintoolkit.composeapp.generated.resources/drawable/splash_logo.png"

private const val SPLASH_WIDTH = 400
private const val SPLASH_HEIGHT = 300
private const val SPLASH_CORNER_ARC = 32
private const val SPLASH_FRAME_DELAY_MS = 16L
private const val SPLASH_RENDER_JOIN_TIMEOUT_MS = 500L
private const val SPLASH_BG_RGB = 30
private const val SPLASH_SPINNER_R = 100
private const val SPLASH_SPINNER_G = 181
private const val SPLASH_SPINNER_B = 246

internal fun loadSplashLogo(
    classLoader: ClassLoader? = SplashWindow::class.java.classLoader
): Image? {
    val resourceUrl = classLoader?.getResource(SPLASH_LOGO_CLASSPATH_RESOURCE)
        ?: Thread.currentThread().contextClassLoader?.getResource(SPLASH_LOGO_CLASSPATH_RESOURCE)
        ?: return null
    return ImageIcon(resourceUrl).image
}

private fun renderSplashFrame(
    g2: Graphics2D,
    text: String,
    logo: Image?
) {
    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)

    // Draw background
    g2.color = Color(SPLASH_BG_RGB, SPLASH_BG_RGB, SPLASH_BG_RGB)
    g2.fillRoundRect(0, 0, SPLASH_WIDTH, SPLASH_HEIGHT, SPLASH_CORNER_ARC, SPLASH_CORNER_ARC)

    // Draw logo
    if (logo != null) {
        g2.drawImage(logo, 152, 40, 96, 96, null)
    }

    // Draw Spinner
    val time = System.nanoTime() / 1_000_000.0
    val cycleTime = 1333.0
    val cycles = time / cycleTime
    val baseRotation = (time / 2000.0) * -360.0
    val cycleOffset = floor(cycles) * -260.0
    val cycleFraction = cycles - floor(cycles)

    val p = if (cycleFraction < 0.5) cycleFraction * 2.0 else (cycleFraction - 0.5) * 2.0
    val eased = if (p < 0.5) 4 * p * p * p else 1 - (-2 * p + 2).pow(3.0) / 2

    val start: Double
    val extent: Double

    if (cycleFraction < 0.5) {
        extent = 10.0 + eased * 260.0
        start = baseRotation + cycleOffset
    } else {
        extent = 270.0 - eased * 260.0
        start = baseRotation + cycleOffset - (eased * 260.0)
    }

    g2.stroke = BasicStroke(6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    g2.color = Color(SPLASH_SPINNER_R, SPLASH_SPINNER_G, SPLASH_SPINNER_B)
    val arc = Arc2D.Double(168.0, 168.0, 64.0, 64.0, start, -extent, Arc2D.OPEN)
    g2.draw(arc)

    // Draw text
    g2.color = Color.WHITE
    g2.font = if (g2.font != null) {
        g2.font.deriveFont(16f)
    } else {
        Font("SansSerif", Font.PLAIN, 16)
    }
    val fm = g2.fontMetrics
    val textWidth = fm.stringWidth(text)
    g2.drawString(text, (SPLASH_WIDTH - textWidth) / 2, 270)
}

class SplashWindow(val window: JWindow) {
    @Volatile
    private var text = "Starting Plugin Toolkit..."

    @Volatile
    private var running = true

    private val renderLock = Any()
    private val disposed = AtomicBoolean(false)

    @Volatile
    private var renderThread: Thread? = null

    init {
        val logo = loadSplashLogo()

        if (!window.isDisplayable) {
            try {
                window.addNotify()
            } catch (_: Throwable) {}
        }

        try {
            window.createBufferStrategy(2)
        } catch (_: Throwable) {}

        val bs = window.bufferStrategy

        if (bs != null) {
            renderThread = thread(isDaemon = true, name = "SplashRenderThread") {
                while (running && !Thread.currentThread().isInterrupted) {
                    val shouldContinue = synchronized(renderLock) {
                        if (!running || !window.isDisplayable) {
                            false
                        } else {
                            try {
                                val g = bs.drawGraphics as? Graphics2D
                                if (g != null) {
                                    try {
                                        renderSplashFrame(g, text, logo)
                                    } finally {
                                        g.dispose()
                                    }
                                    if (!bs.contentsLost()) {
                                        bs.show()
                                    }
                                }
                                true
                            } catch (_: Throwable) {
                                false
                            }
                        }
                    }
                    if (!shouldContinue) break
                    try {
                        Thread.sleep(SPLASH_FRAME_DELAY_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    internal fun isRenderThreadAlive(): Boolean = renderThread?.isAlive == true

    fun updateText(newText: String) {
        text = newText
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        running = false
        val threadToJoin = renderThread
        threadToJoin?.interrupt()
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(SPLASH_RENDER_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        val closeAction = Runnable {
            synchronized(renderLock) {
                try {
                    window.isVisible = false
                    window.dispose()
                } catch (_: Throwable) {}
            }
        }

        if (SwingUtilities.isEventDispatchThread()) {
            closeAction.run()
        } else {
            SwingUtilities.invokeLater(closeAction)
        }
    }
}

fun showSplashWindow(): SplashWindow {
    val window = JWindow()
    window.size = Dimension(SPLASH_WIDTH, SPLASH_HEIGHT)
    window.setLocationRelativeTo(null) // center on screen
    window.background = Color(SPLASH_BG_RGB, SPLASH_BG_RGB, SPLASH_BG_RGB)
    window.shape = RoundRectangle2D.Double(
        0.0,
        0.0,
        SPLASH_WIDTH.toDouble(),
        SPLASH_HEIGHT.toDouble(),
        SPLASH_CORNER_ARC.toDouble(),
        SPLASH_CORNER_ARC.toDouble()
    )
    window.ignoreRepaint = true
    window.isVisible = true
    return SplashWindow(window)
}
