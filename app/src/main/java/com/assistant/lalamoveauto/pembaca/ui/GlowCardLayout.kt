package com.assistant.lalamoveauto.pembaca.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.widget.LinearLayout

/**
 * Kartu gelap (#131A2A, garis tepi #26324D) dengan kilau cahaya cyan–oranye yang
 * berputar perlahan mengelilingi bingkai kartu.
 */
class GlowCardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    companion object {
        private var instanceCounter = 0
    }

    private val density = resources.displayMetrics.density
    private val cornerRadius = 20f * density
    private val strokeWidth = 1f * density
    private val shimmerWidth = 1.6f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@GlowCardLayout.strokeWidth
        color = Color.rgb(0x26, 0x32, 0x4D)
    }
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = shimmerWidth
    }

    private val cardRect = RectF()
    private val shimmerMatrix = Matrix()
    private var shimmerShader: SweepGradient? = null
    private val phaseDegrees: Float = ((instanceCounter++ * 97) % 360).toFloat()

    init {
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isInEditMode) GlowClock.register(this)
    }

    override fun onDetachedFromWindow() {
        GlowClock.unregister(this)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val inset = shimmerWidth / 2f
        cardRect.set(inset, inset, w - inset, h - inset)

        fillPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat(),
            Color.rgb(0x17, 0x20, 0x36),
            Color.rgb(0x13, 0x1A, 0x2A),
            Shader.TileMode.CLAMP
        )

        val shader = SweepGradient(
            w / 2f,
            h / 2f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(210, 0x00, 0xE5, 0xFF),
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                Color.argb(190, 0xF9, 0x73, 0x16),
                Color.TRANSPARENT,
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.07f, 0.17f, 0.50f, 0.57f, 0.67f, 1f)
        )
        shimmerShader = shader
        shimmerPaint.shader = shader
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, fillPaint)
        canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, strokePaint)

        val shader = shimmerShader
        if (shader != null) {
            val angle = ((GlowClock.timeSeconds * 22.0 + phaseDegrees) % 360.0).toFloat()
            shimmerMatrix.setRotate(angle, width / 2f, height / 2f)
            shader.setLocalMatrix(shimmerMatrix)
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, shimmerPaint)
        }
        super.onDraw(canvas)
    }
}
