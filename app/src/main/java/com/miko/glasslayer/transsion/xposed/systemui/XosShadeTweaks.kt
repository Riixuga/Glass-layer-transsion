package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.view.View
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * XOS (Transsion) shade tweaks, dark theme only:
 *  - Mirror scale off: the screen no longer shrinks when the blur appears while the shade opens.
 *  - Grey tints off: the panel blend shader and panel tint colour are removed, and the union (GPU) tint colours are made
 *    transparent, so the shade is transparent with the stock blur.
 *
 * Blur and dim are left at stock.
 */
object XosShadeTweaks {

    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    fun install(): Int {
        var hooks = 0

        // 1. Panel blend shader (grey tint on the blurred texture). Removed in dark theme.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("panelXfermode") { chain ->
            val context = chain.args.getOrNull(0) as? Context
            if (!GlassConfig.isActive || context == null || !isDark(context)) return@hookAll chain.proceed()
            noteOnce("xfermode", "panel blend shader removed (dark theme)")
            null
        }

        // 2. Panel tint colour. Set to transparent in dark theme.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint set to transparent")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 3. Union (GPU) tint colours. Set to transparent in dark theme, static and dynamic, light and dark paths.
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

        // 4. Mirror scale: the effect that makes the screen shrink while the blur appears. Switched off by calling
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
