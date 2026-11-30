package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter
import com.miko.glasslayer.transsion.xposed.hook.intercept
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Dim slider and glass divider for the XOS notification shade / control centre.
 *
 * Targets read from TranSystemUI (classes2.dex / classes3.dex):
 *  - `ShadeExpansionChangeEvent(float, boolean, boolean)`: XOS builds it in `ShadeExpansionStateManager.dispatchPanelExpansionChanged`
 *    from `max(fraction, ccFraction)`, so the first argument is the expansion of the notification centre or of the control
 *    centre, whichever is moving. Hooking the constructor (and not the dispatcher) keeps working if R8 inlined the dispatcher.
 *  - `NotificationShadeWindowView` (a FrameLayout through WindowRootView): the window that hosts both panels. The divider
 *    overlay and the fallback dim layer are added to it.
 *  - `PanelBlurView.draw(Canvas)`: draws the blurred background (bitmap background, or the BlurTextureView child) and then
 *    the blur colour. The dim is drawn right after it, so only the background is dimmed and never the tiles or notifications.
 *
 * Dim: drawn on the shade's PanelBlurView when it is the one on screen, otherwise by [ShadeEdgeView.Layer.DIM] placed above
 * `scrim_behind`. The two never stack: the overlay layer stays quiet while the blur view has drawn its dim in the last
 * [PANEL_DIM_HOLD_MS] ms.
 *
 * Divider: [ShadeEdgeView.Layer.EDGE] is the top-most child. Its lower edge follows the expansion (wipe in on open, wipe out on
 * close) and is a live liquid-glass lip, with a plain gradient when live glass is not available.
 */
object ShadeEdgeGlass {

    internal const val PANEL_DIM_HOLD_MS = 250L

    private const val SHADE_WINDOW = "${SystemUiModule.PACKAGE}.shade.NotificationShadeWindowView"
    private const val SHADE_WINDOW_SUFFIX = "NotificationShadeWindowView"
    private const val EXPANSION_EVENT = "${SystemUiModule.PACKAGE}.shade.ShadeExpansionChangeEvent"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val SCRIM_BEHIND = "scrim_behind"
    private const val OPAQUE = 255

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windows = WeakHashMap<ViewGroup, List<ShadeEdgeView>>()
    private val blurViews = WeakHashMap<View, Boolean>()
    private val panelIds = HashMap<Int, Boolean>()
    private val noted = HashSet<String>()

    /** Expansion of the notification centre or control centre, 0 = closed, 1 = fully open. */
    @Volatile
    internal var progress = 0f
        private set

    /** False until the first expansion event arrives, so a dead expansion hook never leaves the dim switched off. */
    @Volatile
    internal var expansionSeen = false
        private set

    @Volatile
    internal var panelDimAt = 0L
        private set

    internal val shadeOpen: Boolean
        get() = !expansionSeen || progress > 0f

    fun install(): Int {
        var hooks = 0

        hooks += HookEnv.findClass(SHADE_WINDOW).hookAllAfter("onAttachedToWindow") { chain, _ ->
            val window = chain.thisObject as? ViewGroup
            if (window != null) mainHandler.post { Guard.run("ShadeEdgeGlass.attach", Unit) { attach(window) } }
        }

        hooks += HookEnv.findClass(EXPANSION_EVENT)?.declaredConstructors?.count { constructor ->
            constructor.intercept { chain ->
                val result = chain.proceed()
                val fraction = chain.args.getOrNull(0) as? Float
                if (fraction != null) Guard.run("ShadeEdgeGlass.expansion", Unit) { onExpansion(fraction) }
                result
            } != null
        } ?: 0

        hooks += HookEnv.findClass(PANEL_BLUR_VIEW).hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view == null || canvas == null) return@hookAll chain.proceed()
            // The blur is drawn only above the wipe edge: it grows down behind the divider and stays off below it.
            val wipe = Guard.run<Float?>("ShadeEdgeGlass.panelWipe", null) { panelWipeEdge(view) }
            val result = if (wipe == null) {
                chain.proceed()
            } else {
                canvas.save()
                try {
                    canvas.clipRect(0f, 0f, view.width.toFloat(), wipe)
                    chain.proceed()
                } finally {
                    canvas.restore()
                }
            }
            Guard.run("ShadeEdgeGlass.panelDim", Unit) { dimPanel(view, canvas) }
            result
        }

        return hooks
    }

    fun refresh() {
        mainHandler.post { push() }
    }

    /** Bottom of the revealed region, in the view's own pixels. The whole view when the wipe is off. */
    internal fun wipeActive(): Boolean = GlassConfig.shadeEdgeActive && expansionSeen

    internal fun wipeEdge(height: Int): Float = if (wipeActive()) progress * height else height.toFloat()

    internal fun dimColor(amount: Float): Int =
        Color.argb((OPAQUE * amount).roundToInt().coerceIn(0, OPAQUE), 0, 0, 0)

    private fun onExpansion(fraction: Float) {
        val value = fraction.coerceIn(0f, 1f)
        if (expansionSeen && value == progress) return
        progress = value
        expansionSeen = true
        if (Looper.myLooper() == Looper.getMainLooper()) push() else mainHandler.post { push() }
    }

    private fun push() {
        val moving = wipeActive() && progress < 1f
        windows.entries.toList().forEach { (window, views) ->
            views.forEach { it.invalidate() }
            ShadeContentMotion.apply(window, progress, moving)
        }
        // PanelBlurView keeps its display list while only its alpha animates, and its blur now follows the wipe edge,
        // so it is redrawn on every step.
        if (GlassConfig.shadeEdgeActive) blurViews.keys.toList().forEach { it.invalidate() }
    }

    private fun attach(window: ViewGroup) {
        if (windows.containsKey(window)) return
        val dim = ShadeEdgeView(window.context, ShadeEdgeView.Layer.DIM)
        val edge = ShadeEdgeView(window.context, ShadeEdgeView.Layer.EDGE)
        val index = dimIndex(window)
        window.addView(dim, index, matchParent())
        window.addView(edge, matchParent())
        windows[window] = listOf(dim, edge)
        noteOnce("attach", "dim layer at child $index of ${window.childCount}, divider on top (${window.javaClass.name})")
    }

    private fun matchParent() =
        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    // Directly above scrim_behind and under the panel content, so the dim never covers tiles or notifications.
    private fun dimIndex(window: ViewGroup): Int {
        val id = window.resources.getIdentifier(SCRIM_BEHIND, "id", SystemUiModule.PACKAGE)
        val scrim = if (id != 0) window.findViewById<View>(id) else null
        if (scrim == null || scrim.parent !== window) return 0
        return (window.indexOfChild(scrim) + 1).coerceAtMost(window.childCount)
    }

    // Null when the blur is not moving (fully open, not the shade panel, or the feature is off): it draws as stock.
    private fun panelWipeEdge(view: View): Float? {
        if (!wipeActive() || !shadeOpen || !isShadePanel(view)) return null
        blurViews[view] = true
        val edge = wipeEdge(view.height)
        return if (edge >= view.height) null else edge
    }

    private fun dimPanel(view: View, canvas: Canvas) {
        if (!GlassConfig.shadeDimActive || !shadeOpen || !isShadePanel(view)) return
        val amount = GlassConfig.shadeDim
        if (amount <= 0f) return
        blurViews[view] = true
        val edge = wipeEdge(view.height)
        if (edge <= 0f) return
        panelDimAt = SystemClock.uptimeMillis()
        canvas.save()
        canvas.clipRect(0f, 0f, view.width.toFloat(), edge)
        canvas.drawColor(dimColor(amount))
        canvas.restore()
    }

    // PanelBlurView is also the lockscreen and bouncer blur. Only the one inside the shade window counts, and the
    // keyguard-named ones are left alone. The resource entry name is logged once so a mismatch can be read from the log.
    private fun isShadePanel(view: View): Boolean {
        val root = view.rootView ?: return false
        if (!root.javaClass.name.endsWith(SHADE_WINDOW_SUFFIX)) return false
        val id = view.id
        if (id == View.NO_ID) return true
        return panelIds.getOrPut(id) {
            val name = try {
                view.resources.getResourceEntryName(id)
            } catch (_: Throwable) {
                ""
            }
            noteOnce("blur-$name", "PanelBlurView id '$name' in the shade window")
            !name.contains("keyguard")
        }
    }

    private fun noteOnce(key: String, message: String) {
        if (noted.add(key)) HookEnv.log("ShadeEdgeGlass: $message")
    }
}
