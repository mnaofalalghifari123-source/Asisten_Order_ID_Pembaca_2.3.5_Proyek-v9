package com.assistant.lalamoveauto.pembaca.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Titik status dengan cincin "denyut" (glow) yang membesar & memudar.
 * ACTIVE = hijau berdenyut, WARNING = kuning berdenyut cepat, ERROR = merah, INACTIVE = abu-abu diam.
 */
class PulseDotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Status { ACTIVE, WARNING, ERROR, INACTIVE }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val defaultSizePx = (14f * resources.displayMetrics.density).toInt()
    private var registered = false

    var status: Status = Status.INACTIVE
        set(value) {
            if (field == value) return
            field = value
            updateRegistration()
            invalidate()
        }

    private fun colorFor(value: Status): Int = when (value) {
        Status.ACTIVE -> Color.rgb(0x22, 0xC5, 0x5E)
        Status.WARNING -> Color.rgb(0xF5, 0x9E, 0x0B)
        Status.ERROR -> Color.rgb(0xF8, 0x71, 0x71)
        Status.INACTIVE -> Color.rgb(0x64, 0x74, 0x8B)
    }

    private fun isPulsing(): Boolean = status == Status.ACTIVE || status == Status.WARNING

    private fun updateRegistration() {
        val shouldRegister = isAttachedToWindow && isPulsing() && !isInEditMode
        if (shouldRegister && !registered) {
            GlowClock.register(this)
            registered = true
        } else if (!shouldRegister && registered) {
            GlowClock.unregister(this)
            registered = false
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateRegistration()
    }

    override fun onDetachedFromWindow() {
        if (registered) {
            GlowClock.unregister(this)
            registered = false
        }
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(defaultSizePx, widthMeasureSpec)
        val h = resolveSize(defaultSizePx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = min(width, height) / 2f
        val dotRadius = maxRadius * 0.46f
        val color = colorFor(status)

        if (isPulsing()) {
            val period = if (status == Status.ACTIVE) 1.8 else 1.1
            val progress = ((GlowClock.timeSeconds % period) / period).toFloat()
            ringPaint.color = color
            ringPaint.alpha = ((1f - progress) * 140f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, dotRadius + (maxRadius - dotRadius) * progress, ringPaint)
        }

        dotPaint.color = color
        canvas.drawCircle(cx, cy, dotRadius, dotPaint)
    }
}
