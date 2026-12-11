package com.assistant.lalamoveauto.pembaca.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.widget.Button
import androidx.appcompat.widget.AppCompatTextView
import com.assistant.lalamoveauto.pembaca.R
import kotlin.math.PI
import kotlin.math.sin

/**
 * Tombol utama dengan isian gradien, glow yang berdenyut halus, dan kilau yang menyapu pelan.
 * Atribut XML: app:glowVariant="orange" (default, tombol Lalamove) atau "cyan" (tombol simpan).
 * Teks selalu putih terang dengan bayangan tipis agar kontras tinggi.
 */
class GlowButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val glowInset = 9f * density
    private val cornerRadius = 18f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 0, 0, 0) }

    private val bodyRect = RectF()
    private val glowRect = RectF()
    private val shineMatrix = Matrix()
    private var shineShader: LinearGradient? = null

    private val fillColors: IntArray
    private val borderColor: Int
    private val glowColor: Int

    init {
        var variant = 0
        if (attrs != null) {
            val typed = context.obtainStyledAttributes(attrs, R.styleable.GlowButton)
            try {
                variant = typed.getInt(R.styleable.GlowButton_glowVariant, 0)
            } finally {
                typed.recycle()
            }
        }
        if (variant == 1) {
            // Cyan: permukaan gelap dengan bingkai cyan menyala (teks putih).
            fillColors = intArrayOf(Color.rgb(0x0E, 0x2A, 0x3F), Color.rgb(0x0F, 0x1F, 0x33), Color.rgb(0x13, 0x1A, 0x2A))
            borderColor = Color.rgb(0x00, 0xE5, 0xFF)
            glowColor = Color.rgb(0x00, 0xE5, 0xFF)
        } else {
            // Oranye: gradien oranye-emas yang cukup gelap agar teks putih tetap kontras.
            fillColors = intArrayOf(Color.rgb(0xF9, 0x73, 0x16), Color.rgb(0xEA, 0x58, 0x0C), Color.rgb(0xC2, 0x41, 0x0C))
            borderColor = Color.rgb(0xFD, 0xBA, 0x74)
            glowColor = Color.rgb(0xF9, 0x73, 0x16)
        }
        borderPaint.color = borderColor
        isClickable = true
        isFocusable = true
        setShadowLayer(4f * density, 0f, 1f * density, Color.argb(110, 0, 0, 0))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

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
        bodyRect.set(glowInset, glowInset, w - glowInset, h - glowInset)
        fillPaint.shader = LinearGradient(
            bodyRect.left,
            0f,
            bodyRect.right,
            0f,
            fillColors,
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        val bandWidth = bodyRect.width() * 0.35f
        val shader = LinearGradient(
            0f,
            0f,
            bandWidth,
            0f,
            intArrayOf(Color.TRANSPARENT, Color.argb(70, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        shineShader = shader
        shinePaint.shader = shader
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val t = GlowClock.timeSeconds
        val pulse = 0.55f + 0.45f * (0.5f + 0.5f * sin(t * 2.0 * PI / 2.6).toFloat())

        // Glow lembut: beberapa lapis garis transparan di luar badan tombol.
        for (layer in 1..4) {
            val spread = layer * 2.1f * density
            glowRect.set(
                bodyRect.left - spread / 2f,
                bodyRect.top - spread / 2f,
                bodyRect.right + spread / 2f,
                bodyRect.bottom + spread / 2f
            )
            glowPaint.strokeWidth = spread
            glowPaint.color = glowColor
            glowPaint.alpha = (pulse * (70 - layer * 14)).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(glowRect, cornerRadius + spread / 2f, cornerRadius + spread / 2f, glowPaint)
        }

        canvas.drawRoundRect(bodyRect, cornerRadius, cornerRadius, fillPaint)

        // Kilau yang menyapu dari kiri ke kanan tiap ±3,6 detik.
        val shader = shineShader
        if (shader != null && bodyRect.width() > 0f) {
            val cycle = ((t % 3.6) / 3.6).toFloat()
            val travel = bodyRect.width() * 1.7f
            shineMatrix.setTranslate(bodyRect.left - bodyRect.width() * 0.35f + travel * cycle, 0f)
            shader.setLocalMatrix(shineMatrix)
            canvas.drawRoundRect(bodyRect, cornerRadius, cornerRadius, shinePaint)
        }

        borderPaint.alpha = (150 + 105 * pulse).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(bodyRect, cornerRadius, cornerRadius, borderPaint)

        if (isPressed) {
            canvas.drawRoundRect(bodyRect, cornerRadius, cornerRadius, pressedPaint)
        }

        super.onDraw(canvas)
    }
}
