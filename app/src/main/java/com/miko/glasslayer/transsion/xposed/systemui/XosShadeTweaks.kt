package com.miko.glasslayer.transsion.xposed.systemui

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.extra
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import com.miko.glasslayer.transsion.xposed.hook.setExtra
import io.github.libxposed.api.XposedInterface.Chain
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * XOS (Transsion) shade tweaks: less blur behind the notification center / quick settings, and a plain black dim
 * instead of the grey tint XOS puts over the blurred background.
 *
 * What XOS does (from TranSystemUI.apk):
 *  - Static blur: TsImageBlurrer.blurBitmap blurs a screenshot with RenderScript ScriptIntrinsicBlur at radius 25,
 *    shown in a PanelBlurView.
 *  - Tint: StaticBlurController.updateBlurBgView computes a grey ARGB and calls PanelBlurView.setBlurColor; the view
 *    paints it over the blurred bitmap in draw().
 *  - Window blur: TranDepthController.updateBlurRadius / enableEffectBlur / updateEffectBlurRadius and
 *    BlurUtils.applyBlur.
 */
object XosShadeTweaks {

    // Fraction of the stock blur radius that is kept (1.0 = stock, lower = less blur).
    private const val BLUR_SCALE = 0.45f

    // Black dim: stock tint alpha * DIM_SCALE, never above DIM_CAP (0..255). Only used in dark theme.
    private const val DIM_SCALE = 0.6f
    private const val DIM_CAP = 90

    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val BLUR_UTILS = "${SystemUiModule.PACKAGE}.statusbar.BlurUtils"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"
    private const val DIM_FIELD = "glassShadeDim"
    private const val MAX_RENDERSCRIPT_RADIUS = 25f

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    fun install(): Int {
        var hooks = 0

        // 1. RenderScript blur used for the static panel background (radius 25 in XOS).
        hooks += HookEnv.findClass(RENDERSCRIPT_BLUR).hookAll("setRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(0) as? Float ?: return@proceedWithArgs
                if (radius <= 0f) return@proceedWithArgs
                val scaled = (radius * BLUR_SCALE).coerceIn(1f, MAX_RENDERSCRIPT_RADIUS)
                args[0] = scaled
                noteOnce("renderscript", "static blur radius $radius -> $scaled")
            }
        }

        // 2. XOS depth controller (window / effect blur while the panel opens).
        val depth = HookEnv.findClass(DEPTH_CONTROLLER)
        hooks += depth.hookAll("updateBlurRadius") { chain -> chain.scaleRadius("updateBlurRadius") }
        hooks += depth.hookAll("enableEffectBlur") { chain -> chain.scaleRadius("enableEffectBlur") }
        hooks += depth.hookAll("updateEffectBlurRadius") { chain -> chain.scaleRadius("updateEffectBlurRadius") }

        // 3. Stock window blur of the shade. ShadeGlass already scales it when its shade background is active.
        hooks += HookEnv.findClass(BLUR_UTILS).hookAll("applyBlur") { chain ->
            if (!GlassConfig.isActive || GlassConfig.shadeBackgroundActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val title = (args.getOrNull(0).field("mWindowAttributes") as? WindowManager.LayoutParams)
                    ?.title?.toString()
                if (title != SHADE_WINDOW_TITLE) return@proceedWithArgs
                val radius = args.getOrNull(1) as? Int ?: return@proceedWithArgs
                if (radius <= 0) return@proceedWithArgs
                args[1] = (radius * BLUR_SCALE).roundToInt()
                noteOnce("applyBlur", "window blur radius $radius -> ${args[1]}")
            }
        }

        // 4. Replace the grey XOS tint with a black dim that keeps the wallpaper colours.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            val color = chain.args.getOrNull(0) as? Int
            if (!GlassConfig.isActive || view == null || color == null || !isDark(view)) {
                view.setExtra(DIM_FIELD, null)
                return@hookAll chain.proceed()
            }
            val dim = (Color.alpha(color) * DIM_SCALE).roundToInt().coerceIn(0, DIM_CAP)
            view.setExtra(DIM_FIELD, dim)
            noteOnce("tint", "PanelBlurView tint #${Integer.toHexString(color)} -> black dim alpha $dim")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.getOrNull(0) as? Canvas
            val result = chain.proceed()
            val dim = (view.extra(DIM_FIELD) as? Int) ?: 0
            if (GlassConfig.isActive && canvas != null && dim > 0) canvas.drawColor(Color.argb(dim, 0, 0, 0))
            result
        }
        return hooks
    }

    private fun Chain.scaleRadius(label: String): Any? {
        if (!GlassConfig.isActive) return proceed()
        return proceedWithArgs { args ->
            val value = args.getOrNull(2) as? Float ?: return@proceedWithArgs
            if (value <= 1f) return@proceedWithArgs
            args[2] = value * BLUR_SCALE
            noteOnce(label, "$label radius scaled (first value $value)")
        }
    }

    private fun isDark(view: View): Boolean =
        (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}
