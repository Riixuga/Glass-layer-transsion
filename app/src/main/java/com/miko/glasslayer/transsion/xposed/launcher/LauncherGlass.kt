package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.findMethod
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import io.github.libxposed.api.XposedInterface.Chain
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// Glass for the parts of the launcher that live outside SystemUI.
//
// Dock: TrHotseat.onDraw calls TrHotseatBackgroundHelper.drawRoundRect, which paints the pill with two
// Paints (fill + border) instead of a background drawable, so the stock colours are cleared while the
// helper runs and the liquid glass is drawn over the same rect on the same canvas. Some XOS builds also
// paint the pill from a separate overlay view (mHotseatBgOverlay) that draws after onDraw, which buried
// the glass; that overlay is hooked too and, when it carries a background, it takes over the dock.
// Folder: the open folder panel is an ordinary view whose background is a GradientDrawable, so it goes
// through ViewGlassUnderlay like any card.
object LauncherGlass {

    private const val DOCK_HELPER = "com.android.launcher3.TrHotseatBackgroundHelper"
    private const val HOTSEAT = "com.android.launcher3.TrHotseat"
    private const val FOLDER = "com.android.launcher3.folder.Folder"
    private const val SURFACE = PrefKeys.NOTIFICATIONS

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val overlayOwners = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    fun install(): Int = installHotseat() + installDock() + installFolder()

    // XOS keeps the dock pill in an overlay view that is drawn after TrHotseat.onDraw, so anything the
    // helper paints on the hotseat canvas ends up underneath it. The overlay is watched on every hotseat
    // draw (it is initialised lazily) and, only when it actually owns a background, the helper path is
    // skipped for that hotseat so the pill is not drawn twice.
    private fun installHotseat(): Int {
        val hotseat = HookEnv.findClass(HOTSEAT) ?: return 0
        val draw = hotseat.findMethod("onDraw") ?: return 0
        return if (draw.intercept { chain -> hotseatDrawn(chain) } != null) 1 else 0
    }

    private fun hotseatDrawn(chain: Chain): Any? {
        val result = chain.proceed()
        val hotseat = chain.thisObject as? View ?: return result
        Guard.run(TAG_OVERLAY, Unit) {
            val overlay = hotseat.field("mHotseatBgOverlay") as? View
            val helper = hotseat.field("mHotseatBackgroundHelper")
            note(
                "dock: supports=${hotseat.field("mIsSuportBackground")} " +
                    "smoothRound=${hotseat.field("mIsSmoothRoundBGSupport")} " +
                    "helper=${helper != null} overlay=${overlay?.javaClass?.name ?: "none"}"
            )
            if (overlay == null || overlay.background == null) return@run
            overlayOwners.add(hotseat)
            if (ViewGlassUnderlay.isAttached(overlay)) return@run
            // Stock pill hidden and tinted inside the shader: the overlay draws its own art above the
            // hotseat canvas, so it has to be taken out of the frame instead of being dimmed.
            ViewGlassUnderlay.attach(
                overlay,
                SURFACE,
                { GlassConfig.glassAvailable },
                { GlassConfig.notificationTint },
                openEdges = false,
                tintInGlass = true
            )
            note("dock: glass attached on ${overlay.javaClass.name}")
        }
        return result
    }

    private fun installDock(): Int {
        val helper = HookEnv.findClass(DOCK_HELPER) ?: return 0
        val draw = helper.findMethod("drawRoundRect") ?: return 0
        return if (draw.intercept { chain -> dock(chain) } != null) 1 else 0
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
        if (hotseat in overlayOwners) return chain.proceed()
        val fillColor = fill?.color
        val borderColor = border?.color
        fill?.color = Color.TRANSPARENT
        border?.color = Color.TRANSPARENT
        try {
            val result = chain.proceed()
            drawDock(helper, hotseat, canvas, rect)
            return result
        } finally {
            if (fill != null && fillColor != null) fill.color = fillColor
            if (border != null && borderColor != null) border.color = borderColor
        }
    }

    private fun drawDock(helper: Any?, view: View, canvas: Canvas, rect: RectF) {
        Guard.run(TAG_DOCK, Unit) {
            val half = minOf(rect.width(), rect.height()) / 2f
            val radius = ((helper.call("getThirdRadius") as? Int)?.toFloat() ?: half)
                .takeIf { it > 0f }
                ?.coerceAtMost(half)
                ?: half
            val surface = GlassConfig.surface(SURFACE)
            val drawn = ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(4) { radius },
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style
            )
            note(if (drawn) "dock: glass drawn" else "dock: waiting for the backdrop")
        }
    }

    private fun installFolder(): Int {
        val attached = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (attached.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && view.javaClass.name == FOLDER) attachFolder(view)
                chain.proceed()
            } != null
        ) 1 else 0
    }

    private fun attachFolder(view: View) {
        Guard.run(TAG_FOLDER, Unit) {
            if (ViewGlassUnderlay.isAttached(view)) return@run
            ViewGlassUnderlay.attach(
                view,
                SURFACE,
                { GlassConfig.glassAvailable },
                { GlassConfig.notificationTint },
                openEdges = false,
                tintInGlass = true
            )
            note("folder: glass attached on ${view.javaClass.name}")
        }
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }

    private const val TAG_DOCK = "LauncherGlass.dock"
    private const val TAG_FOLDER = "LauncherGlass.folder"
    private const val TAG_OVERLAY = "LauncherGlass.hotseat"
}
