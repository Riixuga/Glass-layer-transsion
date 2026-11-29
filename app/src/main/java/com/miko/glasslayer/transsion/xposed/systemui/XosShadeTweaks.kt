package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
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
 * XOS (Transsion) shade tweaks, with three independent controls from the Shade background page:
 *  - XOS shade blur: blur strength only (radius of the panel, union, RenderScript and window blur).
 *  - XOS shade dim: a black overlay on the blurred panel, drawn only while the shade is open and scaled by the panel's
 *    own alpha, so it fades with the panel. Does not change the blur.
 *  - Home shade tint: black strength of the union tint on the home screen. The lock screen union tint stays transparent.
 *
 * Grey tints are removed in dark theme: panel blend shader, panel tint colour, and the union tint colours.
 * Mirror scale is switched off by calling disableMirrorScale on the union proxy.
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
    private const val SCRIM_CONTROLLER = "com.android.systemui.statusbar.phone.ScrimController"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"

    // Scrim states in which the notification shade can be open: SHADE_LOCKED on the lock screen, UNLOCKED on home.
    private val SHADE_SCRIM_STATES = setOf("SHADE_LOCKED", "UNLOCKED")

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // Last ScrimController state, written on every scrim update. Used to know whether the shade is open and on which screen.
    @Volatile
    private var scrimState: String = ""

    private val shadeOpen: Boolean
        get() = scrimState in SHADE_SCRIM_STATES

    private val onHome: Boolean
        get() = scrimState == "UNLOCKED"

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    // Blur multipliers from the "XOS shade blur" setting (1.0 = stock).
    private fun blurScale(): Float = GlassConfig.xosShadeBlur

    private fun windowBlurScale(): Float = (GlassConfig.xosShadeBlur * 4f / 3f).coerceAtMost(1.5f)

    // Black dim alpha from the "XOS shade dim" setting, 0 = none, 255 = solid black.
    private fun dimAlpha(): Int = (GlassConfig.xosShadeDim * 255f).roundToInt()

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

        // 6. Panel tint colour. Set to transparent in dark theme, so only the dim (hook 8) darkens the panel.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint set to transparent")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 7. Scrim state, read on every ScrimController update. Only the state is read; no colour is changed here.
        hooks += HookEnv.findClass(SCRIM_CONTROLLER).hookAll("updateScrimColor") { chain ->
            scrimState = chain.thisObject.field("mState")?.toString() ?: ""
            chain.proceed()
        }

        // 8. XOS shade dim: black overlay on the blurred panel, drawn after the stock draw. Only while the shade is open,
        //    scaled by the panel's own alpha so it fades with the panel. Independent of the blur.
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.getOrNull(0) as? Canvas
            val result = chain.proceed()
            if (GlassConfig.isActive && shadeOpen && view != null && canvas != null &&
                view.isShown && isDark(view.context)
            ) {
                val alpha = (dimAlpha() * view.alpha).roundToInt()
                if (alpha > 0) {
                    canvas.drawColor(Color.argb(alpha, 0, 0, 0))
                    noteOnce("dim", "XOS shade dim alpha ${dimAlpha()} drawn over panel")
                }
            }
            result
        }

        // 9. Union (GPU) tint colours.
        val union = HookEnv.findClass(UNION_PROXY)

        // Static dark: lock screen and dark path. Transparent.
        hooks += union.hookAll("enableBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = Color.TRANSPARENT
                noteOnce("static-dark", "static dark union tint set to transparent")
            }
        }

        // Static light: home uses the Home shade tint, lock screen is transparent.
        hooks += union.hookAll("enableBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = if (onHome) homeTint(args[i] as? Int ?: 0) else Color.TRANSPARENT
                noteOnce("static-light", if (onHome) "home: static light tint from Home shade tint" else "static light tint cleared")
            }
        }

        // Dynamic dark: transparent on both screens.
        hooks += union.hookAll("enableDynamicBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                noteOnce("dynamic-dark", "dynamic dark union tint set to transparent")
            }
        }

        // Dynamic light: home uses the Home shade tint on the first two layers, the third layer is cleared.
        hooks += union.hookAll("enableDynamicBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                if (onHome) {
                    for (i in intArrayOf(1, 2, 4, 5)) args[i] = homeTint(args[i] as? Int ?: 0)
                    for (i in intArrayOf(7, 8)) args[i] = Color.TRANSPARENT
                    noteOnce("dynamic-light-home", "home: dynamic light tint from Home shade tint")
                } else {
                    for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                    noteOnce("dynamic-light", "dynamic light union tint cleared")
                }
            }
        }

        // 10. Mirror scale: the effect that pulls the home screen into the panel while it opens. Switched off by calling
        //     disableMirrorScale on the same proxy.
        hooks += union.hookAll("enableMirrorScale") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            noteOnce("mirror", "mirror scale suppressed (requested ${chain.args.getOrNull(0)})")
            runCatching { chain.thisObject?.javaClass?.getMethod("disableMirrorScale")?.invoke(chain.thisObject) }
            null
        }

        return hooks
    }

    // Black with the stock colour's alpha, scaled by the Home shade tint setting (1.0 = stock alpha). Alpha 0 stays 0.
    private fun homeTint(color: Int): Int {
        val alpha = Color.alpha(color)
        if (alpha == 0) return Color.TRANSPARENT
        val value = (alpha * GlassConfig.xosShadeHomeTint).roundToInt().coerceIn(0, 255)
        return Color.argb(value, 0, 0, 0)
    }

    private fun systemIsDark(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
