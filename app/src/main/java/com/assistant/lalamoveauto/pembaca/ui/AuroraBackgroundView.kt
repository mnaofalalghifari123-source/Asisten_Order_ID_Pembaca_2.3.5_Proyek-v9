package com.assistant.lalamoveauto.pembaca.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Latar belakang gelap premium: tiga cahaya aurora (oranye, cyan, indigo) yang bergerak pelan
 * + partikel halus yang naik perlahan. Digambar dengan GPU (shader dibuat sekali, tanpa alokasi per frame).
 */
class AuroraBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Blob(
        val color: Int,
        val radiusFactor: Float,
        val baseX: Float,
        val baseY: Float,
        val ampX: Float,
        val ampY: Float,
        val speed: Double,
        val phase: Double
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var radius = 0f
    }

    private val baseColor = Color.rgb(0x0B, 0x0F, 0x19)
    private val particleCyan = Color.rgb(0x00, 0xE5, 0xFF)
    private val particleOrange = Color.rgb(0xF9, 0x73, 0x16)
    private val density = resources.displayMetrics.density

    private val blobs = listOf(
        Blob(Color.argb(78, 0xF9, 0x73, 0x16), 0.62f, 0.12f, 0.10f, 0.16f, 0.07f, 0.045, 0.0),
        Blob(Color.argb(64, 0x00, 0xE5, 0xFF), 0.58f, 0.92f, 0.38f, 0.12f, 0.10f, 0.035, 1.7),
        Blob(Color.argb(52, 0x63, 0x66, 0xF1), 0.70f, 0.30f, 0.92f, 0.18f, 0.06f, 0.028, 3.1)
    )

    private val particleCount = 34
    private val particleX = FloatArray(particleCount)
    private val particleY = FloatArray(particleCount)
    private val particleRadius = FloatArray(particleCount)
    private val particleSpeed = FloatArray(particleCount)
    private val particlePhase = FloatArray(particleCount)
    private val particleIsCyan = BooleanArray(particleCount)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val vignettePaint = Paint()

    init {
        val random = Random(23L)
        for (i in 0 until particleCount) {
            particleX[i] = random.nextFloat()
            particleY[i] = random.nextFloat()
            particleRadius[i] = (0.7f + random.nextFloat() * 1.5f) * density
            particleSpeed[i] = 0.004f + random.nextFloat() * 0.010f
            particlePhase[i] = random.nextFloat() * (2f * PI.toFloat())
            particleIsCyan[i] = random.nextFloat() < 0.55f
        }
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
        val base = maxOf(w, h).toFloat()
        for (blob in blobs) {
            blob.radius = base * blob.radiusFactor
            val midColor = Color.argb(
                Color.alpha(blob.color) / 3,
                Color.red(blob.color),
                Color.green(blob.color),
                Color.blue(blob.color)
            )
            blob.paint.shader = RadialGradient(
                0f,
                0f,
                blob.radius,
                intArrayOf(blob.color, midColor, Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        vignettePaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat(),
            intArrayOf(Color.argb(40, 0, 0, 0), Color.TRANSPARENT, Color.argb(110, 0, 0, 0)),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(baseColor)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val t = GlowClock.timeSeconds
        val twoPi = 2.0 * PI

        for (blob in blobs) {
            val cx = w * (blob.baseX + blob.ampX * sin(t * blob.speed * twoPi + blob.phase).toFloat())
            val cy = h * (blob.baseY + blob.ampY * cos(t * blob.speed * twoPi * 0.8 + blob.phase).toFloat())
            canvas.save()
            canvas.translate(cx, cy)
            canvas.drawCircle(0f, 0f, blob.radius, blob.paint)
            canvas.restore()
        }

        for (i in 0 until particleCount) {
            val travelled = (t * particleSpeed[i]) % 1.0
            var yFraction = particleY[i] - travelled.toFloat()
            if (yFraction < 0f) yFraction += 1f
            val x = (particleX[i] + 0.012f * sin(t * 0.5 + particlePhase[i]).toFloat()) * w
            val y = yFraction * h
            val twinkle = 0.30f + 0.70f * (0.5f + 0.5f * sin(t * 1.3 + particlePhase[i]).toFloat())
            particlePaint.color = if (particleIsCyan[i]) particleCyan else particleOrange
            particlePaint.alpha = (twinkle * 150f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, particleRadius[i], particlePaint)
        }

        canvas.drawRect(0f, 0f, w, h, vignettePaint)
    }
}
