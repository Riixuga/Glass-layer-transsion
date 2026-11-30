package com.miko.glasslayer.transsion.xposed.systemui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.miko.glasslayer.transsion.xposed.hook.Guard
import kotlin.math.min

internal const val DIVIDER_BASE_DP = 36f

/**
 * Full-window, touch-transparent layer added to the notification shade window by [ShadeEdgeGlass].
 *
 *  - [Layer.DIM]: black dim over the shade background, used when the shade's own blur view did not draw one.
 *  - [Layer.EDGE]: the divider. Its wipe edge sits at `expansion * rest`. The band is transparent, so the shade
 *    background shows through it untouched; a single hairline marks where it cuts the content. Below the edge the
 *    screen behind the shade is painted back from a capture, so the stock window blur only shows above the divider.
 */
@SuppressLint("ViewConstructor")
internal class ShadeEdgeView(context: Context, private val layer: Layer) : View(context) {

    enum class Layer { DIM, EDGE }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false

    override fun onDraw(canvas: Canvas) {
        when (layer) {
            Layer.DIM -> Guard.run("ShadeEdgeView.dim", Unit) { drawDim(canvas) }
            Layer.EDGE -> Guard.run("ShadeEdgeView.edge", Unit) { drawEdge(canvas) }
        }
    }

    private fun drawDim(canvas: Canvas) {
        if (!GlassConfig.shadeDimActive || !ShadeEdgeGlass.shadeOpen) return
        if (SystemClock.uptimeMillis() - ShadeEdgeGlass.panelDimAt < ShadeEdgeGlass.PANEL_DIM_HOLD_MS) return
        val wipe = GlassConfig.shadeEdgeActive && ShadeEdgeGlass.expansionSeen
        // Without the wipe the dim fades in with the expansion instead of popping on at full strength.
        val amount = GlassConfig.shadeDim * (if (wipe || !ShadeEdgeGlass.expansionSeen) 1f else ShadeEdgeGlass.progress)
        if (amount <= 0f) return
        val progress = ShadeEdgeGlass.progress
        if (!wipe || progress >= 1f) {
            // Fully open: one dim over the whole window, so nothing stays brighter below the last notification row.
            canvas.drawColor(ShadeEdgeGlass.dimColor(amount))
            return
        }
        val edge = ShadeEdgeGlass.wipeEdge(height)
        if (edge <= 0f) return
        canvas.save()
        canvas.clipPath(ShadeEdgeGlass.wipeClip(this, edge))
        canvas.drawColor(ShadeEdgeGlass.dimColor(amount))
        canvas.restore()
        // Below the divider the background darkens as the divider goes down, so the wipe edge reads as a boundary while
        // the shade is dragged open and is gone (nothing left outside) once the shade is fully open.
        val outside = amount * progress
        if (outside <= 0f) return
        paint.reset()
        paint.isAntiAlias = true
        paint.color = ShadeEdgeGlass.dimColor(outside)
        canvas.drawRect(0f, edge, width.toFloat(), height.toFloat(), paint)
    }

    private fun drawEdge(canvas: Canvas) {
        if (!GlassConfig.shadeEdgeActive || !ShadeEdgeGlass.expansionSeen) return
        val progress = ShadeEdgeGlass.progress
        if (progress <= 0f || progress >= 1f || width <= 0 || height <= 0) return

        val top = ShadeEdgeGlass.wipeEdge(height)
        if (top <= 0f) return
        // The window blur covers the whole shade window and cannot be clipped by a view, so the screen behind the shade
        // is painted back over the part the divider has not reached: above the edge stays blurred, below it is sharp.
        if (ShadeEdgeGlass.drawBackdropBelow(this, canvas, top) && GlassConfig.shadeDimActive) {
            // The patch covers the dim the DIM layer draws below the edge, so that dim is repeated on top of it.
            val outside = GlassConfig.shadeDim * progress
            if (outside > 0f) {
                paint.reset()
                paint.isAntiAlias = true
                paint.color = ShadeEdgeGlass.dimColor(outside)
                canvas.drawRect(0f, top, width.toFloat(), height.toFloat(), paint)
            }
        }
        val band = min(height.toFloat(), top + BASE_DP * density * GlassConfig.shadeEdgeSize) - top
        if (band < MIN_BAND_DP * density) return
        // The divider area itself is transparent so the background and the content behind it stay visible: only a
        // hairline marks where it cuts the content.
        paint.reset()
        paint.isAntiAlias = true
        paint.color = HAIRLINE
        canvas.drawRect(0f, top, width.toFloat(), top + HAIRLINE_DP * density, paint)
    }

    private companion object {
        const val BASE_DP = DIVIDER_BASE_DP
        const val MIN_BAND_DP = 3f
        const val HAIRLINE_DP = 1f
        val HAIRLINE = Color.argb(48, 255, 255, 255)
    }
}
