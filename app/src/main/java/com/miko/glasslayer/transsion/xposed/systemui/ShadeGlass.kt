package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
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
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import com.miko.glasslayer.transsion.xposed.hook.intercept
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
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
    private const val ROW_NAME = "ExpandableNotificationRow"
    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
    private const val TILE_LAYOUT = "com.android.systemui.qs.TileLayout"
    private const val REST_GAP_DP = 4f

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
    private val wipePath = Path()
    private val wipeRadii = FloatArray(8)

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

    /** Bottom of the lowest notification row in window pixels (plus a gap); 0 when no row is on screen. */
    @Volatile
    internal var rest = 0f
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
                    canvas.clipPath(wipeClip(view, wipe))
                    chain.proceed()
                } finally {
                    canvas.restore()
                }
            }
            Guard.run("ShadeEdgeGlass.panelDim", Unit) { dimPanel(view, canvas) }
            result
        }

        // Stock open/close motion: while the wipe runs, the stock translation and alpha of the notification stack and
        // the tile grid are held at rest, so only the divider wipe moves the content. The blur alpha is held at 1 so the
        // blur grows with the wipe edge instead of fading in as a whole.
        for (target in arrayOf(STACK, TILE_LAYOUT)) {
            hooks += HookEnv.findClass(target).hookAll("setTranslationY") { chain ->
                val view = chain.thisObject as? View
                if (view == null || !wipeMotion(view)) chain.proceed() else chain.proceedWithArgs { it[0] = 0f }
            }
            hooks += HookEnv.findClass(target).hookAll("setAlpha") { chain ->
                val view = chain.thisObject as? View
                if (view == null || !wipeMotion(view)) chain.proceed() else chain.proceedWithArgs { it[0] = 1f }
            }
        }
        hooks += HookEnv.findClass(PANEL_BLUR_VIEW).hookAll("setAlpha") { chain ->
            val view = chain.thisObject as? View
            if (view == null || !wipeActive() || !isShadePanel(view)) chain.proceed()
            else chain.proceedWithArgs { it[0] = 1f }
        }

        return hooks
    }

    private fun wipeMotion(view: View): Boolean {
        if (!wipeActive() || progress >= 1f) return false
        return view.rootView?.javaClass?.name?.endsWith(SHADE_WINDOW_SUFFIX) == true
    }

    fun refresh() {
        mainHandler.post { push() }
    }

    /** Bottom of the revealed region, in the view's own pixels. The whole view when the wipe is off. */
    internal fun wipeActive(): Boolean = GlassConfig.shadeEdgeActive && expansionSeen

    /** Bottom of the revealed region: progress times the rest position (the lowest notification row), or the full height. */
    internal fun wipeEdge(height: Int): Float {
        if (!wipeActive()) return height.toFloat()
        val full = if (rest > 0f) min(rest, height.toFloat()) else height.toFloat()
        return progress * full
    }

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
        windows.keys.toList().forEach { rest = measureRest(it) }
        windows.values.toList().forEach { views -> views.forEach { it.invalidate() } }
        // PanelBlurView keeps its display list while only its alpha animates, and its blur follows the wipe edge,
        // so it is redrawn on every step.
        if (GlassConfig.shadeEdgeActive) blurViews.keys.toList().forEach { it.invalidate() }
    }

    private fun measureRest(window: ViewGroup): Float {
        val density = window.resources.displayMetrics.density
        val loc = IntArray(2)
        var bottom = 0f
        fun visit(view: View) {
            if (view.isShown && view.height > 0 && view.javaClass.name.contains(ROW_NAME)) {
                view.getLocationInWindow(loc)
                bottom = max(bottom, (loc[1] + view.height).toFloat())
                return
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(window)
        return if (bottom <= 0f) 0f else bottom + REST_GAP_DP * density
    }

    // The blur and the dim are clipped to a shape that follows the divider: square at the top, bottom corners rounded with
    // the divider band's own radius, so the edge of the blur curves where the divider does.
    private fun wipeClip(view: View, edge: Float): Path {
        val density = view.resources.displayMetrics.density
        val round = min(edge, DIVIDER_BASE_DP * density * GlassConfig.shadeEdgeSize) / 2f
        wipeRadii.fill(0f)
        for (index in 4..7) wipeRadii[index] = round
        wipePath.reset()
        wipePath.addRoundRect(RectF(0f, 0f, view.width.toFloat(), edge), wipeRadii, Path.Direction.CW)
        return wipePath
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
        canvas.clipPath(wipeClip(view, edge))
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
