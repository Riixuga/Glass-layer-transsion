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
 * XOS (Transsion) shade tweaks for the notification center and quick settings: less blur, and a black tint in dark
 * theme in place of the grey tint XOS paints over the blurred background.
 *
 * Verified in TranSystemUI.apk:
 *  - Panel blur radius: StaticBlurHelper.enableBlur(View, Drawable, radius, Z), and
 *    TranDepthController.updateEffectBlurRadius(View, proxy, radius).
 *  - Union (GPU) tint: DepthUtil.updateEffectBlurColor and enableDynamicBlendColor call
 *    TranUnionRenderEffectProxy.enableBlendColorDark/Light (three ARGB colours) or enableDynamicBlendColorDark/Light
 *    (start/end colours). The light path is taken for the brighter wallpapers. In dark system theme all four paths
 *    are made black, and each colour keeps the alpha XOS gave it, scaled to DARK_TINT_ALPHA.
 *  - Mirror scale: TranUnionRenderEffectProxy.enableMirrorScale, which pulls the background into the panel while it
 *    opens. It is switched off by calling disableMirrorScale on the same proxy.
 *  - Panel tint: PanelBlurView.panelXfermode (grey blend shader) is removed, setBlurColor is made transparent, and a
 *    black dim is drawn after the stock draw, scaled by the panel's own alpha so it leaves with the panel.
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

    // Black dim over the blurred panel in dark theme, 0 = none, 255 = solid black. It is multiplied by the panel's
    // alpha, so it fades out with the panel instead of staying behind after the shade is closed.
    private const val DIM_ALPHA = 142

    // The panel dim is the layer that darkens the shade. Turning it off brought the grey back.
    private const val PANEL_DIM_ENABLED = true

    // Strength of the black union tint in dark theme, 255 = full. Each stock colour keeps its own alpha, scaled to this
    // value. A colour XOS clears (alpha 0) stays clear, so the tint goes away when the shade is closed.
    private const val DARK_TINT_ALPHA = 122

    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val STATIC_BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val DEPTH_UTIL = "com.transsion.systemui.blur.DepthUtil"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val BLUR_UTILS = "com.android.systemui.statusbar.BlurUtils"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"
    private const val SCRIM_CONTROLLER = "com.android.systemui.statusbar.phone.ScrimController"
    private val SHADE_SCRIM_STATES = setOf("SHADE_LOCKED", "UNLOCKED")
    private const val SHADE_OPEN_ALPHA = 0.01f

    // Scales the stock scrim alpha on the home screen (1.0 = stock). Lower = lighter, higher = darker.
    private const val HOME_SCRIM_ALPHA_SCALE = 1.0f

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // True only while the notification shade is open, read from the behind scrim. The tint and the dim are applied
    // only in this state, so they cannot come back on the lock screen after the shade has closed.
    @Volatile
    private var shadeOpen = false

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

        // 5. Panel blend shader (the grey tint applied to the blurred texture). Dark theme only.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("panelXfermode") { chain ->
            val context = chain.args.getOrNull(0) as? Context
            if (!GlassConfig.isActive || context == null || !isDark(context)) return@hookAll chain.proceed()
            noteOnce("xfermode", "panel blend shader removed (dark theme)")
            null
        }

        // 6. Panel tint colour. In dark theme the grey colour becomes transparent, and the black dim in draw() takes
        //    its place.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || !shadeOpen || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint replaced by black dim")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 7. Black dim drawn over the panel after the stock draw, in dark theme only. The alpha is the dim multiplied
        //    by the panel's own alpha, so the dim is gone as soon as the panel fades out.
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.getOrNull(0) as? Canvas
            val result = chain.proceed()
            if (PANEL_DIM_ENABLED && GlassConfig.isActive && shadeOpen && view != null && canvas != null &&
                view.isShown && isDark(view.context)
            ) {
                val alpha = (DIM_ALPHA * view.alpha).roundToInt()
                if (alpha > 0) {
                    canvas.drawColor(Color.argb(alpha, 0, 0, 0))
                    noteOnce("dim", "black dim alpha $DIM_ALPHA (scaled by panel alpha) drawn over panel")
                }
            }
            result
        }

        // 8. Diagnostics only: logs the colour and flag the union blend path is called with. Behaviour is not changed.
        hooks += HookEnv.findClass(DEPTH_UTIL).hookAll("updateEffectBlurColor") { chain ->
            noteOnce(
                "union-color",
                "union blend colour called, F=${chain.args.getOrNull(2)} Z=${chain.args.getOrNull(3)}"
            )
            chain.proceed()
        }

        // 8b. Shade-open state, read from the behind scrim. On the home screen (UNLOCKED) the scrims are the shade's dim
        //     layer, and XOS tints them grey. There the colour is replaced with black and the alpha is kept (scaled by
        //     HOME_SCRIM_ALPHA_SCALE). The lock screen (SHADE_LOCKED) is not changed here, it already has the panel dim.
        hooks += HookEnv.findClass(SCRIM_CONTROLLER).hookAll("updateScrimColor") { chain ->
            val scrim = chain.args.firstOrNull { it is View }
            val alpha = chain.args.firstOrNull { it is Float } as? Float ?: 0f
            val state = chain.thisObject.field("mState")?.toString()
            val isBehind = scrim != null && scrim === chain.thisObject.field("mScrimBehind")
            val isNotifications = scrim != null && scrim === chain.thisObject.field("mNotificationsScrim")
            if (isBehind) shadeOpen = state in SHADE_SCRIM_STATES && alpha > SHADE_OPEN_ALPHA
            if (!GlassConfig.isActive || state != "UNLOCKED" || !systemIsDark() || !(isBehind || isNotifications)) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                val colorIndex = args.indexOfFirst { it is Int }
                val alphaIndex = args.indexOfFirst { it is Float }
                if (colorIndex < 0) return@proceedWithArgs
                val stock = args[colorIndex] as Int
                args[colorIndex] = Color.BLACK
                if (alphaIndex >= 0) args[alphaIndex] = (args[alphaIndex] as Float) * HOME_SCRIM_ALPHA_SCALE
                noteOnce("home-scrim", "home scrim colour ${hexOf(stock)} -> black, alpha x $HOME_SCRIM_ALPHA_SCALE")
            }
        }

        // 9. Union (GPU) tint. Dark paths get the black tint. Light paths are cleared to transparent, because they carry
        //    the grey and they arrive about a second after the dark path, which made the shade darker in steps.
        val union = HookEnv.findClass(UNION_PROXY)

        // Static: enableBlendColorDark / enableBlendColorLight (c1, c2, c3, m1, m2, m3). Colours are args 0..2.
        hooks += union.hookAll("enableBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = darkTint(args[i] as? Int ?: 0)
                noteOnce("static-dark", "static dark tint scaled from stock alpha (max $DARK_TINT_ALPHA)")
            }
        }
        hooks += union.hookAll("enableBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 6) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = Color.TRANSPARENT
                noteOnce("static-light", "static light tint cleared")
            }
        }

        // Dynamic: enableDynamicBlendColorDark / Light (m1, s1, e1, m2, s2, e2, m3, s3, e3). Start/end colours of all
        // three layers are args 1, 2, 4, 5, 7, 8. The blend modes stay as XOS set them.
        hooks += union.hookAll("enableDynamicBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                noteOnce("dynamic-dark", "dynamic dark tint before: ${args.joinToString { hexOf(it) }}")
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = darkTint(args[i] as? Int ?: 0)
            }
        }
        hooks += union.hookAll("enableDynamicBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                noteOnce("dynamic-light", "dynamic light tint cleared")
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
            }
        }

        // 10. Mirror scale: the effect that pulls the home screen into the panel while it opens. It is switched off by
        //     calling disableMirrorScale on the same proxy.
        hooks += union.hookAll("enableMirrorScale") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            noteOnce("mirror", "mirror scale suppressed (requested ${chain.args.getOrNull(0)})")
            runCatching { chain.thisObject?.javaClass?.getMethod("disableMirrorScale")?.invoke(chain.thisObject) }
            null
        }

        return hooks
    }

    // Black with the stock colour's alpha, scaled so that full alpha becomes DARK_TINT_ALPHA. Alpha 0 stays 0, so a
    // tint XOS clears leaves nothing behind.
    private fun darkTint(color: Int): Int {
        val alpha = Color.alpha(color)
        return if (alpha == 0) Color.TRANSPARENT else Color.argb(alpha * DARK_TINT_ALPHA / 255, 0, 0, 0)
    }

    private fun hexOf(value: Any?): String =
        (value as? Int)?.let { "0x" + Integer.toHexString(it) } ?: value.toString()

    private fun systemIsDark(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
