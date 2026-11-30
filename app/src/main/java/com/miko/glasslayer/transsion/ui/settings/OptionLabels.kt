package com.miko.glasslayer.transsion.ui.settings

import androidx.annotation.StringRes
import com.miko.glasslayer.transsion.R
import com.miko.glasslayer.transsion.domain.model.GlassToggle

@StringRes
internal fun optionTitle(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple
    GlassToggle.SHADE_EDGE -> R.string.option_shade_edge
    else -> R.string.page_enabled
}

@StringRes
internal fun optionSummary(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press_summary
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press_summary
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple_summary
    GlassToggle.SHADE_EDGE -> R.string.option_shade_edge_summary
    else -> R.string.page_enabled
}
