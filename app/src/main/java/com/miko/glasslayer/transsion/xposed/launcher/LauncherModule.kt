package com.miko.glasslayer.transsion.xposed.launcher

import android.content.pm.ApplicationInfo
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.prefs.ModulePrefs
import com.miko.glasslayer.transsion.xposed.systemui.ButtonGlass
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.SliderGlass
import com.miko.glasslayer.transsion.xposed.systemui.SwitchGlass
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import java.util.concurrent.atomic.AtomicBoolean

// HiOS/XOS keep the launcher (dock, folders) and the lockscreen wallpaper/clock in their own APKs,
// so nothing hooked inside SystemUI ever reaches them. This module runs the same class-agnostic
// installers in those processes; SurfaceProbe reports the class names of their glass surfaces so the
// launcher and wallpaper mods can be pointed at the real views.
object LauncherModule {

    val PACKAGES = setOf(
        "com.transsion.hilauncher",
        "com.transsion.XOSLauncher",
        "com.transsion.launcher",
        "com.android.launcher3",
        "com.transsion.wallpaper",
        "com.transsion.wallpaperpicker",
        "com.transsion.keyguard",
        "com.transsion.lockscreen"
    )

    private val started = AtomicBoolean(false)

    private val installers: List<Pair<String, () -> Int>> = listOf(
        "ViewGlassUnderlay" to ViewGlassUnderlay::install,
        "ButtonGlass" to ButtonGlass::install,
        "SliderGlass" to SliderGlass::install,
        "SwitchGlass" to SwitchGlass::install,
        "SurfaceProbe" to SurfaceProbe::install
    )

    fun claim(): Boolean = started.compareAndSet(false, true)

    fun start(info: ApplicationInfo?) {
        // Live backdrop stays on here: unlike Settings, the launcher is drawn straight over the
        // wallpaper, so its dock and folder glass needs the real-time capture path.
        ModulePrefs.init(HookEnv.module, info?.deviceProtectedDataDir)
        GlassConfig.reload()
        ModulePrefs.addListener {
            GlassConfig.reload()
            refresh()
        }
        installers.forEach { (name, install) ->
            try {
                HookEnv.owner = name
                val hooks = install()
                HookEnv.log(if (hooks > 0) "Launcher $name: $hooks hooks" else "Launcher $name: no hooks matched")
            } catch (throwable: Throwable) {
                HookEnv.log("Launcher $name install failed", throwable)
            }
        }
        HookEnv.owner = ""
    }

    private fun refresh() {
        try {
            ViewGlassUnderlay.refresh()
            ButtonGlass.refresh()
            SliderGlass.refresh()
            SwitchGlass.refresh()
        } catch (throwable: Throwable) {
            HookEnv.log("Launcher refresh failed", throwable)
        }
    }
}
