package com.assistant.lalamoveauto.pembaca

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Penilaian warna ikon pembayaran dari screenshot.
 * Dipakai bersama oleh proses UserService (ShizukuReaderService) dan mode Direct Shell (di proses aplikasi).
 *
 * @return 1 = indikasi Tunai (hijau), 2 = indikasi Non-Tunai (oranye/biru), 0 = tidak jelas.
 */
object PaymentColorScorer {

    fun score(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        if (bitmap.width <= 1 || bitmap.height <= 1) return 0

        val safeLeft = left.coerceIn(0, bitmap.width - 1)
        val safeTop = top.coerceIn(0, bitmap.height - 1)
        val safeRight = right.coerceIn(safeLeft + 1, bitmap.width)
        val safeBottom = bottom.coerceIn(safeTop + 1, bitmap.height)

        var greenScore = 0
        var nonCashScore = 0
        val stepX = ((safeRight - safeLeft) / 16).coerceAtLeast(1)
        val stepY = ((safeBottom - safeTop) / 16).coerceAtLeast(1)

        var x = safeLeft
        while (x < safeRight) {
            var y = safeTop
            while (y < safeBottom) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                if (g > r + 35 && g > b + 25) {
                    greenScore++
                } else if ((r > 200 && g in 90..185 && b < 90) || (b > r + 35 && b > g + 15)) {
                    nonCashScore++
                }
                y += stepY
            }
            x += stepX
        }

        return when {
            greenScore > nonCashScore && greenScore >= 4 -> 1
            nonCashScore > greenScore && nonCashScore >= 4 -> 2
            else -> 0
        }
    }
}
