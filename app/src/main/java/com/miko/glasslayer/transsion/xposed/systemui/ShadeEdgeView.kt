package com.miko.glasslayer.transsion.xposed.systemui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val DIVIDER_BASE_DP = 36f

/**
 * Full-window, touch-transparent layer added to the notification shade window by [ShadeEdgeGlass].
 *
 *  - [Layer.DIM]: black dim over the shade background, used when the shade's own blur view did not draw one.
 *  - [Layer.EDGE]: the divider. A band whose bottom edge is at `expansion * height`. The band grows from nothing to its full
 *    thickness while it wipes down, is drawn as live liquid glass (refraction, reflection and rim from the global style), and
 *    rests at the bottom of the notification list while the shade is open, and wipes back out on close.
 */
@SuppressLint("ViewConstructor")
internal class ShadeEdgeView(context: Context, private val layer: Layer) : View(context) {

    enum class Layer { DIM, EDGE }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val radii = FloatArray(8)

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
        if (!wipe || progress >= 1f || ShadeEdgeGlass.closingNow) {
            // Fully open: one dim over the whole window, so nothing stays brighter below the last notification row.
            canvas.drawColor(ShadeEdgeGlass.dimColor(amount))
            return
        }
        val edge = ShadeEdgeGlass.dividerBottom(height, density)
        if (edge <= 0f) return
        canvas.save()
        canvas.clipPath(ShadeEdgeGlass.wipeClip(this, edge))
        canvas.drawColor(ShadeEdgeGlass.dimColor(amount))
        canvas.restore()
        // Below the divider the background darkens as the divider goes down, so the wipe edge reads as a boundary while
        // the shade is dragged open and is gone (nothing left outside) once the shade is fully open.
        val outside = amount * progress
        if (outside <= 0f) return
        canvas.save()
        canvas.clipPath(ShadeEdgeGlass.outsideClip(this, edge))
        canvas.clipRect(0f, 0f, width.toFloat(), ShadeEdgeGlass.navTop(this))
        canvas.drawColor(ShadeEdgeGlass.dimColor(outside))
        canvas.restore()
    }

    private fun drawEdge(canvas: Canvas) {
        if (!GlassConfig.shadeEdgeActive || !ShadeEdgeGlass.expansionSeen) return
        val progress = ShadeEdgeGlass.progress
        if (progress <= 0f || progress >= 1f || width <= 0 || height <= 0) return

        val top = ShadeEdgeGlass.wipeEdge(height)
        if (top <= 0f) return
        // Solid divider band. Its bottom edge is the outline the blur, the content and the screen capture all end on.
        val thickness = BASE_DP * density * GlassConfig.shadeEdgeSize
        val bottom = min(height.toFloat(), top + thickness)
        val bandHeight = bottom - top
        if (bandHeight < MIN_BAND_DP * density) return

        // The window blur covers the whole shade window and cannot be clipped by a view. The screen behind the shade is
        // painted back outside the divider's own shape: its rounded bottom edge. The blur and the content above it end on the
        // same outline as the divider, instead of on a flat line.
        // Not while closing: the content stays as it is and the shade just goes.
        if (!ShadeEdgeGlass.closingNow && ShadeEdgeGlass.drawBackdropBelow(this, canvas, bottom) && GlassConfig.shadeDimActive) {
            // The patch covers the dim the DIM layer draws outside the divider, so that dim is repeated on top of it.
            val outside = GlassConfig.shadeDim * progress
            if (outside > 0f) {
                canvas.save()
                canvas.clipPath(ShadeEdgeGlass.outsideClip(this, bottom))
                canvas.clipRect(0f, 0f, width.toFloat(), ShadeEdgeGlass.navTop(this))
                canvas.drawColor(ShadeEdgeGlass.dimColor(outside))
                canvas.restore()
            }
        }

        // Top corners square and flush with the cut, bottom corners round.
        val round = min(bandHeight, thickness) / 2f
        radii.fill(0f)
        for (index in 4..7) radii[index] = round

        val layer = canvas.saveLayer(0f, top, width.toFloat(), bottom, null)
        var drawn = false
        if (GlassConfig.glassAvailable) {
            ComposeLiquidGlass.ensureExcluded(rootView)
            val surface = GlassConfig.surface(PrefKeys.SHADE_EDGE)
            drawn = ComposeLiquidGlass.drawView(
                this,
                canvas,
                0f,
                top,
                width.toFloat(),
                bandHeight,
                radii,
                // The band takes the same blur as the window above it, so the divider reads as part of the blurred area.
                ShadeEdgeGlass.windowBlurPx,
                GLASS_TINT,
                surface.style,
                alpha = 1f,
                key = EDGE_KEY,
                openSmallEdges = true
            )
        }
        if (!drawn) drawFallback(canvas, top, bottom, 1f)
        fadeTop(canvas, top, bottom)
        canvas.restoreToCount(layer)
    }

    // Plain lip for when live glass is switched off or has no backdrop frame yet: soft white gradient and a thin rim.
    private fun drawFallback(canvas: Canvas, top: Float, bottom: Float, fade: Float) {
        paint.shader = LinearGradient(0f, top, 0f, bottom, FALLBACK_TOP, FALLBACK_BOTTOM, Shader.TileMode.CLAMP)
        paint.alpha = (OPAQUE * fade).roundToInt().coerceIn(0, OPAQUE)
        canvas.drawRect(0f, top, width.toFloat(), bottom, paint)
        paint.shader = null
        paint.color = Color.argb((RIM_ALPHA * fade).roundToInt().coerceIn(0, OPAQUE), 255, 255, 255)
        canvas.drawRect(0f, bottom - RIM_DP * density, width.toFloat(), bottom, paint)
    }

    // Destination-in mask: the top of the band goes from transparent to solid over FADE_SHARE of its height (capped at
    // FADE_DP), so the divider melts into the content above it instead of ending on a hard line.
    private fun fadeTop(canvas: Canvas, top: Float, bottom: Float) {
        val fadeHeight = min((bottom - top) * FADE_SHARE, FADE_DP * density)
        if (fadeHeight <= 0f) return
        paint.reset()
        paint.isAntiAlias = true
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        paint.shader = LinearGradient(
            0f, top, 0f, top + fadeHeight,
            intArrayOf(0x00000000, 0xFF000000.toInt()), null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, top, width.toFloat(), bottom, paint)
        paint.reset()
    }

    private companion object {
        const val OPAQUE = 255
        const val BASE_DP = DIVIDER_BASE_DP
        const val MIN_BAND_DP = 3f
        const val RIM_DP = 1.5f
        const val RIM_ALPHA = 120
        const val FADE_SHARE = 0.55f
        const val FADE_DP = 30f
        const val EDGE_KEY = 7
        // Keeps the lens sharp: the divider should refract what is behind it, not smear it.
        const val BLUR_SCALE = 0.35f
        val GLASS_TINT = Color.argb(28, 255, 255, 255)
        const val FALLBACK_TOP = 0x00FFFFFF
        const val FALLBACK_BOTTOM = 0x3DFFFFFF
    }
}
