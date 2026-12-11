package com.assistant.lalamoveauto.pembaca

import android.graphics.Rect
import java.util.Locale

enum class PaymentFilter(val code: Int, val label: String) {
    ALL(0, "Semua Metode"),
    CASH_ONLY(1, "Hanya Tunai"),
    NON_CASH_ONLY(2, "Hanya Non-Tunai");

    companion object {
        fun fromCode(code: Int): PaymentFilter =
            entries.firstOrNull { it.code == code } ?: ALL
    }
}

enum class ServiceTierFilter(val code: Int, val label: String) {
    ALL(0, "Semua Layanan"),
    PRIORITY(1, "Prioritas"),
    REGULAR(2, "Regular"),
    POOLING(3, "Pooling");

    companion object {
        fun fromCode(code: Int): ServiceTierFilter =
            entries.firstOrNull { it.code == code } ?: ALL
    }
}

enum class VehicleFilter(val code: Int, val label: String) {
    ALL(0, "Semua Armada"),
    MOTOR(1, "Motor"),
    MOBIL(2, "Mobil"),
    VAN(3, "Van"),
    PICKUP(4, "Pickup");

    companion object {
        fun fromCode(code: Int): VehicleFilter =
            entries.firstOrNull { it.code == code } ?: ALL
    }
}

enum class DetectedServiceTier {
    PRIORITY,
    REGULAR,
    POOLING
}

enum class DetectedVehicleType {
    MOTOR,
    MOBIL,
    VAN,
    PICKUP,
    UNKNOWN
}

data class OrderRules(
    val enabled: Boolean = false,
    val minFareRupiah: Int = 15000,
    val maxPickupDistanceKm: Float = 5.0f,
    val minDeliveryDistanceKm: Float = 1.0f,
    val maxDeliveryDistanceKm: Float = 40.0f,
    val paymentFilter: PaymentFilter = PaymentFilter.ALL,
    val serviceTierFilter: ServiceTierFilter = ServiceTierFilter.ALL,
    val vehicleFilter: VehicleFilter = VehicleFilter.ALL,
    val useSwipeGesture: Boolean = true,
    val floatingOverlayEnabled: Boolean = false,
    val cooldownMs: Long = 2200L,
    /** Saklar "Aktifkan Filter Orderan Searah". */
    val searahEnabled: Boolean = false,
    /** Kata kunci wilayah/kecamatan/kota tujuan searah (sudah dirapikan, tanpa duplikat). */
    val searahKeywords: List<String> = emptyList()
) {
    /**
     * Filter searah hanya benar-benar diterapkan bila saklar aktif DAN daftar kata kunci tidak kosong.
     */
    val isSearahActive: Boolean
        get() = searahEnabled && searahKeywords.isNotEmpty()
}

data class ParsedOrder(
    val fareRupiah: Int,
    val pickupDistanceKm: Float,
    val deliveryDistanceKm: Float,
    val isCash: Boolean?,
    val serviceTier: DetectedServiceTier,
    val vehicleType: DetectedVehicleType,
    val actionRect: Rect?,
    val summary: String,
    /** Teks alamat/lokasi TUJUAN yang terbaca dari kartu order (bisa lebih dari satu untuk multi-stop). */
    val destinationTexts: List<String> = emptyList(),
    /** Cara tujuan ditemukan: resource-id, label, urutan-id, urutan-alamat, hanya-1-alamat, tidak-terbaca. */
    val destinationSource: String = "",
    /**
     * v9. true = [actionRect] adalah tombol/slider terima (Ambil/Terima/Geser) → tap atau swipe sesuai
     * pengaturan. false = OCR tidak menemukan teks tombol, [actionRect] = tengah kartu order → hanya TAP
     * (membuka detail order), tidak pernah swipe.
     */
    val actionIsAcceptControl: Boolean = true
)

/**
 * Hasil evaluasi satu layar Lalamove Driver.
 */
sealed class OrderEvaluation {
    /**
     * Tidak ada kartu order yang bisa diproses. [readableTexts] = jumlah teks/baris yang berhasil dibaca.
     * [reason] = penjelasan singkat untuk log diagnostik (v9).
     * [fareSeen] = ada teks tarif "Rp" di layar; dipakai untuk memutuskan perlu tidaknya jalur OCR (v9).
     */
    class NoOrderVisible(
        val readableTexts: Int,
        val reason: String = "",
        val fareSeen: Boolean = false
    ) : OrderEvaluation()

    /** Order terbaca tetapi tidak lolos filter. */
    class Rejected(val order: ParsedOrder, val reason: String) : OrderEvaluation()

    /** Order terbaca dan lolos semua filter. */
    class Matched(val order: ParsedOrder) : OrderEvaluation()
}

/**
 * Pengurai kata kunci Orderan Searah.
 * Contoh input: "Bekasi, Pondok Gede, Cikarang, Cawang"
 */
object SearahKeywords {
    const val MAX_KEYWORDS = 60

    private val separatorRegex = Regex("""[,;|\n\r]+""")
    private val whitespaceRegex = Regex("""\s+""")

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (part in raw.split(separatorRegex)) {
            val cleaned = part.trim().replace(whitespaceRegex, " ")
            if (cleaned.length < 2) continue
            if (seen.add(cleaned.lowercase(Locale.ROOT))) {
                result.add(cleaned)
            }
            if (result.size >= MAX_KEYWORDS) break
        }
        return result
    }

    fun format(keywords: List<String>): String = keywords.joinToString(", ")
}
