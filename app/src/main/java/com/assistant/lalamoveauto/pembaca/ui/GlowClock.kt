package com.assistant.lalamoveauto.pembaca.ui

import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.View

/**
 * Satu jam animasi bersama (±30 fps) untuk semua efek latar & glow.
 * - Hanya berjalan bila ada view terdaftar dan Activity sedang terlihat (lihat [setPaused]).
 * - Otomatis diam bila pengguna mematikan animasi di Opsi Pengembang / Aksesibilitas.
 */
object GlowClock : Choreographer.FrameCallback {

    private const val FRAME_INTERVAL_NANOS = 33_000_000L

    private val views = LinkedHashSet<View>()
    private var running = false
    private var paused = false
    private var originNanos = 0L
    private var lastDispatchNanos = 0L

    /** Detik sejak animasi pertama kali berjalan. */
    @Volatile
    var timeSeconds: Double = 0.0
        private set

    fun animationsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    fun register(view: View) {
        views.add(view)
        ensureRunning()
    }

    fun unregister(view: View) {
        views.remove(view)
        if (views.isEmpty()) stopLoop()
    }

    fun setPaused(value: Boolean) {
        paused = value
        if (value) stopLoop() else ensureRunning()
    }

    private fun ensureRunning() {
        if (running || paused || views.isEmpty() || !animationsEnabled()) return
        running = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopLoop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        if (originNanos == 0L) originNanos = frameTimeNanos
        if (frameTimeNanos - lastDispatchNanos >= FRAME_INTERVAL_NANOS) {
            lastDispatchNanos = frameTimeNanos
            timeSeconds = (frameTimeNanos - originNanos) / 1_000_000_000.0
            for (view in views) {
                view.invalidate()
            }
        }
        if (running) {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
}
