package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
 *    (start/end colours, three layers). Light is used on the home screen, dark on the lock screen.
 *  - Mirror scale: TranUnionRenderEffectProxy.enableMirrorScale, which pulls the background into the panel while it
 *    opens. It is switched off by calling disableMirrorScale on the same proxy.
 *  - Panel tint: PanelBlurView.setBlurColor is made transparent and a black dim is drawn after the stock draw, scaled
 *    by the panel's own alpha.
 *  - Window blur: BlurUtils.applyBlur(ViewRootImpl, radius, Z) for the NotificationShade window.
 *  - Shade state: ScrimController.updateScrimColor exposes mState. SHADE_LOCKED (lock screen) and UNLOCKED (home)
 *    are the states in which the shade can be open. Any other state (KEYGUARD after the shade closes) switches all
 *    tint and dim off.
 *
 * updateBlurRadius and enableEffectBlur are not touched: their float argument is the expansion fraction used for
 * the open animation, so scaling it would break the animation.
 */
object XosShadeTweaks {

    private const val RENDERSCRIPT_MAX = 25f
    private const val PANEL_DIM_ENABLED = true

    // Union tint strength relative to the panel dim (122 / 142, as tuned on the lock screen).
    private const val TINT_TO_DIM = 122f / 142f

    // Light colours on the shade scrims (the white band behind the cards) are multiplied by LIGHT_FACTOR in dark
    // theme. Colours darker than LIGHT_THRESHOLD (0..1 luminance) are left unchanged.
    private const val LIGHT_THRESHOLD = 0.5
    private const val LIGHT_FACTOR = 0.45f


    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val STATIC_BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val DEPTH_UTIL = "com.transsion.systemui.blur.DepthUtil"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val BLUR_UTILS = "com.android.systemui.statusbar.BlurUtils"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val SCRIM_CONTROLLER = "com.android.systemui.statusbar.phone.ScrimController"
    private const val SHADE_WINDOW_TITLE = "NotificationShade"

    // Scrim states in which the notification shade can be open: SHADE_LOCKED on the lock screen, UNLOCKED on home.
    private val SHADE_SCRIM_STATES = setOf("SHADE_LOCKED", "UNLOCKED")

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // Diagnostics: the view tree is logged once per scrim state (lock screen, home) so the hierarchy can be read.
    private val dumpedStates = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var treeLines = 0

    // Last ScrimController state, written on every scrim update and read by the tint and dim hooks.
    @Volatile
    private var scrimState: String = ""

    private val shadeOpen: Boolean
        get() = scrimState in SHADE_SCRIM_STATES

    private val onHome: Boolean
        get() = scrimState == "UNLOCKED"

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
                    args[2] = radius * blurScale()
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
                args[1] = (radius * windowBlurScale()).roundToInt()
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

        // 6. Panel tint colour. In dark theme, while the shade is open, the grey colour becomes transparent and the
        //    black dim in draw() takes its place.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || !shadeOpen || view == null || !isDark(view.context)) {
                return@hookAll chain.proceed()
            }
            noteOnce("tint", "panel tint replaced by black dim")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 7. Black dim drawn over the panel after the stock draw. Only while the shade is open, scaled by the panel alpha.
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.getOrNull(0) as? Canvas
            val result = chain.proceed()
            if (PANEL_DIM_ENABLED && GlassConfig.isActive && shadeOpen && view != null && canvas != null &&
                view.isShown && isDark(view.context)
            ) {
                val alpha = (dimAlpha() * view.alpha).roundToInt()
                if (alpha > 0) {
                    canvas.drawColor(Color.argb(alpha, 0, 0, 0))
                    noteOnce("dim", "black dim alpha ${dimAlpha()} (scaled by panel alpha) drawn over panel")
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

        // 8b. Scrim state. Every ScrimController update records mState, so the tint hooks know whether the shade is on
        //     the lock screen, on home, or closed (KEYGUARD).
        hooks += HookEnv.findClass(SCRIM_CONTROLLER).hookAll("updateScrimColor") { chain ->
            scrimState = chain.thisObject.field("mState")?.toString() ?: ""
            val scrim = chain.args.firstOrNull { it is View }
            val isShadeScrim = scrim != null && (
                scrim === chain.thisObject.field("mScrimBehind") ||
                    scrim === chain.thisObject.field("mNotificationsScrim")
                )
            if (shadeOpen && scrim is View && dumpedStates.add(scrimState)) {
                val root = scrim.rootView
                mainHandler.postDelayed({ dumpTree(root) }, 500L)
            }
            if (!GlassConfig.isActive || !systemIsDark() || !isShadeScrim || scrimState !in SHADE_SCRIM_STATES) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                val colorIndex = args.indexOfFirst { it is Int }
                if (colorIndex < 0) return@proceedWithArgs
                val stock = args[colorIndex] as Int
                args[colorIndex] = darkenIfLight(stock)
                noteOnce("scrim-light", "light shade scrim colour ${hexOf(stock)} darkened")
            }
        }

        // 9. Union (GPU) tint. Dark path: black on both screens. Light path (home only, bright wallpaper): black on the
        //    first two layers and cleared on the third, which carries the grey. Light path on the lock screen: cleared,
        //    because it arrives about a second after the dark path and made the lock screen darker in steps.
        val union = HookEnv.findClass(UNION_PROXY)

        // Static dark: enableBlendColorDark(c1, c2, c3, m1, m2, m3). Colours are args 0..2.
        hooks += union.hookAll("enableBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 6) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = darkTint(args[i] as? Int ?: 0)
                noteOnce("static-dark", "static dark tint scaled from stock alpha (max ${tintAlpha()})")
            }
        }

        // Static light: enableBlendColorLight(c1, c2, c3, m1, m2, m3).
        hooks += union.hookAll("enableBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 6) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                for (i in 0..2) args[i] = if (onHome) darkTint(args[i] as? Int ?: 0, GlassConfig.xosShadeHomeTint) else Color.TRANSPARENT
                noteOnce(
                    "static-light",
                    if (onHome) "home: static light tint -> black" else "lock screen: static light tint cleared"
                )
            }
        }

        // Dynamic dark: enableDynamicBlendColorDark(m1, s1, e1, m2, s2, e2, m3, s3, e3). Colours are args 1, 2, 4, 5, 7, 8.
        hooks += union.hookAll("enableDynamicBlendColorDark") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 9) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                noteOnce("dynamic-dark", "dynamic dark tint before: ${args.joinToString { hexOf(it) }}")
                for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = darkTint(args[i] as? Int ?: 0)
            }
        }

        // Dynamic light: enableDynamicBlendColorLight(m1, s1, e1, m2, s2, e2, m3, s3, e3).
        hooks += union.hookAll("enableDynamicBlendColorLight") { chain ->
            if (!GlassConfig.isActive || !shadeOpen || !systemIsDark() || chain.args.size != 9) {
                return@hookAll chain.proceed()
            }
            chain.proceedWithArgs { args ->
                if (onHome) {
                    for (i in intArrayOf(1, 2, 4, 5)) args[i] = darkTint(args[i] as? Int ?: 0, GlassConfig.xosShadeHomeTint)
                    for (i in intArrayOf(7, 8)) args[i] = Color.TRANSPARENT
                    noteOnce("dynamic-light-home", "home: dynamic light layers 1 and 2 -> black, layer 3 cleared")
                } else {
                    for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                    noteOnce("dynamic-light", "lock screen: dynamic light tint cleared")
                }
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

    // Multiplies a light colour by LIGHT_FACTOR, keeping its alpha. Dark colours are returned unchanged.
    private fun darkenIfLight(color: Int): Int {
        val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        if (luminance < LIGHT_THRESHOLD) return color
        return Color.argb(
            Color.alpha(color),
            (Color.red(color) * LIGHT_FACTOR).roundToInt(),
            (Color.green(color) * LIGHT_FACTOR).roundToInt(),
            (Color.blue(color) * LIGHT_FACTOR).roundToInt()
        )
    }

    // Diagnostics only. Logs the window's view tree with positions, alpha and background colour, so the position of the
    // white layer relative to the notification cards can be read from the LSPosed log (filter "XosShadeTweaks").
    private const val TREE_MAX_DEPTH = 14
    private const val TREE_MAX_LINES = 400

    private fun dumpTree(root: View) {
        treeLines = 0
        HookEnv.log("XosShadeTweaks: tree root ${root.javaClass.name} ${root.width}x${root.height} state=$scrimState")
        walkTree(root, 0, IntArray(2))
    }

    private fun walkTree(view: View, depth: Int, loc: IntArray) {
        if (depth > TREE_MAX_DEPTH || treeLines >= TREE_MAX_LINES) return
        treeLines++
        view.getLocationOnScreen(loc)
        val bg = when (val background = view.background) {
            null -> "-"
            is ColorDrawable -> hexOf(background.color)
            else -> background.javaClass.simpleName
        }
        val idName = if (view.id != View.NO_ID) {
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("#${view.id}")
        } else {
            ""
        }
        HookEnv.log(
            "XosShadeTweaks: tree ${"  ".repeat(depth)}${view.javaClass.simpleName} $idName " +
                "[${loc[0]},${loc[1]} ${view.width}x${view.height}] alpha=${view.alpha} vis=${view.visibility} bg=$bg"
        )
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walkTree(view.getChildAt(i), depth + 1, loc)
        }
    }

    // Black with the stock colour's alpha, scaled so that full alpha becomes tintAlpha(). Alpha 0 stays 0, so a
    // tint XOS clears leaves nothing behind.
    private fun darkTint(color: Int, scale: Float = 1f): Int {
        val alpha = Color.alpha(color)
        if (alpha == 0) return Color.TRANSPARENT
        val value = (alpha * tintAlpha() / 255f * scale).roundToInt().coerceIn(0, 255)
        return Color.argb(value, 0, 0, 0)
    }

    // Values from the app settings (Background page). Read on every call, so a change applies after a settings reload.
    private fun blurScale(): Float = GlassConfig.xosShadeBlur
    private fun windowBlurScale(): Float = (GlassConfig.xosShadeBlur * 4f / 3f).coerceAtMost(1.5f)
    private fun dimAlpha(): Int = (GlassConfig.xosShadeDim * 255f).roundToInt()
    private fun tintAlpha(): Int = (GlassConfig.xosShadeDim * 255f * TINT_TO_DIM).roundToInt()

    private fun hexOf(value: Any?): String =
        (value as? Int)?.let { "0x" + Integer.toHexString(it) } ?: value.toString()

    private fun systemIsDark(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
