package com.assistant.lalamoveauto.pembaca

import android.graphics.Rect

object PaymentClassifier {

    // Pencocokan per kata utuh: "dana" tidak lagi cocok dengan "Danau Sunter",
    // "ovo" tidak cocok dengan "Novotel", dll. (substring di v5 menyebabkan salah klasifikasi).
    private val nonCashRegex = Regex(
        """(?<!\p{L})(?:non-tunai|non tunai|nontunai|e-wallet|ewallet|wallet|dompet|saldo|qris|gopay|ovo|dana|korporat|corporate|akun bisnis)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )

    private val cashRegex = Regex(
        """(?<!\p{L})(?:bayar tunai|uang tunai|tunai|cash|cod)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )

    /** true = Tunai, false = Non-Tunai, null = tidak terbaca dari teks. */
    fun classifyFromText(lowerFullText: String): Boolean? {
        return when {
            nonCashRegex.containsMatchIn(lowerFullText) -> false
            cashRegex.containsMatchIn(lowerFullText) -> true
            else -> null
        }
    }

    /**
     * Deteksi warna ikon pembayaran lewat screencap Shizuku (mahal; panggil hanya bila perlu).
     * Bekerja pada mode UserService IPC maupun Direct Shell.
     */
    fun classifyFromColor(cardBounds: Rect?, shell: ShizukuShell?): Boolean? {
        if (shell == null || cardBounds == null) return null
        val colorHint = try {
            shell.detectPaymentColorHint(
                cardBounds.left,
                (cardBounds.top - 40).coerceAtLeast(0),
                cardBounds.right + 120,
                cardBounds.bottom + 80
            )
        } catch (_: Throwable) {
            0
        }
        return when (colorHint) {
            1 -> true
            2 -> false
            else -> null
        }
    }

    fun classify(
        lowerFullText: String,
        cardBounds: Rect?,
        shell: ShizukuShell?
    ): Boolean? {
        return classifyFromText(lowerFullText) ?: classifyFromColor(cardBounds, shell)
    }

    fun matches(isCash: Boolean?, filter: PaymentFilter): Boolean {
        return when (filter) {
            PaymentFilter.ALL -> true
            PaymentFilter.CASH_ONLY -> isCash == true
            PaymentFilter.NON_CASH_ONLY -> isCash == false
        }
    }
}
