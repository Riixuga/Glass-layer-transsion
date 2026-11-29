package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * XOS (Transsion) shade tweaks for the notification center and quick settings: less blur, and a black dim in
 * dark theme in place of the grey tint XOS paints over the blurred background.
 *
 * Verified in TranSystemUI.apk:
 *  - Panel blur radius: StaticBlurHelper.enableBlur(View, Drawable, radius, Z). performBlurForPanelView passes
 *    the constant 200f as radius. Also TranDepthController.updateEffectBlurRadius(View, proxy, radius), which gets
 *    lerp(0, 200, fraction) from updateBlurRadius.
 *  - Grey tint, panel: PanelBlurView.panelXfermode(Context) builds a blend shader from SysUIBlendColor MODE_PANEL
 *    (color1..3) that is applied to the blurred texture. It is removed here.
 *  - Grey tint, panel fallback: PanelBlurView.setBlurColor(argb) is painted in draw(). Here it is replaced by a
 *    black dim drawn after the stock draw.
 *  - Window blur: BlurUtils.applyBlur(ViewRootImpl, radius, Z) for the NotificationShade window.
 *
 * updateBlurRadius and enableEffectBlur are not touched: their float argument is the expansion fraction used for
 * the open animation, so scaling it would break the animation.
 */
object XosShadeTweaks {

    // Multipliers on the stock XOS values (1.0 = stock). Lower = less blur.
    private const val PANEL_BLUR_SCALE = 0.3f
    private const val WINDOW_BLUR_SCALE = 0.4f
    private const val RENDERSCRIPT_MAX = 25f

    // Black dim over the blurred panel in dark theme, 0 = none, 255 = solid black.
    private const val DIM_ALPHA = 150

    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val STATIC_BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val DEPTH_UTIL = "com.transsion.systemui.blur.DepthUtil"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val BLUR_UTILS = "com.android.systemui.statusbar.BlurUtils"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    fun install(): Int {
        var hooks = 0

        // 1. Panel blur radius (non-texture path, radius constant 200f).
        hooks += HookEnv.findClass(STATIC_BLUR_HELPER).hookAll("enableBlur") { chain ->
            if (!GlassConfig.isActive || chain.args.size != 4) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args[2] as? Float ?: return@proceedWithArgs
                if (radius > 0f) {
                    args[2] = radius * PANEL_BLUR_SCALE
                    noteOnce("panel", "panel blur radius $radius -> ${args[2]}")
                }
            }
        }

        // 2. Union (GPU) blur radius, the value updateBlurRadius computes from lerp(0, 200, fraction).
        hooks += HookEnv.findClass(DEPTH_CONTROLLER).hookAll("updateEffectBlurRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(2) as? Float ?: return@proceedWithArgs
                if (radius > 1f) {
                    args[2] = radius * PANEL_BLUR_SCALE
                    noteOnce("union", "union blur radius $radius -> ${args[2]}")
                }
            }
        }

        // 3. RenderScript blur (screenshot blur used for the wallpaper behind the panel).
        hooks += HookEnv.findClass(RENDERSCRIPT_BLUR).hookAll("setRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(0) as? Float ?: return@proceedWithArgs
                if (radius <= 0f) return@proceedWithArgs
                args[0] = (radius * PANEL_BLUR_SCALE).coerceIn(1f, RENDERSCRIPT_MAX)
                noteOnce("renderscript", "renderscript radius $radius -> ${args[0]}")
            }
        }

        // 4. Window blur of the notification shade. ShadeGlass also multiplies this by its backgroundBlur setting,
        //    so both apply; lower backgroundBlur in the app if the result is too sharp.
        hooks += HookEnv.findClass(BLUR_UTILS).hookAll("applyBlur") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val title = (args.getOrNull(0).field("mWindowAttributes") as? WindowManager.LayoutParams)
                    ?.title?.toString()
                if (title != SHADE_WINDOW_TITLE) return@proceedWithArgs
                val radius = args.getOrNull(1) as? Int ?: return@proceedWithArgs
                if (radius <= 0) return@proceedWithArgs
                args[1] = (radius * WINDOW_BLUR_SCALE).roundToInt()
                noteOnce("window", "window blur radius $radius -> ${args[1]}")
            }
        }

        // 5. Panel blend shader (the grey tint applied to the blurred texture). Dark theme only; light theme keeps
        //    the stock look.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("panelXfermode") { chain ->
            val context = chain.args.getOrNull(0) as? Context
            if (!GlassConfig.isActive || context == null || !isDark(context)) return@hookAll chain.proceed()
            noteOnce("xfermode", "panel blend shader removed (dark theme)")
            null
        }

        // 6. Panel tint colour. In dark theme the grey colour is replaced by transparent, and the black dim in
        //    draw() takes its place.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint replaced by black dim")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 7. Black dim drawn over the panel after the stock draw, in dark theme only.
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.getOrNull(0) as? Canvas
            val result = chain.proceed()
            if (GlassConfig.isActive && view != null && canvas != null && isDark(view.context)) {
                canvas.drawColor(Color.argb(DIM_ALPHA, 0, 0, 0))
                noteOnce("dim", "black dim alpha $DIM_ALPHA drawn over panel")
            }
            result
        }

        // 8. Diagnostics only: logs the colour and flag the union blend path is called with, so the next log shows
        //    whether the GPU tint is what remains. The behaviour is not changed.
        hooks += HookEnv.findClass(DEPTH_UTIL).hookAll("updateEffectBlurColor") { chain ->
            noteOnce(
                "union-color",
                "union blend colour called, F=${chain.args.getOrNull(2)} Z=${chain.args.getOrNull(3)}"
            )
            chain.proceed()
        }

        return hooks
    }

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
