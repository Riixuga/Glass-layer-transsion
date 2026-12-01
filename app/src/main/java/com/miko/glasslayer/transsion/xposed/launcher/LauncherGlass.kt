package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.BackdropCapture
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.findMethod
import com.miko.glasslayer.transsion.xposed.hook.hookAllBefore
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import io.github.libxposed.api.XposedInterface.Chain
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

// Glass for the parts of the launcher that live outside SystemUI.
object LauncherGlass {

    private const val DOCK_HELPER = "com.android.launcher3.TrHotseatBackgroundHelper"
    private const val DOCK_HELPER_ALT = "com.transsion.launcher3.TrHotseatBackgroundHelper"
    private const val HOTSEAT = "com.android.launcher3.TrHotseat"
    private const val HOTSEAT_ALT = "com.transsion.launcher3.TrHotseat"
    private const val FOLDER = "com.android.launcher3.folder.Folder"
    private const val FOLDER_ICON = "com.android.launcher3.folder.FolderIcon"
    private const val FOLDER_ICON_XOS = "com.android.launcher3.folder.TrFolderIcon"
    private const val FOLDER_ICON_XOS_ALT = "com.transsion.launcher3.folder.TrFolderIcon"
    private const val OVERLAY_LAYOUT = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val OVERLAY_LAYOUT_ALT = "com.android.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val PREVIEW_BG = "com.android.launcher3.folder.PreviewBackground"
    private const val PREVIEW_BG_ALT = "com.transsion.launcher3.folder.PreviewBackground"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val BLUR_HELPER_ALT = "com.android.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val SURFACE = PrefKeys.NOTIFICATIONS
    private const val CORNER_DP = 26f

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val overlayOwners = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val overlayViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val stockBlurOff = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val cornerCache = WeakHashMap<View, Float>()
    private val tileRect = Rect()
    private val glassDrawn = WeakHashMap<View, Long>()
    private val fallbackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fallbackRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fallbackRect = RectF()

    // Recorded dock geometry for the edge pass (dispatchDraw).
    private val dockRect = WeakHashMap<View, RectF>()
    private val dockRadius = WeakHashMap<View, Float>()

    fun install(): Int = installOverlay() + installHotseat() + installDock() + installFolderIcon() +
        installUnionBlur() + installFolder() + installDispatchDrawDock() + installDispatchDrawFolder()

    // --- overlay (SmoothRoundWidgetLayout.draw) ---
    private fun installOverlay(): Int {
        val type = HookEnv.findClass(OVERLAY_LAYOUT, OVERLAY_LAYOUT_ALT) ?: return 0
        val draw = type.findMethod("draw") { it.parameterTypes.size == 1 } ?: return 0
        return if (draw.intercept { overlayDraw(it) } != null) 1 else 0
    }

    private fun overlayDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        if (!view.javaClass.name.contains("SmoothRoundWidgetLayout")) return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!GlassConfig.glassAvailable) return chain.proceed()
        if (!(view in overlayViews || underHotseat(view))) return chain.proceed()
        val width = view.width
        val height = view.height
        if (width < 8 || height < 8) return chain.proceed()
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val radius = cornerRadius(view, rect)
        val drawn = drawGlass(view, canvas, rect, radius, TAG_DOCK)
        if (!drawn) {
            drawFallback(view, canvas, rect, radius)
            note("dock: live backdrop unavailable, dark fallback drawn")
        } else {
            disableStockBlur(view)
            glassDrawn[view] = SystemClock.uptimeMillis()
            note("dock: glass drawn on the hotseat overlay")
        }
        // stock fill skipped
        return null
    }

    private fun underHotseat(view: View): Boolean {
        // direct parent: walk its superclass chain for Hotseat (ROM's own check)
        val parent = view.parent
        if (parent is View) {
            var clazz: Class<*>? = parent.javaClass
            while (clazz != null) {
                if (clazz.name.contains("Hotseat")) return true
                clazz = clazz.superclass
            }
        }
        // fallback: walk parent chain
        var p: Any? = view.parent
        var depth = 0
        while (p is View && depth < 6) {
            val name = p.javaClass.name
            if (name.contains("Hotseat")) return true
            p = p.parent
            depth++
        }
        return false
    }

    // --- hotseat onDraw (records overlay) ---
    private fun installHotseat(): Int {
        val hotseat = HookEnv.findClass(HOTSEAT, HOTSEAT_ALT) ?: return 0
        val draw = hotseat.findMethod("onDraw") ?: return 0
        return if (draw.intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null && view.javaClass.name.contains("Hotseat")) Guard.run(TAG_OVERLAY, Unit) {
                    val overlay = view.field("mHotseatBgOverlay") as? View
                    if (overlay != null) {
                        overlayOwners.add(view)
                        overlayViews.add(overlay)
                    }
                    note(
                        "dock: supports=${view.field("mIsSuportBackground")} " +
                            "smoothRound=${view.field("mIsSmoothRoundBGSupport")} " +
                            "overlay=${overlay?.javaClass?.name ?: "none"}"
                    )
                }
                result
            } != null) 1 else 0
    }

    // --- dock helper (TrHotseatBackgroundHelper.drawRoundRect) ---
    private fun installDock(): Int {
        val helper = HookEnv.findClass(DOCK_HELPER, DOCK_HELPER_ALT) ?: return 0
        val draw = helper.findMethod("drawRoundRect") { it.parameterTypes.size >= 3 } ?: return 0
        return if (draw.intercept { dock(it) } != null) 1 else 0
    }

    private fun dock(chain: Chain): Any? {
        val helper = chain.thisObject
        val canvas = chain.args.getOrNull(0) as? Canvas
        val hotseat = helper.field("hotSeat") as? View
        val rect = helper.field("rectF") as? RectF
        val fill = helper.field("fillPaint") as? Paint
        val border = helper.field("borderPaint") as? Paint
        if (canvas == null || hotseat == null || rect == null || rect.isEmpty || !GlassConfig.glassAvailable) {
            return chain.proceed()
        }
        // record geometry
        dockRect[hotseat] = RectF(rect)
        val half = min(rect.width(), rect.height()) / 2f
        val radius = ((helper.call("getThirdRadius") as? Int)?.toFloat() ?: (helper.field("cornerDp") as? Number)?.toFloat() ?: half)
            .takeIf { it > 0f }?.coerceAtMost(half) ?: half
        dockRadius[hotseat] = radius

        if (hotseat in overlayOwners) {
            // overlay draws the pill; skip stock here
            fill?.color = Color.TRANSPARENT
            border?.color = Color.TRANSPARENT
            return null
        }
        val fillColor = fill?.color
        val borderColor = border?.color
        fill?.color = Color.TRANSPARENT
        border?.color = Color.TRANSPARENT
        try {
            val drawn = drawGlass(hotseat, canvas, RectF(rect), radius, TAG_DOCK)
            if (!drawn) {
                drawFallback(hotseat, canvas, RectF(rect), radius)
                note("dock: live backdrop unavailable, dark fallback drawn")
            } else {
                disableStockBlur(hotseat)
                glassDrawn[hotseat] = SystemClock.uptimeMillis()
                note("dock: glass drawn")
            }
            return null
        } finally {
            if (fill != null && fillColor != null) fill.color = fillColor
            if (border != null && borderColor != null) border.color = borderColor
        }
    }

    // --- folder icon drawBackground (both base and XOS) ---
    private fun installFolderIcon(): Int {
        var hooks = 0
        listOf(FOLDER_ICON, FOLDER_ICON_XOS, FOLDER_ICON_XOS_ALT).forEach { name ->
            val type = HookEnv.findClass(name) ?: return@forEach
            val draw = type.findMethod("drawBackground") { it.parameterTypes.size == 1 } ?: return@forEach
            if (draw.intercept { folderIconDraw(it) } != null) hooks++
        }
        return hooks
    }

    private fun folderIconDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!GlassConfig.glassAvailable) return chain.proceed()
        val rect = tileBounds(view) ?: return chain.proceed()
        val radius = folderRadius(view, rect)
        val clip = folderClipPath(view)
        val saved = if (clip != null) canvas.save() else 0
        if (clip != null) canvas.clipPath(clip)
        val drawn = drawGlass(view, canvas, rect, radius, TAG_FOLDER)
        if (clip != null) canvas.restoreToCount(saved)
        if (!drawn) {
            // fallback
            val s2 = if (clip != null) canvas.save() else 0
            if (clip != null) canvas.clipPath(clip)
            drawFallback(view, canvas, rect, radius)
            if (clip != null) canvas.restoreToCount(s2)
            note("folder: live backdrop unavailable, dark fallback drawn")
        } else {
            disableStockBlur(view)
            glassDrawn[view] = SystemClock.uptimeMillis()
            note("folder: glass drawn on the folder tile")
        }
        // stock shape skipped
        return null
    }

    // --- union blur disable ---
    private fun installUnionBlur(): Int {
        val type = HookEnv.findClass(FOLDER_ICON_XOS, FOLDER_ICON_XOS_ALT) ?: return 0
        val union = type.findMethod("isUnionEnable") ?: return 0
        return if (union.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && view in stockBlurOff) {
                    note("folder: stock union effect disabled")
                    false
                } else {
                    chain.proceed()
                }
            } != null
        ) 1 else 0
    }

    // --- folder attach underlay ---
    private fun installFolder(): Int {
        val attached = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (attached.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && view.javaClass.simpleName == "Folder") attachFolder(view)
                chain.proceed()
            } != null
        ) 1 else 0
    }

    // --- dispatchDraw edge pass: dock ---
    private fun installDispatchDrawDock(): Int {
        var hooks = 0
        listOf(OVERLAY_LAYOUT, OVERLAY_LAYOUT_ALT).forEach { name ->
            val type = HookEnv.findClass(name) ?: return@forEach
            hooks += type.hookAllBefore("dispatchDraw") { chain ->
                val view = chain.thisObject as? View ?: return@hookAllBefore
                val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllBefore
                if (!GlassConfig.glassAvailable) return@hookAllBefore
                if (!(view in overlayViews || underHotseat(view))) return@hookAllBefore
                if (SystemClock.uptimeMillis() - (glassDrawn[view] ?: 0L) < 50L) return@hookAllBefore
                val rect = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
                if (rect.width() < 8f || rect.height() < 8f) return@hookAllBefore
                val radius = cornerRadius(view, rect)
                val drawn = drawGlass(view, canvas, rect, radius, TAG_DOCK)
                if (drawn) glassDrawn[view] = SystemClock.uptimeMillis()
            }
        }
        return hooks
    }

    // --- dispatchDraw edge pass: folder ---
    private fun installDispatchDrawFolder(): Int {
        var hooks = 0
        listOf(FOLDER_ICON, FOLDER_ICON_XOS, FOLDER_ICON_XOS_ALT).forEach { name ->
            val type = HookEnv.findClass(name) ?: return@forEach
            hooks += type.hookAllBefore("dispatchDraw") { chain ->
                val view = chain.thisObject as? View ?: return@hookAllBefore
                val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllBefore
                if (!GlassConfig.glassAvailable) return@hookAllBefore
                if (SystemClock.uptimeMillis() - (glassDrawn[view] ?: 0L) < 50L) return@hookAllBefore
                val rect = tileBounds(view) ?: return@hookAllBefore
                val radius = folderRadius(view, rect)
                val clip = folderClipPath(view)
                val saved = if (clip != null) canvas.save() else 0
                if (clip != null) canvas.clipPath(clip)
                val drawn = drawGlass(view, canvas, rect, radius, TAG_FOLDER)
                if (clip != null) canvas.restoreToCount(saved)
                if (drawn) glassDrawn[view] = SystemClock.uptimeMillis()
            }
        }
        return hooks
    }

    private fun attachFolder(view: View) {
        Guard.run(TAG_FOLDER, Unit) {
            val panel = view.field("mBackground") as? View
            listOfNotNull(view, panel).forEach { target ->
                if (ViewGlassUnderlay.isAttached(target)) return@forEach
                ViewGlassUnderlay.attach(
                    target,
                    SURFACE,
                    { GlassConfig.glassAvailable },
                    { GlassConfig.notificationTint },
                    openEdges = false,
                    tintInGlass = true
                )
                note("folder: glass attached on ${target.javaClass.name}")
            }
        }
    }

    // --- helpers ---
    private fun tileBounds(view: View): RectF? {
        val width = view.width
        val height = view.height
        if (width < 4 || height < 4) return null
        tileRect.set(0, 0, width, height)
        val background = view.field("mBackground")
        if (background != null) {
            // try PreviewBackground fields
            try {
                val offX = (background.field("mPreviewOffsetX") as? Number)?.toFloat()
                val offY = (background.field("mPreviewOffsetY") as? Number)?.toFloat()
                val w = (background.field("mPreviewWidth") as? Number)?.toFloat()
                val h = (background.field("mPreviewHeight") as? Number)?.toFloat()
                if (offX != null && offY != null && w != null && h != null && w >= 4f && h >= 4f) {
                    tileRect.set(offX.toInt(), offY.toInt(), (offX + w).toInt(), (offY + h).toInt())
                    return RectF(tileRect)
                }
            } catch (_: Throwable) {}
            // fallback getBounds
            try {
                tileRect.setEmpty()
                background.javaClass.findMethod("getBounds")?.invoke(background, tileRect)
            } catch (_: Throwable) {
                tileRect.setEmpty()
            }
            if (tileRect.width() < 4 || tileRect.height() < 4) tileRect.set(0, 0, width, height)
        }
        return RectF(tileRect)
    }

    private fun folderRadius(view: View, rect: RectF): Float {
        val half = min(rect.width(), rect.height()) * 0.5f
        cornerCache[view]?.let { if (it in 0f..half) return it }
        // try IconShape corner radius field 'i' on background.getBackground()
        var stock = 0f
        val bg = view.field("mBackground")
        val candidates = listOfNotNull(bg, bg?.call("getBackground"))
        for (c in candidates) {
            try {
                val v = c.field("i")
                if (v is Number) {
                    val r = v.toFloat()
                    if (r > 0f && r <= min(rect.width(), rect.height()) * 0.5f) { stock = r; break }
                }
            } catch (_: Throwable) {}
        }
        if (stock <= 0f) stock = (view.field("mCornerRadius") as? Number)?.toFloat() ?: 0f
        val radius = if (stock > 0f) min(stock, half) else min(CORNER_DP * view.resources.displayMetrics.density, half)
        if (radius > 0f) cornerCache[view] = radius
        return radius
    }

    private fun cornerRadius(view: View, rect: RectF): Float {
        val half = min(rect.width(), rect.height()) * 0.5f
        cornerCache[view]?.let { if (it in 0f..half) return it }
        val stock = (view.field("mCornerRadius") as? Number)?.toFloat() ?: 0f
        val radius = if (stock > 0f) min(stock, half) else min(CORNER_DP * view.resources.displayMetrics.density, half)
        if (radius > 0f) cornerCache[view] = radius
        return radius
    }

    private fun folderClipPath(view: View): android.graphics.Path? {
        val candidates = ArrayList<Any?>()
        try { candidates.add(view.field("mBackground")) } catch (_: Throwable) {}
        candidates.add(view)
        for (target in candidates) {
            if (target == null) continue
            var clazz: Class<*>? = target.javaClass
            while (clazz != null) {
                if (clazz.name.contains("PreviewBackground")) {
                    val method = clazz.findMethod("getClipPath")
                    if (method != null) {
                        try {
                            val result = method.invoke(target)
                            if (result is android.graphics.Path) return result
                        } catch (_: Throwable) {}
                    }
                }
                clazz = clazz.superclass
            }
        }
        val known = HookEnv.findClass(PREVIEW_BG, PREVIEW_BG_ALT, "com.transsion.launcher3.folder.PreviewBackground")
        if (known != null) {
            candidates.forEach { target ->
                if (target == null || !known.isInstance(target)) return@forEach
                val method = known.findMethod("getClipPath")
                if (method != null) {
                    try {
                        val result = method.invoke(target)
                        if (result is android.graphics.Path) return result
                    } catch (_: Throwable) {}
                }
            }
        }
        return null
    }

    private fun disableStockBlur(view: View) {
        if (!stockBlurOff.add(view)) return
        Guard.run(TAG_BLUR, Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER, BLUR_HELPER_ALT) ?: return@run
            try { helper.callStatic("disableCrossWindowBlur", view) } catch (_: Throwable) {}
            try { helper.callStatic("disableUnionBlur", view) } catch (_: Throwable) {}
            try { helper.callStatic("clearUnionRenderEffect", view) } catch (_: Throwable) {}
            note("dock: stock blur switched off")
        }
    }

    private fun drawFallback(view: View, canvas: Canvas, rect: RectF, radius: Float) {
        val density = view.resources.displayMetrics.density
        fallbackFill.color = Color.argb(FALLBACK_FILL_ALPHA, 0, 0, 0)
        canvas.drawRoundRect(rect, radius, radius, fallbackFill)
        fallbackRim.color = Color.argb(FALLBACK_RIM_ALPHA, 255, 255, 255)
        fallbackRim.strokeWidth = density
        val inset = density / 2f
        fallbackRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
        val rimRadius = (radius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(fallbackRect, rimRadius, rimRadius, fallbackRim)
    }

    private fun drawGlass(view: View, canvas: Canvas, rect: RectF, radius: Float, key: String): Boolean {
        val drawn = Guard.run("$key.draw", false) {
            val surface = GlassConfig.surface(SURFACE)
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(4) { radius },
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style,
                key = key.hashCode()
            )
        }
        if (!drawn) {
            note(
                "$key: no glass yet (capture available=${BackdropCapture.isAvailable}, " +
                    "attached=${view.isAttachedToWindow}, glassAvailable=${GlassConfig.glassAvailable})"
            )
        }
        return drawn
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }

    private const val TAG_DOCK = "LauncherGlass.dock"
    private const val TAG_FOLDER = "LauncherGlass.folder"
    private const val TAG_OVERLAY = "LauncherGlass.hotseat"
    private const val TAG_BLUR = "LauncherGlass.blur"
    private const val FALLBACK_FILL_ALPHA = 120
    private const val FALLBACK_RIM_ALPHA = 50
}