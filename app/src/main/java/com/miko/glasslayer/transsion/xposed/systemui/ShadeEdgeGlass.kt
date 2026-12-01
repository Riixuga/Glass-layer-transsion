package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewParent
import android.view.WindowInsets
import android.widget.FrameLayout
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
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
 *  - `android.view.View.setTranslationY` / `setAlpha`: declared on the base view, so they have to be hooked there (hooking the
 *    shade subclasses attaches nothing). Only the top-level shade containers are touched, and only while the shade is closing.
 *
 * Dim: drawn on the shade's PanelBlurView when it is the one on screen, otherwise by [ShadeEdgeView.Layer.DIM] placed above
 * `scrim_behind`. The two never stack: the overlay layer stays quiet while the blur view has drawn its dim in the last
 * [PANEL_DIM_HOLD_MS] ms.
 *
 * Divider: [ShadeEdgeView.Layer.EDGE] is the top-most child. Its lower edge follows the expansion (wipe in on open, wipe out
 * on close). The band itself is transparent; only a hairline marks where it cuts the content.
 *
 * Close: the content and the window blur keep their open state while the divider wipes them, so the close is the divider
 * alone: nothing slides or fades on its own. The values the stock asked for are restored once the shade is shut.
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
    private const val NAV_BAR_NAME = "NavigationBar"

    private const val REST_GAP_DP = 4f
    /** The shade counts as fully open from here, so a settling fraction of 0.998 never leaves the content clipped. */
    private const val OPEN_PROGRESS = 0.995f
    /** ...and as shut from here, so a settling fraction of 0.001 never leaves the content clipped either. */
    private const val CLOSED_PROGRESS = 0.002f
    private const val HIDDEN_KEY = -1L
    private const val TRACE_LIMIT = 120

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
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val backdropDst = RectF()

    /** Views whose stock translation is held at rest during a close, so they can be put back when it ends. */
    private val held = WeakHashMap<View, Boolean>()

    /** Open window blur radius, held while the divider wipes so the stock expansion fade does not dim the blur early. */
    @Volatile
    private var openBlurRadius = 0
    private val outsidePath = Path()

    /** Alpha the stock asked for while the close was flooring it, restored when the close ends. */
    private val requestedAlpha = WeakHashMap<View, Float>()

    private var traceCount = 0
    private var lastClosing = false
    private var lastHidden = -1
    private val stackSeen = HashSet<String>()

    /** Last alpha the stock asked for on each view, so a fade to 0 is only held for views that were visible. */
    private val stockAlpha = WeakHashMap<View, Float>()

    /** Blur (px) the window currently has, which the divider band takes so the two read as one blurred area. */
    @Volatile
    internal var windowBlurPx = 0f

    /** True while the shade is being swiped shut. */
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

        val viewClass = HookEnv.findClass("android.view.View")
        // Close only: the content holds its stock translation while the divider wipes it, so the close is the wipe and not
        // a slide. The stock translation is swallowed (held at rest) and put back at rest when the shade is shut again.
        hooks += viewClass.hookAll("setTranslationY") { chain ->
            val view = chain.thisObject as? View
            val value = chain.args.getOrNull(0) as? Float
            if (view == null || value == null) return@hookAll chain.proceed()
            if (closing && value != 0f && isShadeChild(view)) {
                held[view] = true
                return@hookAll chain.proceedWithArgs { args -> args[0] = 0f }
            }
            chain.proceed()
        }
        // Close only: content and blur keep their open alpha while the divider wipes them. Views the shade keeps at alpha 0
        // (the collapsed children of a notification group, the panel that is not on screen) are left at 0.
        // Alpha, close only: the stock fade of the shade's children is held at fully visible, so the divider alone removes
        // them. A view that was already hidden on purpose (the collapsed children of a notification group) stays at 0.
        // Blur views hold at 1 as before.
        // Diagnostics only: which stock properties still move a shade child during a close. Nothing is changed here.
        for (property in arrayOf("setScaleX", "setScaleY", "setTranslationX", "setRotation")) {
            hooks += viewClass.hookAll(property) { chain ->
                val view = chain.thisObject as? View
                if (view != null && closing && isShadeChild(view)) {
                    val value = chain.args.getOrNull(0)
                    noteOnce("$property-${view.javaClass.name}", "$property during close on ${view.javaClass.simpleName}: $value")
                }
                chain.proceed()
            }
        }

        // Diagnostics only: the stock call chain behind a visibility change or a fade to 0 on a shade child while closing.
        hooks += viewClass.hookAll("setVisibility") { chain ->
            val view = chain.thisObject as? View
            if (view != null && closing && isShadeChild(view)) {
                traceStack("setVisibility ${chain.args.getOrNull(0)} on ${view.javaClass.simpleName}")
            }
            chain.proceed()
        }

        hooks += viewClass.hookAll("setAlpha") { chain ->
            val view = chain.thisObject as? View
            val value = chain.args.getOrNull(0) as? Float
            if (view == null || value == null) return@hookAll chain.proceed()
            if (closing && value <= 0f && isShadeChild(view)) traceStack("setAlpha 0 on ${view.javaClass.simpleName}")
            if (!closing) {
                stockAlpha[view] = value
                return@hookAll chain.proceed()
            }
            if (view.javaClass.name.contains(BLUR_NAME, ignoreCase = true) && isShadePanel(view)) {
                if (value <= 0f || value >= 1f) return@hookAll chain.proceed()
                return@hookAll chain.proceedWithArgs { args -> args[0] = 1f }
            }
            if (!isShadeChild(view)) {
                stockAlpha[view] = value
                return@hookAll chain.proceed()
            }
            val intent = stockAlpha[view]
            if (value <= 0f) {
                if (intent == null || intent <= 0f) {
                    stockAlpha[view] = 0f
                    return@hookAll chain.proceed()
                }
                return@hookAll chain.proceedWithArgs { args -> args[0] = 1f }
            }
            stockAlpha[view] = value
            if (value >= 1f) return@hookAll chain.proceed()
            requestedAlpha[view] = value
            chain.proceedWithArgs { args -> args[0] = 1f }
        }

        return hooks
    }

    fun refresh() {
        mainHandler.post { push() }
    }

    /** True while the divider wipe runs (feature on and the expansion known). */
    internal fun wipeActive(): Boolean = GlassConfig.shadeEdgeActive && expansionSeen

    /** Bottom of the revealed region: progress times the rest position (the lowest notification row), or the full height. */
    internal fun wipeEdge(height: Int): Float {
        if (!wipeActive()) return height.toFloat()
        val full = if (rest > 0f) min(rest, height.toFloat()) else height.toFloat()
        return progress * full
    }

    /** Bottom edge of the divider band (window pixels): the wipe edge plus the band thickness, never past the window. */
    internal fun dividerBottom(height: Int, density: Float): Float {
        val top = wipeEdge(height)
        if (top <= 0f) return top
        return min(height.toFloat(), top + DIVIDER_BASE_DP * density * GlassConfig.shadeEdgeSize)
    }

    /**
     * Window blur radius for the shade while the divider runs. The stock radius follows the expansion, so the whole window
     * blur would fade out before the divider reaches it. While the wipe runs the open radius is held: the sharp backdrop
     * outside the divider does the wiping, so the blur goes with the divider on the close as it came with it on the open.
     */
    internal fun windowBlurRadius(radius: Int): Int {
        if (!wipeActive()) return radius
        if (progress >= OPEN_PROGRESS) {
            openBlurRadius = radius
            return radius
        }
        if (progress <= CLOSED_PROGRESS || openBlurRadius <= 0) return radius
        return openBlurRadius
    }

    /** Called with the radius the window blur is actually applied with (ShadeGlass). */
    internal fun recordWindowBlur(px: Int) {
        windowBlurPx = px.toFloat()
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
        syncBackdrop()
        if (Looper.myLooper() == Looper.getMainLooper()) push() else mainHandler.post { push() }
    }

    // A close starts at the first step down from (near) fully open and ends when the shade is shut again. The edge is
    // remembered there, so the containers move up by exactly the distance the divider travels.
    private fun trackClosing(previous: Float, value: Float) {
        if (value >= OPEN_PROGRESS || value <= CLOSED_PROGRESS) {
            finishClose()
            return
        }
        if (value >= previous || closing) return
        val window = windows.keys.firstOrNull { it.isAttachedToWindow } ?: return
        closing = true
        trace("close started at progress $progress")
        noteOnce("close-start", "close follows the divider from ${wipeEdge(window.height).roundToInt()} px")
    }

    private fun finishClose() {
        if (!closing) return
        closing = false
        trace("close finished: progress $progress, held ${held.size}, requested alpha ${requestedAlpha.size}")
        // The stock owns these views again: the held translation goes back to rest.
        held.keys.toList().forEach { view ->
            Guard.run("ShadeEdgeGlass.closeReset", Unit) { view.translationY = 0f }
        }
        held.clear()
        // The floored alpha is handed back to what the stock asked for, so a shade that is opened again paints its
        // notifications at the value the stock expects instead of at the last wipe step.
        requestedAlpha.entries.toList().forEach { (view, value) ->
            if (view.alpha != value) Guard.run("ShadeEdgeGlass.alphaReset", Unit) { view.alpha = value }
        }
        requestedAlpha.clear()
    }

    // The screen behind the shade is captured only while the wipe runs, so the divider can reveal a sharp background
    // below itself while the stock window blur stays on above it.
    private fun syncBackdrop() {
        val window = windows.keys.firstOrNull { it.isAttachedToWindow } ?: return
        if (wipeActive() && progress > CLOSED_PROGRESS && progress < OPEN_PROGRESS) {
            ShadeBackdrop.start(window)
        } else {
            ShadeBackdrop.stop()
        }
    }

    internal fun onBackdropFrame() {
        windows.values.toList().forEach { views -> views.forEach { it.invalidate() } }
    }

    // Paints the untouched screen capture outside the divider's shape: below its bottom edge, rounded where the divider's
    // corners are, so the sharp background has the same outline as the divider. Nothing is painted over the navigation bar.
    internal fun drawBackdropBelow(view: View, canvas: Canvas, bottom: Float): Boolean {
        if (bottom >= view.height) return false
        val frame = ShadeBackdrop.frame ?: return false
        val bitmap = frame.bitmap
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        backdropDst.set(frame.screenRect)
        backdropDst.offset(-loc[0].toFloat(), -loc[1].toFloat())
        canvas.save()
        try {
            canvas.clipPath(outsideClip(view, bottom))
            canvas.clipRect(0f, 0f, view.width.toFloat(), navTop(view))
            canvas.drawBitmap(bitmap, null, backdropDst, backdropPaint)
        } finally {
            canvas.restore()
        }
        return true
    }

    // Top of the navigation bar in the view's coordinates, so the screen capture is not painted over the bar. The bar is
    // found as a child of the shade window when it is one; otherwise its inset at the bottom of the screen is used.
    internal fun navTop(view: View): Float {
        val height = view.height.toFloat()
        val parent = view.parent as? ViewGroup
        if (parent != null) {
            val own = IntArray(2)
            val bar = IntArray(2)
            view.getLocationOnScreen(own)
            for (index in 0 until parent.childCount) {
                val child = parent.getChildAt(index)
                if (child === view || !child.isShown || !child.javaClass.name.contains(NAV_BAR_NAME)) continue
                child.getLocationOnScreen(bar)
                noteOnce("nav-${child.javaClass.name}", "navigation bar kept clear of the screen capture: ${child.javaClass.name}")
                return (bar[1] - own[1]).toFloat().coerceIn(0f, height)
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val inset = view.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
            if (inset > 0) {
                noteOnce("nav-inset", "navigation bar kept clear of the screen capture: bottom inset $inset px")
                return (height - inset).coerceIn(0f, height)
            }
        }
        return height
    }

    // Everything outside the divider's shape: the whole view minus the rounded area above its bottom edge. The rounded
    // area is subtracted by drawing it with the opposite winding.
    internal fun outsideClip(view: View, edge: Float): Path {
        val density = view.resources.displayMetrics.density
        val round = min(edge, DIVIDER_BASE_DP * density * GlassConfig.shadeEdgeSize) / 2f
        wipeRadii.fill(0f)
        for (index in 4..7) wipeRadii[index] = round
        outsidePath.reset()
        outsidePath.addRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), Path.Direction.CW)
        outsidePath.addRoundRect(RectF(0f, 0f, view.width.toFloat(), edge), wipeRadii, Path.Direction.CCW)
        return outsidePath
    }

    private fun push() {
        if (!wipeActive()) finishClose()
        val clip = wipeActive() && progress > CLOSED_PROGRESS && progress < OPEN_PROGRESS
        windows.keys.toList().forEach { window ->
            val measured = measureRest(window)
            // The rest position is only read while the shade is open. Measuring it during a close would follow the rows as
            // they disappear and make the wipe edge jump to the full height instead of retreating.
            rest = when {
                progress >= OPEN_PROGRESS -> measured
                rest > 0f -> rest
                else -> measured
            }
            val density = window.resources.displayMetrics.density
            syncContent(window, if (clip) dividerBottom(window.height, density) else Float.NaN)
        }
        val hidden = clipped.values.count { it == HIDDEN_KEY }
        if (closing != lastClosing || hidden != lastHidden) {
            trace("wipe progress $progress, rest $rest, clip $clip, hidden layers $hidden, closing $closing")
            lastClosing = closing
            lastHidden = hidden
        }
        if (clip || clipped.isNotEmpty()) {
            blurViews.keys.toList().forEach { blur ->
                val root = blur.rootView
                val edge = if (clip && root != null && root.javaClass.name.endsWith(SHADE_WINDOW_SUFFIX)) {
                    dividerBottom(root.height, root.resources.displayMetrics.density)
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
    // panels and their category labels, the scrims), so the content is cut by the same line the blur ends at and neither
    // the open nor the close can reveal an un-wiped row below it. The overlay layers draw their own shape and are skipped.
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
        val radius = min(edge, DIVIDER_BASE_DP * density * GlassConfig.shadeEdgeSize) / 2f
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

    // Anything the shade window shows (rows, tiles, the media card, the headers) except the overlays.
    private fun isShadeChild(view: View): Boolean {
        if (isContent(view.javaClass)) return true
        val root = view.rootView ?: return false
        return root.javaClass.name.endsWith(SHADE_WINDOW_SUFFIX) && !isOverlay(view)
    }

    // Status and navigation bars, the blur and our own layers: they are never held by the close.
    private fun isOverlay(view: View): Boolean {
        val name = view.javaClass.name
        return view is ShadeEdgeView || name.contains("StatusBar") || name.contains("NavigationBar") ||
            name.contains(BLUR_NAME) || name.contains("Scrim")
    }

    // True for a direct child of the shade window, i.e. a container the whole panel rides on.
    private fun isShadeRoot(view: View): Boolean {
        val parent: ViewParent? = view.parent
        return parent is ViewGroup && windows.containsKey(parent)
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
        val edge = dividerBottom(view.height, view.resources.displayMetrics.density)
        return if (edge >= view.height) null else edge
    }

    private fun dimPanel(view: View, canvas: Canvas) {
        if (!GlassConfig.shadeDimActive || !shadeOpen || !isShadePanel(view)) return
        val amount = GlassConfig.shadeDim
        if (amount <= 0f) return
        blurViews[view] = true
        val edge = dividerBottom(view.height, view.resources.displayMetrics.density)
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

    // A bounded trace: the first lines only, so the report stays readable.
    private fun trace(message: String) {
        if (traceCount >= TRACE_LIMIT) return
        traceCount++
        HookEnv.log("ShadeEdgeGlass: $message")
    }

    /** Logs which stock method led here, once per distinct caller chain. Used to find what moves the shade while it closes. */
    internal fun traceStack(label: String) {
        if (traceCount >= TRACE_LIMIT) return
        val chain = Throwable().stackTrace
            .filter { !it.className.contains("ShadeEdge") && !it.className.contains("ShadeGlass") && !it.className.contains("xposed") }
            .take(4)
            .joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName }
        if (!stackSeen.add(label + chain)) return
        trace("$label from $chain")
    }

    private fun noteOnce(key: String, message: String) {
        if (noted.add(key)) HookEnv.log("ShadeEdgeGlass: $message")
    }
}
