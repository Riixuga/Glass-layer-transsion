package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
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
 * XOS (Transsion) shade tweaks: blur only. In dark theme the grey and black tints and the panel dim are removed, so the
 * notification shade and quick settings are transparent with blur. Blur strength comes from the "XOS shade blur" setting.
 *
 * Hooks:
 *  - Panel blur radius: StaticBlurHelper.enableBlur and TranDepthController.updateEffectBlurRadius.
 *  - RenderScript blur used for the wallpaper behind the panel.
 *  - Window blur of the NotificationShade window: BlurUtils.applyBlur.
 *  - Panel blend shader and tint colour: removed (dark theme).
 *  - Union (GPU) tint colours: set to transparent (dark theme), static and dynamic, light and dark paths.
 *  - Mirror scale: switched off by TranUnionRenderEffectProxy.disableMirrorScale.
 *
 * updateBlurRadius and enableEffectBlur are not touched: their float argument is the expansion fraction used for the
 * open animation, so scaling it would break the animation.
 */
object XosShadeTweaks {

    private const val RENDERSCRIPT_MAX = 25f

    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val STATIC_BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val BLUR_UTILS = "com.android.systemui.statusbar.BlurUtils"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    // Blur multipliers from the "XOS shade blur" setting (1.0 = stock). Window blur follows the same setting.
    private fun blurScale(): Float = GlassConfig.xosShadeBlur

    private fun windowBlurScale(): Float = (GlassConfig.xosShadeBlur * 4f / 3f).coerceAtMost(1.5f)

    fun install(): Int {
        var hooks = 0

        // 1. Panel blur radius (non-texture path, radius constant 200f).
        hooks += HookEnv.findClass(STATIC_BLUR_HELPER).hookAll("enableBlur") { chain ->
            if (!GlassConfig.isActive || chain.args.size != 4) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args[2] as? Float ?: return@proceedWithArgs
                if (radius > 0f) {
                    args[2] = radius * blurScale()
                    noteOnce("panel", "panel blur radius $radius -> ${args[2]}")
                }
            }
        }

        // 2. Union (GPU) blur radius.
        hooks += HookEnv.findClass(DEPTH_CONTROLLER).hookAll("updateEffectBlurRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(2) as? Float ?: return@proceedWithArgs
                if (radius > 1f) {
                    args[2] = radius * blurScale()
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
                args[0] = (radius * blurScale()).coerceIn(1f, RENDERSCRIPT_MAX)
                noteOnce("renderscript", "renderscript radius $radius -> ${args[0]}")
            }
        }

        // 4. Window blur of the notification shade. ShadeGlass also multiplies this by its backgroundBlur setting.
        hooks += HookEnv.findClass(BLUR_UTILS).hookAll("applyBlur") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val title = (args.getOrNull(0).field("mWindowAttributes") as? WindowManager.LayoutParams)
                    ?.title?.toString()
                if (title != SHADE_WINDOW_TITLE) return@proceedWithArgs
                val radius = args.getOrNull(1) as? Int ?: return@proceedWithArgs
                if (radius <= 0) return@proceedWithArgs
                args[1] = (radius * windowBlurScale()).roundToInt()
                noteOnce("window", "window blur radius $radius -> ${args[1]}")
            }
        }

        // 5. Panel blend shader (grey tint on the blurred texture). Removed in dark theme.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("panelXfermode") { chain ->
            val context = chain.args.getOrNull(0) as? Context
            if (!GlassConfig.isActive || context == null || !isDark(context)) return@hookAll chain.proceed()
            noteOnce("xfermode", "panel blend shader removed (dark theme)")
            null
        }

        // 6. Panel tint colour. Set to transparent in dark theme.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint set to transparent")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 7. Union (GPU) tint colours. Set to transparent in dark theme, on both screens.
        val union = HookEnv.findClass(UNION_PROXY)

        // Static: enableBlendColorDark / Light (c1, c2, c3, m1, m2, m3). Colours are args 0..2.
        hooks += union.hookAll("enableBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = Color.TRANSPARENT
                noteOnce("static-dark", "static dark union tint set to transparent")
            }
        }
        hooks += union.hookAll("enableBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = Color.TRANSPARENT
                noteOnce("static-light", "static light union tint set to transparent")
            }
        }

        // Dynamic: enableDynamicBlendColorDark / Light (m1, s1, e1, m2, s2, e2, m3, s3, e3). Colours are args 1, 2, 4, 5, 7, 8.
        hooks += union.hookAll("enableDynamicBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                noteOnce("dynamic-dark", "dynamic dark union tint set to transparent")
            }
        }
        hooks += union.hookAll("enableDynamicBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                noteOnce("dynamic-light", "dynamic light union tint set to transparent")
            }
        }

        // 8. Mirror scale: the effect that pulls the home screen into the panel while it opens. Switched off by calling
        //    disableMirrorScale on the same proxy.
        hooks += union.hookAll("enableMirrorScale") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            noteOnce("mirror", "mirror scale suppressed (requested ${chain.args.getOrNull(0)})")
            runCatching { chain.thisObject?.javaClass?.getMethod("disableMirrorScale")?.invoke(chain.thisObject) }
            null
        }

        return hooks
    }

    private fun systemIsDark(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
