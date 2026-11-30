package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import java.util.Collections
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
    /** Progress at which the shade counts as fully open: the rest position is measured only there. */
    private const val OPEN_PROGRESS = 0.999f
    private const val HIDDEN_KEY = -1L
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
    private val clipped = WeakHashMap<View, Long>()
    private val outlineBackups = WeakHashMap<View, OutlineBackup>()

    /** Roots (direct children of the shade window) that held content when the current close started. */
    private val closingRoots = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** True while the shade is being swiped shut, so the stock collapse cannot hide the content before the wipe. */
    @Volatile
    private var closing = false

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
            val held = view != null && value != null &&
                (closingContent(view) && view.alpha > 0f ||
                    abs(value) < view.height * HIDE_SHARE && holdMotion(view))
            if (held) chain.proceedWithArgs { args -> args[0] = 0f } else chain.proceed()
        }
        hooks += viewClass.hookAll("setAlpha") { chain ->
            val view = chain.thisObject as? View
            val value = chain.args.getOrNull(0) as? Float
            if (view == null || value == null) return@hookAll chain.proceed()
            // Alpha 0 is also the stock way of hiding the other panel (notification centre vs control centre), so it is
            // kept as it comes. The one exception is the panel that was on screen when the close began: the stock collapse
            // drops its alpha to 0 at once, which used to make the content vanish instead of being wiped by the divider.
            // Forced only while the view is still visible: a panel that was already parked at alpha 0 stays hidden, so the
            // notification centre and the control centre cannot both come back during a close.
            if (closingContent(view) && view.alpha > 0f) return@hookAll chain.proceedWithArgs { args -> args[0] = 1f }
            if (value <= 0f || !holdMotion(view)) chain.proceed()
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
        val previous = progress
        progress = value
        expansionSeen = true
        trackClosing(previous, value)
        if (Looper.myLooper() == Looper.getMainLooper()) push() else mainHandler.post { push() }
    }

    // A close starts at the first step down from fully open, and ends when the shade is shut again. The content roots that
    // were on screen at that moment are the ones the wipe has to keep visible until the divider has eaten them.
    private fun trackClosing(previous: Float, value: Float) {
        if (value >= OPEN_PROGRESS || value <= 0f) {
            closing = false
            closingRoots.clear()
            return
        }
        if (value >= previous || closing) return
        closing = true
        snapshotRoots()
    }

    private fun snapshotRoots() {
        closingRoots.clear()
        windows.keys.toList().forEach { window ->
            for (index in 0 until window.childCount) {
                val child = window.getChildAt(index)
                if (child is ShadeEdgeView || !child.isShown || child.alpha < 0.5f) continue
                closingRoots.add(child)
            }
        }
        noteOnce("closing", "close wipe holds ${closingRoots.size} shade layer(s)")
    }

    private fun push() {
        val clip = wipeActive() && progress > 0f && progress < 1f
        windows.keys.toList().forEach { window ->
            val measured = measureRest(window)
            // The rest position is only read while the shade is open. Measuring it during a close would follow the rows as
            // they disappear and make the wipe edge jump to the full height instead of retreating.
            rest = when {
                progress >= OPEN_PROGRESS -> measured
                rest > 0f -> rest
                else -> measured
            }
            syncContent(window, if (clip) wipeEdge(window.height) else Float.NaN)
        }
        if (clip || clipped.isNotEmpty()) {
            blurViews.keys.toList().forEach { blur ->
                val root = blur.rootView
                val edge = if (clip && root != null && root.javaClass.name.endsWith(SHADE_WINDOW_SUFFIX)) {
                    wipeEdge(root.height)
                } else {
                    Float.NaN
                }
                clipLayer(blur, edge)
            }
        }
        windows.values.toList().forEach { views -> views.forEach { it.invalidate() } }
        // PanelBlurView keeps its display list while only its alpha animates, and its blur follows the wipe edge,
        // so it is redrawn on every step.
        if (GlassConfig.shadeEdgeActive) blurViews.keys.toList().forEach { it.invalidate() }
    }

    // Every layer of the shade window is clipped at the divider edge while the wipe runs (notifications, the quick tile
    // panels and their category labels, the scrims), so the content is cut by the same line the blur ends at and the close
    // cannot reveal an un-wiped row below it. The overlay layers draw their own shape and are skipped.
    private fun syncContent(window: ViewGroup, edge: Float) {
        for (index in 0 until window.childCount) {
            val child = window.getChildAt(index)
            if (child is ShadeEdgeView) continue
            val name = child.javaClass.name
            if (name.contains(BLUR_NAME) || name.contains("StatusBar") || name.contains("NavigationBar")) continue
            clipLayer(child, edge)
        }
    }

    // The cut is a rounded rectangle that follows the divider's own corners: the plain clipBounds below it guarantees the
    // layer never shows past the edge, and the outline gives the corners the divider's radius (straight when the platform
    // will not clip to a path).
    private fun clipLayer(view: View, edge: Float) {
        if (edge.isNaN()) {
            releaseLayer(view)
            return
        }
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val bottom = (edge - loc[1]).roundToInt()
        if (bottom <= 0) {
            hideLayer(view)
            return
        }
        if (bottom >= view.height) {
            releaseLayer(view)
            return
        }
        val density = view.resources.displayMetrics.density
        val radius = min(bottom.toFloat(), DIVIDER_BASE_DP * density * GlassConfig.shadeEdgeSize) / 2f
        val key = (bottom.toLong() shl 32) or radius.toLong()
        if (clipped[view] == key) return
        outlineBackups.getOrPut(view) { OutlineBackup(view.outlineProvider, view.clipToOutline) }
        clipped[view] = key
        view.clipBounds = Rect(0, 0, view.width, bottom)
        view.outlineProvider = WipeOutline(view.width, bottom, radius)
        view.clipToOutline = true
        noteOnce("clip-${view.javaClass.name}", "shade layer wiped with the divider: ${view.javaClass.name}")
    }

    // A layer the divider has already passed is cut away completely (it sits below the wipe edge).
    private fun hideLayer(view: View) {
        if (clipped[view] == HIDDEN_KEY) return
        outlineBackups.getOrPut(view) { OutlineBackup(view.outlineProvider, view.clipToOutline) }
        clipped[view] = HIDDEN_KEY
        view.clipBounds = Rect(0, 0, view.width, 0)
    }

    private fun releaseLayer(view: View) {
        if (clipped.remove(view) == null) return
        val backup = outlineBackups.remove(view)
        view.clipToOutline = backup?.clipToOutline ?: false
        view.outlineProvider = backup?.provider
        view.clipBounds = null
    }

    // The blur view of the shade is found by class name down the window tree, so it is wiped even when the stock class the
    // draw hook names does not exist on this build.
    private fun collectBlur(view: View) {
        if (view.javaClass.name.contains(BLUR_NAME, ignoreCase = true)) {
            blurViews[view] = true
            noteOnce("blur-${view.javaClass.name}", "blur layer wiped with the divider: ${view.javaClass.name}")
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) collectBlur(view.getChildAt(index))
    }

    private class OutlineBackup(val provider: ViewOutlineProvider?, val clipToOutline: Boolean)

    private class WipeOutline(
        private val width: Int,
        private val bottom: Int,
        private val radius: Float
    ) : ViewOutlineProvider() {

        private val path = Path()
        private val radii = FloatArray(8)

        override fun getOutline(view: View, outline: Outline) {
            radii.fill(0f)
            for (index in 4..7) radii[index] = radius
            path.reset()
            path.addRoundRect(RectF(0f, 0f, width.toFloat(), bottom.toFloat()), radii, Path.Direction.CW)
            outline.setPath(path)
        }
    }

    // True for the content of the panel that was on screen when the close started, so its alpha and translation stay where
    // the wipe can reveal it.
    private fun closingContent(view: View): Boolean {
        if (!closing || closingRoots.isEmpty() || progress <= 0f) return false
        if (!isContent(view.javaClass) && !view.javaClass.name.contains(BLUR_NAME)) return false
        var current: View? = view
        while (current != null) {
            if (closingRoots.contains(current)) return true
            current = current.parent as? View
        }
        return false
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
        collectBlur(window)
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
