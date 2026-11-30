package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Rect
import android.view.Display
import android.view.SurfaceControl
import android.view.View
import com.miko.glasslayer.transsion.xposed.glass.BackdropCapture
import com.miko.glasslayer.transsion.xposed.glass.BackdropClient
import com.miko.glasslayer.transsion.xposed.glass.BackdropFrame
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass

/**
 * Captures the screen behind the shade while a wipe runs.
 *
 * XOS blurs the whole `NotificationShade` window at the window level (`BlurUtils.applyBlur`), and the compositor applies
 * that blur to the full window, so no view clip can cut it: the blurred background used to stay visible below the divider.
 * This client grabs the screen underneath the shade (the shade window layer is excluded), and the divider layer paints the
 * untouched capture only below its edge, so the wipe reveals a sharp background while the stock blur keeps covering the
 * part above the edge. Capture only runs while the shade is partly open; at rest nothing is captured.
 */
internal object ShadeBackdrop : BackdropClient {

    private const val SCALE = 0.75f
    private const val FPS = 30f

    @Volatile
    var frame: BackdropFrame? = null
        private set

    @Volatile
    private var bounds = Rect()

    @Volatile
    private var display = Display.DEFAULT_DISPLAY

    private var registered = false

    override val displayId: Int
        get() = display

    override val preferredScale: Float
        get() = SCALE

    override val preferredBlur: Float
        get() = 0f

    override val wantsFullDisplay: Boolean
        get() = true

    override val refreshRate: Float
        get() = FPS

    override val captureToken: Any? get() = null

    override fun captureRect(out: Rect): Boolean {
        val area = bounds
        if (area.width() <= 0 || area.height() <= 0) return false
        out.set(0, 0, area.width(), area.height())
        return true
    }

    override fun excludeLayers(out: MutableCollection<SurfaceControl>) {
        // Every system window (the shade itself, the status and navigation bars) is left out, so only what is behind the
        // shade is captured.
        ComposeLiquidGlass.excludeLayers(out)
    }

    override fun onBackdrop(frame: BackdropFrame) {
        this.frame = frame
        ShadeEdgeGlass.onBackdropFrame()
    }

    fun start(window: View) {
        bounds.set(0, 0, window.width, window.height)
        display = window.display?.displayId ?: Display.DEFAULT_DISPLAY
        if (registered) return
        registered = true
        ComposeLiquidGlass.ensureExcluded(window)
        BackdropCapture.register(this)
    }

    fun stop() {
        if (!registered) return
        registered = false
        frame = null
        BackdropCapture.unregister(this)
    }
}
