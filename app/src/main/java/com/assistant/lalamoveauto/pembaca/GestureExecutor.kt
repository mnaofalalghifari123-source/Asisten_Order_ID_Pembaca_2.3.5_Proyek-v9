package com.assistant.lalamoveauto.pembaca

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect

object GestureExecutor {

    /**
     * Menekan / menggeser tombol terima order.
     * Urutan: shell Shizuku (UserService IPC ATAU Direct Shell, mana pun yang aktif) → gestur aksesibilitas.
     * Dipanggil dari thread latar layanan aksesibilitas (bukan main thread).
     */
    fun performAcceptAction(
        service: AccessibilityService,
        rect: Rect,
        useSwipe: Boolean
    ): Boolean {
        val shell = ShizukuBridge.shell
        val centerY = rect.centerY()

        val startX = if (useSwipe) (rect.left + (rect.width() * 0.16f)).toInt() else rect.centerX()
        val endX = if (useSwipe) (rect.right - (rect.width() * 0.12f)).toInt() else rect.centerX()

        if (shell != null) {
            val shellSuccess = try {
                if (useSwipe && endX > startX + 30) {
                    shell.performSwipe(startX, centerY, endX, centerY, 260)
                } else {
                    shell.performTap(rect.centerX(), centerY)
                }
            } catch (_: Throwable) {
                false
            }
            if (shellSuccess) return true
        }

        val path = Path().apply {
            moveTo(startX.toFloat(), centerY.toFloat())
            if (useSwipe && endX > startX + 30) {
                lineTo(endX.toFloat(), centerY.toFloat())
            }
        }
        val duration = if (useSwipe) 260L else 60L
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }
}
