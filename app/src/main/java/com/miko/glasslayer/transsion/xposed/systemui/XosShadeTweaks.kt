package com.miko.glasslayer.transsion.xposed.systemui

import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * XOS (Transsion) shade tweak: switches off the mirror scale of the union render effect. Mirror scale is what makes the
 * screen shrink when the blur appears while the shade opens. Blur, tints and dim are left at stock.
 */
object XosShadeTweaks {

    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    fun install(): Int {
        var hooks = 0

        // enableMirrorScale(scale) is replaced by disableMirrorScale() on the same proxy.
        hooks += HookEnv.findClass(UNION_PROXY).hookAll("enableMirrorScale") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            noteOnce("mirror", "mirror scale suppressed (requested ${chain.args.getOrNull(0)})")
            runCatching { chain.thisObject?.javaClass?.getMethod("disableMirrorScale")?.invoke(chain.thisObject) }
            null
        }

        return hooks
    }
}
