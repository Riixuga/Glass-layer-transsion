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
import java.util.concurrent.ConcurrentHashMap

// Glass for the parts of the launcher that live outside SystemUI.
//
// Dock: TrHotseatBackgroundHelper paints the dock pill itself with two Paints (fill + border) instead
// of a background drawable, so the stock colours are cleared while the helper runs and the liquid
// glass is drawn over the same rect on the same canvas. Folder: the open folder panel is an ordinary
// view whose background is a GradientDrawable, so it goes through ViewGlassUnderlay like any card.
object LauncherGlass {

    private const val DOCK_HELPER = "com.android.launcher3.TrHotseatBackgroundHelper"
    private const val FOLDER = "com.android.launcher3.folder.Folder"
    private const val SURFACE = PrefKeys.NOTIFICATIONS

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun install(): Int = installDock() + installFolder()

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
                openEdges = false
            )
            note("folder: glass attached on ${view.javaClass.name}")
        }
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }

    private const val TAG_DOCK = "LauncherGlass.dock"
    private const val TAG_FOLDER = "LauncherGlass.folder"
}
