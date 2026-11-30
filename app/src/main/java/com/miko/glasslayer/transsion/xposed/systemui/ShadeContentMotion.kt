package com.miko.glasslayer.transsion.xposed.systemui

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import kotlin.math.roundToInt

/**
 * Motion for the notification centre and the quick settings tiles while the shade opens. It follows the same expansion
 * as [ShadeEdgeGlass] and the divider:
 *  - the notification stack and the tile grid slide down from above by [SLIDE_DP] at the start of the open, and are
 *    clipped at the wipe edge, so their content comes out from under the divider as it passes;
 *  - each quick tile icon appears once the wipe edge reaches it, stepped by its tile index so the row fills in left to
 *    right, and drops into place by [ICON_DROP_DP].
 *
 * Targets are matched through the superclass chain because XOS subclasses the stack (TrNotificationStackScrollLayout
 * extends TrBaseNotificationStackScrollLayout extends NotificationStackScrollLayout). Once the shade is fully open or the
 * feature is off, every view is put back to stock: translation 0, no clip, alpha 1.
 */
internal object ShadeContentMotion {

    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
    private const val TILE_LAYOUT = "com.android.systemui.qs.TileLayout"
    private const val SLIDE_DP = 56f
    private const val ICON_DROP_DP = 10f
    private const val TILE_STEP_DP = 6f

    /** [progress] is the expansion, [moving] is false when the content should be at stock (open, closed or feature off). */
    fun apply(window: ViewGroup, progress: Float, moving: Boolean) {
        val density = window.resources.displayMetrics.density
        val edge = ShadeEdgeGlass.wipeEdge(window.height)
        val slide = (progress - 1f) * SLIDE_DP * density
        walk(window) { view ->
            when {
                isNamed(view, STACK) && !inKeyguard(view) -> {
                    place(view, moving, edge, slide)
                    true
                }
                isNamed(view, TILE_LAYOUT) && !inKeyguard(view) -> {
                    place(view, moving, edge, slide)
                    val tiles = view as? ViewGroup
                    if (tiles != null) {
                        for (index in 0 until tiles.childCount) {
                            revealTile(tiles.getChildAt(index), index, moving, edge, density)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    // Slides the view down with the wipe and clips it at the edge. The clip is in the view's own coordinates, so the
    // edge is converted with the view's current window position (translation included).
    private fun place(view: View, moving: Boolean, edge: Float, slide: Float) {
        if (!moving) {
            if (view.translationY != 0f) view.translationY = 0f
            if (view.clipBounds != null) view.clipBounds = null
            return
        }
        view.translationY = slide
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val bottom = (edge - loc[1]).roundToInt().coerceIn(0, view.height)
        view.clipBounds = Rect(0, 0, view.width, bottom)
    }

    private fun revealTile(tile: View, index: Int, moving: Boolean, edge: Float, density: Float) {
        val icon = findIcon(tile) ?: return
        if (!moving) {
            if (icon.alpha != 1f) icon.alpha = 1f
            if (icon.translationY != 0f) icon.translationY = 0f
            return
        }
        val loc = IntArray(2)
        icon.getLocationInWindow(loc)
        // Untransformed top of the icon this frame: the window position minus the icon's own translation.
        val top = loc[1] - icon.translationY
        val step = index * TILE_STEP_DP * density
        val reveal = ((edge - top - step) / icon.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        icon.alpha = reveal
        icon.translationY = (1f - reveal) * ICON_DROP_DP * density
    }

    // The tile icon is the first ImageView whose resource name mentions "icon"; otherwise the first ImageView.
    private fun findIcon(tile: View): ImageView? {
        if (tile !is ViewGroup) return null
        var named: ImageView? = null
        var first: ImageView? = null
        walk(tile) { view ->
            if (view is ImageView && view.width > 0) {
                if (first == null) first = view
                if (named == null && entryName(view).contains("icon")) named = view
            }
            false
        }
        return named ?: first
    }

    private fun entryName(view: View): String =
        if (view.id == View.NO_ID) "" else try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Throwable) {
            ""
        }

    // Pre-order walk. The visitor returns true to stop descending into that subtree.
    private fun walk(view: View, visit: (View) -> Boolean) {
        if (visit(view)) return
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walk(view.getChildAt(index), visit)
        }
    }

    // The keyguard shares the shade window and has its own notification stack; it must not move with the shade.
    private fun inKeyguard(view: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (entryName(node).contains("keyguard")) return true
            node = node.parent as? View
        }
        return false
    }

    private fun isNamed(view: View, name: String): Boolean {
        var type: Class<*>? = view.javaClass
        while (type != null) {
            if (type.name == name) return true
            type = type.superclass
        }
        return false
    }
}
