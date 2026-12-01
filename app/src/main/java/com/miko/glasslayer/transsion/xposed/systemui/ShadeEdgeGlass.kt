package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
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
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import java.util.WeakHashMap
import kotlin.math.abs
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
    private const val STACK_NAME = "NotificationStackScrollLayout"
    private const val PANEL_NAME = "NotificationPanelView"
    private const val TILE_NAME = "TileLayout"
    private const val QS_PANEL_NAME = "QSPanel"
    private const val QS_CONTAINER_NAME = "QSContainer"
    private const val QS_TILE_NAME = "QSTile"
    private const val BLUR_NAME = "PanelBlurView"
    private const val REST_GAP_DP = 4f
    /** A translation this close to a full view height is the stock way of parking a panel off screen; it is left alone. */
    private const val HIDE_SHARE = 0.95f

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
    private val clipped = WeakHashMap<View, Boolean>()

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

        // Stock open/close motion of the shade content is held at rest while the wipe runs, so opening and closing are the
        // wipe alone: nothing slides, fades in or pops back below the divider. The setters are declared on android.view.View
        // and inherited by the shade classes, so they have to be hooked there and filtered by class; hooking the shade
        // subclasses directly attaches nothing. A panel the stock code parks off screen keeps its alpha 0 (see below), so
        // holding the translation cannot resurrect it.
        val viewClass = HookEnv.findClass("android.view.View")
        hooks += viewClass.hookAll("setTranslationY") { chain ->
            val view = chain.thisObject as? View
            val value = chain.args.getOrNull(0) as? Float
            if (view == null || value == null || abs(value) >= view.height * HIDE_SHARE || !holdMotion(view)) {
                chain.proceed()
            } else {
                chain.proceedWithArgs { args -> args[0] = 0f }
            }
        }
        hooks += viewClass.hookAll("setAlpha") { chain ->
            val view = chain.thisObject as? View
            val value = chain.args.getOrNull(0) as? Float
            // Only a fade is held: alpha 0 is the stock way of hiding the other panel (notification centre vs control
            // centre) and must stay hidden.
            if (view == null || value == null || value <= 0f || !holdMotion(view)) chain.proceed()
            else chain.proceedWithArgs { args -> args[0] = 1f }
        }

        return hooks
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
        windows.keys.toList().forEach { window ->
            rest = measureRest(window)
            // Clipped only while the shade moves: at 0 the window hosts the keyguard, which must not be cut.
            syncContent(window, wipeActive() && progress > 0f && progress < 1f, wipeEdge(window.height))
        }
        windows.values.toList().forEach { views -> views.forEach { it.invalidate() } }
        // PanelBlurView keeps its display list while only its alpha animates, and its blur follows the wipe edge,
        // so it is redrawn on every step.
        if (GlassConfig.shadeEdgeActive) blurViews.keys.toList().forEach { it.invalidate() }
    }

    // Every layer of the shade window is clipped at the divider edge while the wipe runs (notifications, the quick tile
    // panels and their category labels, the scrims), so the content is cut by the same line the blur ends at and the close
    // cannot reveal an un-wiped row below it. The overlay layers draw their own shape and are skipped, and the blur view is
    // clipped with rounded corners in its draw hook.
    private fun syncContent(window: ViewGroup, clip: Boolean, edge: Float) {
        for (index in 0 until window.childCount) {
            val child = window.getChildAt(index)
            if (child is ShadeEdgeView) continue
            val name = child.javaClass.name
            if (name.contains(BLUR_NAME) || name.contains("StatusBar") || name.contains("NavigationBar")) continue
            if (!clip) {
                if (clipped.remove(child) != null) child.clipBounds = null
                continue
            }
            val loc = IntArray(2)
            child.getLocationInWindow(loc)
            val bottom = (edge - loc[1]).roundToInt().coerceIn(0, child.height)
            if (bottom >= child.height) {
                if (clipped.remove(child) != null) child.clipBounds = null
            } else {
                child.clipBounds = Rect(0, 0, child.width, bottom)
                clipped[child] = true
                noteOnce("clip-$name", "shade layer wiped with the divider: $name")
            }
        }
    }

    // True while the shade moves and the wipe is on, for the views whose stock motion must not play (the notification list,
    // the quick tiles, their containers, the rows inside the list and the blur view of this window).
    private fun holdMotion(view: View): Boolean {
        if (progress <= 0f || progress >= 1f || !wipeActive()) return false
        if (view.javaClass.name.contains(BLUR_NAME)) return isShadePanel(view)
        return isContent(view.javaClass)
    }

    // Matched through the superclass chain because XOS subclasses the stock classes (TrNotificationStackScrollLayout and
    // friends).
    private fun isContent(type: Class<*>): Boolean {
        var current: Class<*>? = type
        while (current != null) {
            val name = current.name
            if (name.contains(ROW_NAME) || name.contains(STACK_NAME) || name.contains(PANEL_NAME) ||
                name.contains(TILE_NAME) || name.contains(QS_PANEL_NAME) || name.contains(QS_CONTAINER_NAME) ||
                name.contains(QS_TILE_NAME)
            ) return true
            current = current.superclass
        }
        return false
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
    internal fun wipeClip(view: View, edge: Float): Path {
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
