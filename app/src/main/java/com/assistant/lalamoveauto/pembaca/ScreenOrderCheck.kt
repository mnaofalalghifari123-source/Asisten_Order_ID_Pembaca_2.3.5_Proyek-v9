package com.assistant.lalamoveauto.pembaca

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v9: ringkasan satu kali analisis OCR (ML Kit) atas screenshot Shizuku.
 * Dipakai untuk keputusan ambil order sekaligus log diagnostik di UI.
 */
class OcrReport(
    val evaluation: OrderEvaluation,
    val blockCount: Int,
    val lineCount: Int,
    val cardCount: Int,
    val ocrMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val darkRatio: Float,
    val note: String,
    val textDump: String
) {
    /** Screenshot hampir seluruhnya hitam dan nyaris tanpa teks: indikasi kuat FLAG_SECURE. */
    val looksSecureBlack: Boolean
        get() = darkRatio >= 0.9f && lineCount <= 3

    fun statsLabel(): String = buildString {
        append(blockCount).append(" blok / ").append(lineCount).append(" baris • ")
        append(cardCount).append(" kartu • OCR ").append(ocrMs).append(" ms • ")
        append(imageWidth).append('×').append(imageHeight)
        if (looksSecureBlack) append(" • LAYAR HITAM")
    }
}

/** Satu baris teks hasil OCR beserta posisinya (koordinat piksel screenshot asli). */
internal class OcrLine(val text: String, val box: Rect, val block: Int) {
    val lower: String = text.lowercase(Locale.ROOT)

    /** Teks yang sudah dirapikan khusus untuk membaca angka (tarif & jarak). */
    val norm: String = ScreenOrderCheck.normalizeOcrText(text)

    /** Nilai rupiah terbesar di baris ini, atau null bila tidak ada teks "Rp". */
    val fare: Int? = ScreenOrderCheck.fareIn(norm)
}

/** Sekelompok baris OCR yang dianggap satu kartu order. */
internal class OcrCard(
    val lines: List<OcrLine>,
    /** Baris tarif utama kartu ini (null bila tidak ada tarif di layar). */
    val anchor: OcrLine?,
    /** Bagian atas kartu kemungkinan terpotong tepi atas layar. */
    val cutTop: Boolean,
    /** Bagian bawah kartu kemungkinan terpotong tepi bawah layar. */
    val cutBottom: Boolean
)

/** Hasil analisis baris OCR (bagian tanpa ML Kit, dipisah agar mudah diuji). */
internal class OcrAnalysis(
    val evaluation: OrderEvaluation,
    val cards: List<OcrCard>,
    val statuses: List<String>,
    val lineHeight: Int
)

/** Pemetaan koordinat piksel screenshot ↔ koordinat layar yang dipakai `input tap` / `input swipe`. */
internal class ScreenMapping private constructor(
    val scaleX: Float,
    val scaleY: Float,
    val valid: Boolean,
    val note: String
) {
    fun toScreen(rect: Rect): Rect = Rect(
        (rect.left * scaleX).roundToInt(),
        (rect.top * scaleY).roundToInt(),
        (rect.right * scaleX).roundToInt(),
        (rect.bottom * scaleY).roundToInt()
    )

    fun toBitmap(rect: Rect): Rect = Rect(
        (rect.left / scaleX).roundToInt(),
        (rect.top / scaleY).roundToInt(),
        (rect.right / scaleX).roundToInt(),
        (rect.bottom / scaleY).roundToInt()
    )

    companion object {
        val IDENTITY = ScreenMapping(1f, 1f, true, "")

        /** [screenWidth]/[screenHeight] = ukuran layar nyata (0 = tidak diketahui → anggap 1:1). */
        fun create(bitmapWidth: Int, bitmapHeight: Int, screenWidth: Int, screenHeight: Int): ScreenMapping {
            if (screenWidth <= 0 || screenHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return IDENTITY
            val scaleX = screenWidth.toFloat() / bitmapWidth
            val scaleY = screenHeight.toFloat() / bitmapHeight
            // Selisih kecil (mis. pembulatan ukuran display) diperlakukan 1:1.
            if (abs(scaleX - 1f) < 0.04f && abs(scaleY - 1f) < 0.04f) return IDENTITY
            if (abs(scaleX - scaleY) > 0.06f * max(scaleX, scaleY)) {
                return ScreenMapping(
                    1f,
                    1f,
                    false,
                    "ukuran/orientasi screenshot ${bitmapWidth}×$bitmapHeight ≠ layar ${screenWidth}×$screenHeight"
                )
            }
            return ScreenMapping(scaleX, scaleY, true, "")
        }
    }
}

/**
 * Membaca layar Lalamove Driver (via AccessibilityNodeInfo, XML uiautomator dari Shizuku, atau v9: OCR
 * ML Kit atas screenshot Shizuku), mengurai kartu order, lalu mencocokkannya dengan filter pengguna,
 * termasuk filter Orderan Searah.
 */
object ScreenOrderCheck {

    private const val MAX_NODES = 2500
    private const val MAX_DEPTH = 80

    // ---------------------------------------------------------------------------------------------
    // Konstanta OCR (v9)
    // ---------------------------------------------------------------------------------------------

    /** Batas tunggu Tasks.await untuk satu kali OCR. */
    private const val OCR_TIMEOUT_MS = 2500L

    /** Screenshot lebih lebar dari ini diperkecil dulu agar OCR cepat (teks UI tetap ≥ 16 px). */
    private const val OCR_MAX_INPUT_WIDTH = 1080

    /** Baris yang seluruhnya berada di area status bar (atas layar) diabaikan. */
    private const val STATUS_BAR_FRACTION = 0.035f

    /** Batas bawah konten (di atas navigation bar) untuk deteksi kartu terpotong. */
    private const val CONTENT_BOTTOM_FRACTION = 0.965f

    /** Margin tambahan di sekitar pill floating widget yang ikut terekam di screenshot. */
    private const val EXCLUDE_MARGIN_PX = 8

    private const val DARK_FRAME_RATIO = 0.9f
    private const val DARK_CHANNEL_MAX = 20
    private const val DARK_SAMPLE_ROWS = 48
    private const val DARK_SAMPLE_COLS = 24
    private const val MAX_DUMP_LINES = 90

    // ---------------------------------------------------------------------------------------------
    // Regex (semua memakai raw string)
    // ---------------------------------------------------------------------------------------------

    private val rupiahRegex = Regex("""(?:rp\.?\s*)([0-9]{1,3}(?:[.,][0-9]{3})+|[0-9]{4,7})""", RegexOption.IGNORE_CASE)
    private val kmRegex = Regex("""([0-9]+(?:[.,][0-9]+)?)\s*km""", RegexOption.IGNORE_CASE)
    private val meterRegex = Regex("""([0-9]+)\s*m(?![a-z])""", RegexOption.IGNORE_CASE)
    private val boundsRegex = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val clockRegex = Regex("""(?<!\d)\d{1,2}:\d{2}(?!\d)""")
    private val timeWordRegex = Regex(
        """(?<!\p{L})(?:menit|mnt|jam|detik|hari ini|besok|lusa|kemarin|sekarang|segera)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )
    private val acceptBoundaryRegex = Regex(
        """(?<!\p{L})(?:ambil|terima|accept|geser)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )
    private val addressTokenRegex = Regex(
        """(?<!\p{L})(?:jl|jln|jalan|gg|gang|kec|kecamatan|kel|kelurahan|kab|kabupaten|kota|kav|kavling|blok|komplek|kompleks|komp|perum|perumahan|ruko|desa|dusun|rt|rw|no|nomor|kp|kampung|cluster|apartemen|apt|tower|gedung|graha|plaza|mall|pasar|stasiun|terminal|bandara|pelabuhan|tol)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )
    private val letterRegex = Regex("""\p{L}""")
    private val wordRegex = Regex("""\p{L}+""")
    private val whitespaceRegex = Regex("""\s+""")
    private val nonAlphaNumRegex = Regex("""[^\p{L}\p{N}]+""")

    // --- khusus OCR (v9) ---

    /** Semua Toast aplikasi ini diawali "Asisten Order" agar tidak pernah terbaca sebagai kartu order. */
    private val selfMarkerRegex = Regex("""asisten\s*order""", RegexOption.IGNORE_CASE)
    private val ocrIdrRegex = Regex("""(?<!\p{L})idr(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val ocrKmFixRegex = Regex("""(\d)\s*k\s?rn(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val ocrSeparatorSpaceRegex = Regex("""(\d)\s*([.,])\s+(\d{3})(?!\d)""")
    private val ocrNumericTokenRegex = Regex(
        """(?:(?<=[Rr][Pp])|(?<![\p{L}\d]))[0-9OoIl|]+(?:[.,][0-9OoIl|]+)*(?:(?![\p{L}\d])|(?=[Kk][Mm](?!\p{L}))|(?=[Mm](?!\p{L})))"""
    )
    private val ocrGroupedNumberRegex = Regex("""[0-9OoIl|]{1,3}(?:[.,][0-9OoIl|]{3})+""")
    private val ocrRpOnlyRegex = Regex("""^\s*(?:rp|idr)\.?\s*$""", RegexOption.IGNORE_CASE)
    private val thankYouRegex = Regex("""terima\s*kasih""", RegexOption.IGNORE_CASE)
    private val sliderRegex = Regex("""(?<!\p{L})(?:geser|slide|swipe)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val rejectControlRegex = Regex(
        """(?<!\p{L})(?:tolak|lewati|lewatkan|abaikan|skip|reject|decline|ignore)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )

    // Dipertahankan dari v5 sebagai cadangan terakhir pencarian tombol terima.
    private val acceptKeywords = listOf(
        "ambil order", "terima order", "ambil", "terima", "accept", "geser"
    )

    // ---------------------------------------------------------------------------------------------
    // Kosakata untuk deteksi alamat tujuan (Orderan Searah)
    // ---------------------------------------------------------------------------------------------

    private val destinationLabels: Set<String> = hashSetOf(
        "tujuan", "lokasi tujuan", "alamat tujuan", "titik tujuan", "tujuan akhir", "tujuan pengiriman",
        "antar", "antar ke", "lokasi antar", "alamat antar", "titik antar",
        "pengantaran", "lokasi pengantaran", "alamat pengantaran", "titik pengantaran",
        "drop off", "drop-off", "dropoff", "lokasi drop off", "titik drop off", "drop-off location",
        "alamat penerima", "lokasi penerima",
        "kirim ke", "dikirim ke", "destination", "delivery location"
    )

    private val pickupLabels: Set<String> = hashSetOf(
        "jemput", "lokasi jemput", "alamat jemput", "titik jemput",
        "penjemputan", "lokasi penjemputan", "alamat penjemputan", "titik penjemputan",
        "pengambilan", "lokasi pengambilan", "alamat pengambilan",
        "pick up", "pick-up", "pickup location", "pick-up location",
        "pengirim", "alamat pengirim", "lokasi pengirim",
        "asal", "lokasi asal", "alamat asal", "origin"
    )

    /** v9 (OCR): label diurutkan dari yang terpanjang agar "lokasi tujuan" dicek sebelum "tujuan". */
    private val leadingLabels: List<String> = (destinationLabels + pickupLabels).sortedByDescending { it.length }

    private val destinationPrefixPhrases = listOf(
        "antar ke ", "kirim ke ", "dikirim ke ", "tujuan ke ", "menuju "
    )

    private val destinationIdTokens = listOf(
        "drop", "dest", "deliver", "receiver", "recipient", "consignee", "tujuan",
        "toaddr", "to_addr", "endaddr", "end_addr", "laststop", "last_stop"
    )
    private val pickupIdTokens = listOf(
        "pick", "sender", "origin", "from", "start", "jemput", "firststop", "first_stop"
    )
    private val genericAddressIdTokens = listOf(
        "address", "addr", "alamat", "location", "lokasi", "place", "poi", "stop", "waypoint", "route"
    )

    private val nonPlaceWords: Set<String> = hashSetOf(
        "pesanan", "order", "orderan", "detail", "rincian", "rute", "lihat", "peta", "map", "navigasi",
        "biaya", "tarif", "harga", "total", "ongkos", "ongkir", "tip", "bonus", "insentif", "promo", "diskon", "poin",
        "pembayaran", "bayar", "tunai", "cash", "nontunai", "dompet", "wallet", "saldo", "qris", "korporat", "corporate",
        "layanan", "prioritas", "priority", "reguler", "regular", "pooling", "ekspres", "express", "kilat",
        "motor", "mobil", "van", "pickup", "truk", "truck", "bak", "box", "engkel", "sedan", "mpv", "armada",
        "barang", "berat", "ukuran", "dimensi", "catatan", "keterangan", "instruksi", "foto", "bukti",
        "chat", "pesan", "telepon", "hubungi", "panggil",
        "ambil", "terima", "tolak", "lewati", "geser", "accept", "batal", "batalkan", "kembali", "tutup", "lanjut", "konfirmasi",
        "segera", "sekarang", "nanti", "hari", "besok", "lusa", "jadwal", "terjadwal", "menit", "jam", "detik", "waktu", "estimasi", "jarak",
        "online", "offline", "aktif", "beranda", "riwayat", "akun", "profil", "bantuan", "pengaturan", "notifikasi",
        "halo", "selamat", "pagi", "siang", "sore", "malam",
        "jemput", "penjemputan", "antar", "pengantaran", "tujuan", "penerima", "pengirim", "lokasi", "alamat", "titik",
        "stop", "pemberhentian",
        // v9: kata satuan/keterangan jarak ("Jarak 14,2 km", "2,4 km dari Anda") bukan nama tempat.
        // Alamat berpatok km ("Jl. Raya Bogor Km 29") tetap lolos lewat token alamat "jl".
        "km", "meter", "dari", "anda", "sekitar"
    )

    // ---------------------------------------------------------------------------------------------
    // Struktur snapshot layar
    // ---------------------------------------------------------------------------------------------

    private class UiNode(
        val text: String,
        val viewId: String,
        val bounds: Rect?,
        val clickable: Boolean,
        val parent: UiNode?
    ) {
        val lower: String = text.lowercase(Locale.ROOT)
        var order = 0
        var endOrder = 0
        var hasPrice = false
        var hasDistance = false
        var subtreePrice = false
        var subtreeDistance = false
    }

    private class Snapshot(val root: UiNode, val nodes: List<UiNode>)

    private class DestinationInfo(val texts: List<String>, val source: String)

    private class InlineLabel(val value: String, val isDestination: Boolean)

    // --- struktur khusus OCR (v9) ---

    private class CollectedLines(
        val lines: List<OcrLine>,
        val blockCount: Int,
        val rawLineCount: Int,
        val selfSkipped: Int
    )

    private class OcrPiece(val text: String, val box: Rect, val block: Int, val isLabel: Boolean)

    private sealed class CardOutcome(val label: String)

    private class CardIncomplete(label: String, val reason: String) : CardOutcome(label)

    private class CardRejected(label: String, val order: ParsedOrder, val reason: String) : CardOutcome(label)

    private class CardPassed(
        label: String,
        val order: ParsedOrder,
        val accept: OcrLine?,
        /** Area aksi dalam koordinat screenshot; null bila tidak ada aksi aman. */
        val actionRect: Rect?,
        /** Alasan tap-kartu tidak dilakukan (hanya bila [accept] null). */
        val blocker: String?
    ) : CardOutcome(label)

    // ---------------------------------------------------------------------------------------------
    // API publik
    // ---------------------------------------------------------------------------------------------

    fun analyzeAccessibility(
        root: AccessibilityNodeInfo?,
        rules: OrderRules,
        shell: ShizukuShell?
    ): OrderEvaluation {
        if (root == null) return OrderEvaluation.NoOrderVisible(0, "root aksesibilitas kosong")
        val snapshot = try {
            snapshotFromAccessibility(root)
        } catch (_: Throwable) {
            null
        } ?: return OrderEvaluation.NoOrderVisible(0, "node aksesibilitas tidak bisa dibaca")
        return analyze(snapshot, rules, shell)
    }

    fun analyzeXml(
        xmlContent: String,
        rules: OrderRules,
        shell: ShizukuShell?
    ): OrderEvaluation {
        val snapshot = snapshotFromXml(xmlContent)
            ?: return OrderEvaluation.NoOrderVisible(0, "XML uiautomator tanpa node Lalamove")
        return analyze(snapshot, rules, shell)
    }

    /** Kompatibilitas v5: mengembalikan order hanya bila cocok. */
    fun evaluateFromAccessibility(
        root: AccessibilityNodeInfo?,
        rules: OrderRules,
        shell: ShizukuShell?
    ): ParsedOrder? = (analyzeAccessibility(root, rules, shell) as? OrderEvaluation.Matched)?.order

    /** Kompatibilitas v5: mengembalikan order hanya bila cocok. */
    fun evaluateFromXml(
        xmlContent: String,
        rules: OrderRules,
        shell: ShizukuShell?
    ): ParsedOrder? = (analyzeXml(xmlContent, rules, shell) as? OrderEvaluation.Matched)?.order

    fun matchesRules(order: ParsedOrder, rules: OrderRules): Boolean =
        rejectionReason(order, rules) == null

    /** @return null bila order lolos semua filter, atau alasan penolakan yang mudah dibaca. */
    fun rejectionReason(order: ParsedOrder, rules: OrderRules): String? =
        rejectionReason(order, rules, checkPayment = true)

    /**
     * Pencocokan Orderan Searah: true bila minimal satu teks tujuan mengandung minimal satu kata kunci
     * (tanpa membedakan huruf besar/kecil; "Pondok Gede" juga cocok dengan "Pondokgede").
     */
    fun matchesSearah(destinationTexts: List<String>, keywords: List<String>): Boolean {
        if (destinationTexts.isEmpty() || keywords.isEmpty()) return false
        val normalizedDestinations = destinationTexts.map { normalizeForMatch(it) }
        val compactDestinations = normalizedDestinations.map { it.replace(" ", "") }
        for (keyword in keywords) {
            val normalizedKeyword = normalizeForMatch(keyword)
            if (normalizedKeyword.isEmpty()) continue
            if (normalizedDestinations.any { it.contains(normalizedKeyword) }) return true
            val compactKeyword = normalizedKeyword.replace(" ", "")
            if (compactKeyword.length >= 3 && compactDestinations.any { it.contains(compactKeyword) }) return true
        }
        return false
    }

    /** Ringkasan satu baris hasil evaluasi untuk log diagnostik. */
    fun describeEvaluation(evaluation: OrderEvaluation): String = when (evaluation) {
        is OrderEvaluation.Matched -> {
            val action = if (evaluation.order.actionIsAcceptControl) "tombol terima" else "tap kartu (buka detail)"
            "COCOK → $action • ${evaluation.order.summary}"
        }
        is OrderEvaluation.Rejected -> "Dilewati: ${evaluation.reason}"
        is OrderEvaluation.NoOrderVisible -> if (evaluation.reason.isEmpty()) {
            "Tidak ada order (${evaluation.readableTexts} teks)"
        } else {
            "Tidak ada order: ${evaluation.reason}"
        }
    }

    // ---------------------------------------------------------------------------------------------
    // v9: API OCR (ML Kit Text Recognition on-device)
    // ---------------------------------------------------------------------------------------------

    /** Memuat model ML Kit lebih awal (asinkron) agar OCR pertama tidak lambat. Aman dipanggil berulang. */
    fun warmUpOcr() {
        try {
            OcrEngine.warmUp()
        } catch (_: Throwable) {
        }
    }

    /**
     * Jalur OCR: membaca screenshot Shizuku dengan ML Kit Text Recognition (offline), mengelompokkan
     * baris teks menjadi kartu order berdasarkan posisi vertikal, lalu mencocokkannya dengan filter.
     *
     * BLOCKING (OCR ditunggu maks [OCR_TIMEOUT_MS] lewat `Tasks.await`) — panggil dari thread latar
     * (mis. `asisten-order-evaluator`), JANGAN dari main thread. Bitmap tidak di-recycle di sini;
     * pemanggil wajib me-recycle-nya. `actionRect` pada hasil Matched sudah dalam koordinat layar.
     */
    fun analyzeBitmap(bitmap: Bitmap, rules: OrderRules): OrderEvaluation =
        analyzeBitmapReport(bitmap, rules).evaluation

    /**
     * Seperti [analyzeBitmap], ditambah statistik untuk log diagnostik.
     *
     * @param screenWidth lebar layar nyata (px) untuk memetakan koordinat screenshot → `input tap`; 0 = 1:1.
     * @param screenHeight tinggi layar nyata (px); 0 = 1:1.
     * @param excludeScreenRects area layar yang diabaikan (pill floating widget milik aplikasi ini).
     */
    fun analyzeBitmapReport(
        bitmap: Bitmap,
        rules: OrderRules,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        excludeScreenRects: List<Rect> = emptyList()
    ): OcrReport {
        val width = bitmap.width
        val height = bitmap.height
        if (bitmap.isRecycled || width < 32 || height < 32) {
            val reason = "screenshot tidak valid (${width}×$height)"
            return OcrReport(OrderEvaluation.NoOrderVisible(0, reason), 0, 0, 0, 0L, width, height, 0f, reason, "")
        }

        val darkRatio = try {
            measureDarkRatio(bitmap)
        } catch (_: Throwable) {
            0f
        }
        val mapping = ScreenMapping.create(width, height, screenWidth, screenHeight)
        val excludes = excludeScreenRects.map { expandRect(mapping.toBitmap(it), EXCLUDE_MARGIN_PX, width, height) }

        val ocrStartedAt = SystemClock.elapsedRealtime()
        val ocr = OcrEngine.recognize(bitmap, OCR_TIMEOUT_MS)
        val ocrMs = SystemClock.elapsedRealtime() - ocrStartedAt
        val recognized = ocr.text
        if (recognized == null) {
            val reason = ocr.error ?: "OCR gagal"
            return OcrReport(
                OrderEvaluation.NoOrderVisible(0, reason), 0, 0, 0, ocrMs, width, height, darkRatio, reason, ""
            )
        }

        val collected = collectOcrLines(recognized, ocr.scale, width, height, excludes)
        val lines = mergeCurrencyFragments(collected.lines)
        val blackScreen = darkRatio >= DARK_FRAME_RATIO && lines.size <= 3

        val analysis = analyzeOcrLines(lines, bitmap, width, height, rules, mapping)
        var evaluation = analysis.evaluation
        if (blackScreen && evaluation is OrderEvaluation.NoOrderVisible) {
            evaluation = OrderEvaluation.NoOrderVisible(lines.size, secureHint(darkRatio), evaluation.fareSeen)
        }

        val notes = ArrayList<String>()
        if (blackScreen) notes.add(secureHint(darkRatio))
        if (!mapping.valid) notes.add(mapping.note)
        if (collected.selfSkipped > 0) notes.add("${collected.selfSkipped} baris Toast/widget Asisten diabaikan")
        if (ocr.scale < 0.999f) notes.add("OCR memakai salinan ${(width * ocr.scale).roundToInt()} px (diperkecil)")

        return OcrReport(
            evaluation = evaluation,
            blockCount = collected.blockCount,
            lineCount = lines.size,
            cardCount = analysis.cards.size,
            ocrMs = ocrMs,
            imageWidth = width,
            imageHeight = height,
            darkRatio = darkRatio,
            note = notes.joinToString(" • "),
            textDump = buildTextDump(analysis, lines, collected)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Analisis utama (aksesibilitas & XML uiautomator)
    // ---------------------------------------------------------------------------------------------

    private fun analyze(
        snapshot: Snapshot,
        rules: OrderRules,
        shell: ShizukuShell?
    ): OrderEvaluation {
        val textNodes = snapshot.nodes.filter { it.text.isNotEmpty() }
        if (textNodes.isEmpty()) return OrderEvaluation.NoOrderVisible(0, "tidak ada teks terbaca")
        val readable = textNodes.size
        val fareSeen = textNodes.any { it.hasPrice }

        val acceptNode = findAcceptNode(textNodes)
            ?: return OrderEvaluation.NoOrderVisible(readable, "tombol Ambil/Terima/Geser tidak ditemukan", fareSeen)
        val targetRect = acceptNode.bounds
            ?: return OrderEvaluation.NoOrderVisible(readable, "tombol terima tanpa koordinat", fareSeen)

        // Batasi pembacaan ke kartu order milik tombol terima (bila layar berisi banyak kartu).
        val scope = findOrderScope(acceptNode) ?: snapshot.root
        val scopeTextNodes = snapshot.nodes
            .subList(scope.order, scope.endOrder)
            .filter { it.text.isNotEmpty() }
        if (scopeTextNodes.isEmpty()) return OrderEvaluation.NoOrderVisible(readable, "kartu order kosong", fareSeen)

        val fullText = scopeTextNodes.joinToString(" | ") { it.text }
        val lowerFull = fullText.lowercase(Locale.ROOT)

        val fareRupiah = rupiahRegex.findAll(fullText)
            .mapNotNull { match -> match.groupValues[1].replace(".", "").replace(",", "").toIntOrNull() }
            .maxOrNull()
            ?: return OrderEvaluation.NoOrderVisible(readable, "tarif (Rp) tidak terbaca di kartu", fareSeen)

        // v9: jarak diurutkan sesuai posisi teks. Di v8 semua nilai "m" ditaruh di belakang nilai "km",
        // sehingga "Jemput 850 m • Antar 12 km" terbaca sebagai jemput 12 km.
        val distancesKm = extractDistancesKm(fullText)

        val pickupDistanceKm: Float
        val deliveryDistanceKm: Float
        when {
            distancesKm.size >= 2 -> {
                pickupDistanceKm = distancesKm[0]
                deliveryDistanceKm = distancesKm[1]
            }
            distancesKm.size == 1 -> {
                pickupDistanceKm = 1.0f
                deliveryDistanceKm = distancesKm[0]
            }
            else -> return OrderEvaluation.NoOrderVisible(readable, "jarak (km/m) tidak terbaca di kartu", true)
        }

        val destination = extractDestinations(scopeTextNodes)

        var order = ParsedOrder(
            fareRupiah = fareRupiah,
            pickupDistanceKm = pickupDistanceKm,
            deliveryDistanceKm = deliveryDistanceKm,
            isCash = PaymentClassifier.classifyFromText(lowerFull),
            serviceTier = ServiceAndFleetClassifier.detectServiceTier(lowerFull),
            vehicleType = ServiceAndFleetClassifier.detectVehicleType(lowerFull),
            actionRect = Rect(targetRect),
            summary = "",
            destinationTexts = destination.texts,
            destinationSource = destination.source
        )

        // Cek semua filter selain pembayaran lebih dulu, supaya screencap Shizuku (mahal, lewat UserService
        // maupun Direct Shell)
        // hanya dipakai bila benar-benar dibutuhkan.
        val earlyReason = rejectionReason(order, rules, checkPayment = false)
        if (earlyReason != null) {
            return OrderEvaluation.Rejected(order.copy(summary = buildSummary(order)), earlyReason)
        }

        if (order.isCash == null && rules.paymentFilter != PaymentFilter.ALL) {
            val cardBounds = scopeTextNodes.firstOrNull { it.hasPrice && it.bounds != null }?.bounds
            val fromColor = PaymentClassifier.classifyFromColor(cardBounds, shell)
            if (fromColor != null) {
                order = order.copy(isCash = fromColor)
            }
        }

        order = order.copy(summary = buildSummary(order))
        val paymentReason = paymentRejection(order, rules)
        return if (paymentReason == null) {
            OrderEvaluation.Matched(order)
        } else {
            OrderEvaluation.Rejected(order, paymentReason)
        }
    }

    private fun rejectionReason(order: ParsedOrder, rules: OrderRules, checkPayment: Boolean): String? {
        if (order.fareRupiah < rules.minFareRupiah) {
            return "Tarif Rp${order.fareRupiah} di bawah minimal Rp${rules.minFareRupiah}"
        }
        if (order.pickupDistanceKm > rules.maxPickupDistanceKm) {
            return "Jarak jemput ${formatKm(order.pickupDistanceKm)} km melebihi ${formatKm(rules.maxPickupDistanceKm)} km"
        }
        if (order.deliveryDistanceKm < rules.minDeliveryDistanceKm ||
            order.deliveryDistanceKm > rules.maxDeliveryDistanceKm
        ) {
            return "Jarak antar ${formatKm(order.deliveryDistanceKm)} km di luar " +
                "${formatKm(rules.minDeliveryDistanceKm)}–${formatKm(rules.maxDeliveryDistanceKm)} km"
        }
        if (checkPayment) {
            paymentRejection(order, rules)?.let { return it }
        }
        if (!ServiceAndFleetClassifier.matchesServiceTier(order.serviceTier, rules.serviceTierFilter)) {
            return "Layanan ${order.serviceTier.name} tidak sesuai filter ${rules.serviceTierFilter.label}"
        }
        if (!ServiceAndFleetClassifier.matchesVehicle(order.vehicleType, rules.vehicleFilter)) {
            return "Armada ${order.vehicleType.name} tidak sesuai filter ${rules.vehicleFilter.label}"
        }
        return searahRejection(order, rules)
    }

    private fun paymentRejection(order: ParsedOrder, rules: OrderRules): String? {
        if (PaymentClassifier.matches(order.isCash, rules.paymentFilter)) return null
        val detected = when (order.isCash) {
            true -> "Tunai"
            false -> "Non-Tunai"
            null -> "tidak terbaca"
        }
        return "Pembayaran $detected tidak sesuai filter ${rules.paymentFilter.label}"
    }

    /**
     * Filter Orderan Searah: aktif bila saklar ON dan daftar kata kunci tidak kosong.
     * Order hanya diambil bila teks alamat/lokasi TUJUAN mengandung minimal satu kata kunci.
     */
    private fun searahRejection(order: ParsedOrder, rules: OrderRules): String? {
        if (!rules.isSearahActive) return null
        if (order.destinationTexts.isEmpty()) {
            return "Filter searah: alamat tujuan tidak terbaca (${order.destinationSource})"
        }
        if (matchesSearah(order.destinationTexts, rules.searahKeywords)) return null
        return "Tujuan \"${shorten(order.destinationTexts.first(), 48)}\" tidak searah"
    }

    private fun buildSummary(order: ParsedOrder): String {
        val paymentLabel = when (order.isCash) {
            true -> "Tunai"
            false -> "Non-Tunai"
            null -> "?"
        }
        val base = "Rp${order.fareRupiah} | Jemput ${formatKm(order.pickupDistanceKm)}km | " +
            "Antar ${formatKm(order.deliveryDistanceKm)}km | $paymentLabel | " +
            "${order.serviceTier.name} | ${order.vehicleType.name}"
        val destination = order.destinationTexts.firstOrNull() ?: return base
        return "$base | Tujuan: ${shorten(destination, 48)}"
    }

    // ---------------------------------------------------------------------------------------------
    // Tombol terima & cakupan kartu order
    // ---------------------------------------------------------------------------------------------

    private fun findAcceptNode(textNodes: List<UiNode>): UiNode? {
        val withBounds = textNodes.filter { it.bounds != null }
        val boundaryMatches = withBounds.filter { acceptBoundaryRegex.containsMatchIn(it.text) }
        boundaryMatches.lastOrNull { isClickableish(it) }?.let { return it }
        boundaryMatches.lastOrNull()?.let { return it }
        // Cadangan perilaku v5: pencocokan substring biasa.
        return withBounds.lastOrNull { node -> acceptKeywords.any { node.lower.contains(it) } }
    }

    private fun isClickableish(node: UiNode): Boolean {
        var current: UiNode? = node
        var hops = 0
        while (current != null && hops < 3) {
            if (current.clickable) return true
            current = current.parent
            hops++
        }
        return false
    }

    /** Leluhur terkecil dari tombol terima yang memuat harga (Rp) DAN jarak (km/m). */
    private fun findOrderScope(acceptNode: UiNode): UiNode? {
        var current: UiNode? = acceptNode
        while (current != null) {
            if (current.subtreePrice && current.subtreeDistance) return current
            current = current.parent
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Ekstraksi alamat tujuan (Orderan Searah)
    // ---------------------------------------------------------------------------------------------

    private fun extractDestinations(nodes: List<UiNode>): DestinationInfo {
        // 1) resource-id yang jelas menandai tujuan (mis. tv_drop_off_address)
        val byId = removeContainers(nodes.filter { isDestinationId(it.viewId) && isPlaceCandidate(it.text) })
        if (byId.isNotEmpty()) return DestinationInfo(distinctTexts(byId), "resource-id")

        // 2) Label teks: "Tujuan", "Antar ke", "Drop-off", "Penerima", ... (baris sendiri atau "Label: nilai")
        val byLabel = extractByLabel(nodes)
        if (byLabel.isNotEmpty()) return DestinationInfo(byLabel, "label")

        // 3) resource-id alamat generik: alamat pertama = jemput, sisanya = tujuan
        val addressIds = sortVisually(
            removeContainers(nodes.filter { isGenericAddressId(it.viewId) && isPlaceCandidate(it.text) })
        )
        if (addressIds.size >= 2) {
            return DestinationInfo(distinctTexts(addressIds.drop(1)), "urutan-id")
        }

        // 4) Urutan teks berbentuk alamat: alamat pertama = jemput, sisanya = tujuan (multi-stop)
        val candidates = sortVisually(removeContainers(nodes.filter { isAddressLike(it) }))
        if (candidates.size >= 2) {
            return DestinationInfo(distinctTexts(candidates.drop(1)), "urutan-alamat")
        }
        return DestinationInfo(
            emptyList(),
            if (candidates.size == 1) "hanya 1 alamat terbaca" else "tidak ada alamat terbaca"
        )
    }

    private fun extractByLabel(nodes: List<UiNode>): List<String> {
        val found = ArrayList<String>()
        var takeBudget = 0
        var skipBudget = 0
        for (node in nodes) {
            val label = normalizeLabel(node.lower)
            if (label in destinationLabels) {
                takeBudget = 2
                skipBudget = 2
                continue
            }
            if (label in pickupLabels) {
                takeBudget = 0
                continue
            }

            val inline = inlineLabelValue(node.text, node.lower)
            if (inline != null) {
                if (inline.isDestination && isPlaceCandidate(inline.value)) {
                    found.add(inline.value)
                }
                takeBudget = 0
                continue
            }

            if (takeBudget > 0) {
                if (isPlaceCandidate(node.text)) {
                    found.add(node.text)
                    takeBudget--
                } else if (skipBudget > 0) {
                    skipBudget--
                } else {
                    takeBudget = 0
                }
            }
        }
        return found.distinctBy { normalizeForMatch(it) }
    }

    private fun inlineLabelValue(text: String, lower: String): InlineLabel? {
        for (phrase in destinationPrefixPhrases) {
            if (lower.startsWith(phrase) && text.length > phrase.length) {
                return InlineLabel(text.substring(phrase.length).trim(), true)
            }
        }
        val separatorIndex = text.indexOf(':')
        if (separatorIndex <= 0 || separatorIndex >= text.length - 1) return null
        val head = normalizeLabel(lower.substring(0, separatorIndex))
        val value = text.substring(separatorIndex + 1).trim()
        if (value.isEmpty()) return null
        return when (head) {
            in destinationLabels -> InlineLabel(value, true)
            in pickupLabels -> InlineLabel(value, false)
            else -> null
        }
    }

    private fun isDestinationId(viewId: String): Boolean {
        if (viewId.isEmpty()) return false
        val tail = idTail(viewId)
        return destinationIdTokens.any { tail.contains(it) } && pickupIdTokens.none { tail.contains(it) }
    }

    private fun isGenericAddressId(viewId: String): Boolean {
        if (viewId.isEmpty()) return false
        val tail = idTail(viewId)
        return genericAddressIdTokens.any { tail.contains(it) }
    }

    private fun idTail(viewId: String): String =
        viewId.substringAfterLast('/').lowercase(Locale.ROOT)

    /** Longgar: teks yang mungkin nama tempat (bukan harga, jarak, waktu, atau tombol). */
    private fun isPlausiblePlace(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 3 || trimmed.length > 240) return false
        if (letterCount(trimmed) < 3) return false
        if (rupiahRegex.containsMatchIn(trimmed)) return false
        if (isDistanceOnly(trimmed)) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        val hasAddressToken = addressTokenRegex.containsMatchIn(lower)
        if (!hasAddressToken && (clockRegex.containsMatchIn(lower) || timeWordRegex.containsMatchIn(lower))) return false
        if (!hasAddressToken && acceptBoundaryRegex.containsMatchIn(lower)) return false
        return true
    }

    /** Seperti [isPlausiblePlace], tetapi menolak teks yang seluruhnya kosakata UI (mis. "Motor", "Detail Pesanan"). */
    private fun isPlaceCandidate(text: String): Boolean {
        if (!isPlausiblePlace(text)) return false
        val lower = text.lowercase(Locale.ROOT)
        if (addressTokenRegex.containsMatchIn(lower)) return true
        val words = wordRegex.findAll(lower).map { it.value }.toList()
        return words.isNotEmpty() && !words.all { it in nonPlaceWords }
    }

    /** Ketat: teks yang berbentuk alamat (dipakai untuk strategi urutan). */
    private fun isAddressLike(node: UiNode): Boolean {
        val text = node.text.trim()
        if (text.length < 4 || !isPlausiblePlace(text)) return false
        val lower = node.lower
        if (addressTokenRegex.containsMatchIn(lower)) return true

        val words = wordRegex.findAll(lower).map { it.value }.toList()
        if (words.isEmpty() || words.any { it in nonPlaceWords }) return false
        if (text.contains(',') && words.size >= 2) return true
        if (words.size >= 2) return true
        val single = words[0]
        return single.length >= 4 && text.first().isUpperCase()
    }

    private fun isDistanceOnly(text: String): Boolean {
        if (!kmRegex.containsMatchIn(text) && !meterRegex.containsMatchIn(text)) return false
        val stripped = meterRegex.replace(kmRegex.replace(text, " "), " ")
        return letterCount(stripped) < 3
    }

    /** Buang node "pembungkus" yang teksnya menggabungkan node lain di dalamnya. */
    private fun removeContainers(list: List<UiNode>): List<UiNode> {
        if (list.size < 2) return list
        return list.filter { candidate ->
            list.none { other ->
                other !== candidate && other.order > candidate.order && other.order < candidate.endOrder
            }
        }
    }

    /** Urutkan dari atas ke bawah, kiri ke kanan (bila semua punya koordinat). */
    private fun sortVisually(list: List<UiNode>): List<UiNode> {
        if (list.size < 2 || list.any { it.bounds == null }) return list
        return list.sortedWith(
            compareBy<UiNode>({ it.bounds?.top ?: 0 }, { it.bounds?.left ?: 0 })
        )
    }

    private fun distinctTexts(list: List<UiNode>): List<String> =
        list.map { it.text.trim() }.distinctBy { normalizeForMatch(it) }

    // ---------------------------------------------------------------------------------------------
    // Snapshot builders
    // ---------------------------------------------------------------------------------------------

    private fun snapshotFromAccessibility(root: AccessibilityNodeInfo): Snapshot {
        val nodes = ArrayList<UiNode>(256)

        fun build(info: AccessibilityNodeInfo, parent: UiNode?, depth: Int): UiNode {
            val text = info.text?.toString()?.trim().orEmpty()
            val desc = info.contentDescription?.toString()?.trim().orEmpty()
            val rect = Rect()
            info.getBoundsInScreen(rect)
            val node = UiNode(
                text = joinTexts(text, desc),
                viewId = info.viewIdResourceName.orEmpty(),
                bounds = if (rect.isEmpty) null else rect,
                clickable = info.isClickable,
                parent = parent
            )
            nodes.add(node)
            if (depth < MAX_DEPTH) {
                for (i in 0 until info.childCount) {
                    if (nodes.size >= MAX_NODES) break
                    val child = try {
                        info.getChild(i)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    build(child, node, depth + 1)
                }
            }
            return node
        }

        val rootNode = build(root, null, 0)
        return finalizeSnapshot(rootNode, nodes)
    }

    private fun snapshotFromXml(xmlContent: String): Snapshot? {
        if (xmlContent.isBlank() || !xmlContent.contains("<node")) return null

        val root = UiNode("", "", null, false, null)
        val nodes = ArrayList<UiNode>(256)
        nodes.add(root)
        // null di stack = node yang diabaikan (paket lain) beserta seluruh turunannya.
        val stack = ArrayList<UiNode?>()

        try {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xmlContent))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "node") {
                    val parent: UiNode? = if (stack.isEmpty()) root else stack[stack.size - 1]
                    val pkg = parser.getAttributeValue(null, "package").orEmpty()
                    if (parent == null || (pkg.isNotEmpty() && pkg != LalamoveLauncher.PACKAGE) || nodes.size >= MAX_NODES) {
                        stack.add(null)
                    } else {
                        val text = parser.getAttributeValue(null, "text").orEmpty().trim()
                        val desc = parser.getAttributeValue(null, "content-desc").orEmpty().trim()
                        val node = UiNode(
                            text = joinTexts(text, desc),
                            viewId = parser.getAttributeValue(null, "resource-id").orEmpty(),
                            bounds = parseBounds(parser.getAttributeValue(null, "bounds").orEmpty()),
                            clickable = parser.getAttributeValue(null, "clickable") == "true",
                            parent = parent
                        )
                        nodes.add(node)
                        stack.add(node)
                    }
                } else if (eventType == XmlPullParser.END_TAG && parser.name == "node") {
                    if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                }
                eventType = parser.next()
            }
        } catch (_: Throwable) {
            // XML terpotong: tetap pakai node yang sudah terbaca.
        }

        if (nodes.size <= 1) return null
        return finalizeSnapshot(root, nodes)
    }

    /** Hitung urutan preorder, rentang subtree, dan penanda harga/jarak per subtree (O(n)). */
    private fun finalizeSnapshot(root: UiNode, nodes: List<UiNode>): Snapshot {
        for ((index, node) in nodes.withIndex()) {
            node.order = index
            node.endOrder = index + 1
            if (node.text.isNotEmpty()) {
                node.hasPrice = rupiahRegex.containsMatchIn(node.text)
                node.hasDistance = kmRegex.containsMatchIn(node.text) || hasMeterDistance(node.text)
            }
            node.subtreePrice = node.hasPrice
            node.subtreeDistance = node.hasDistance
        }
        for (index in nodes.indices.reversed()) {
            val node = nodes[index]
            val parent = node.parent ?: continue
            if (node.endOrder > parent.endOrder) parent.endOrder = node.endOrder
            if (node.subtreePrice) parent.subtreePrice = true
            if (node.subtreeDistance) parent.subtreeDistance = true
        }
        return Snapshot(root, nodes)
    }

    // ---------------------------------------------------------------------------------------------
    // v9: OCR — pengumpulan baris
    // ---------------------------------------------------------------------------------------------

    /**
     * Mengambil semua [Text.Line] beserta boundingBox-nya, dipetakan kembali ke koordinat screenshot asli.
     * Baris di status bar, di dalam pill floating widget, dan blok Toast milik aplikasi ini dibuang.
     */
    private fun collectOcrLines(
        result: Text,
        scale: Float,
        width: Int,
        height: Int,
        excludes: List<Rect>
    ): CollectedLines {
        val inverse = if (scale > 0f) 1f / scale else 1f
        val statusCut = (height * STATUS_BAR_FRACTION).roundToInt()
        val lines = ArrayList<OcrLine>()
        var blockCount = 0
        var rawLineCount = 0
        var selfSkipped = 0
        for ((blockIndex, block) in result.textBlocks.withIndex()) {
            blockCount++
            val blockLines = block.lines
            rawLineCount += blockLines.size
            // Toast milik aplikasi ini (selalu diawali "Asisten Order") jangan sampai dianggap kartu order.
            if (selfMarkerRegex.containsMatchIn(block.text)) {
                selfSkipped += blockLines.size
                continue
            }
            for (line in blockLines) {
                val raw = line.boundingBox ?: continue
                val content = line.text.trim()
                if (content.isEmpty()) continue
                val box = Rect(
                    (raw.left * inverse).roundToInt().coerceIn(0, width),
                    (raw.top * inverse).roundToInt().coerceIn(0, height),
                    (raw.right * inverse).roundToInt().coerceIn(0, width),
                    (raw.bottom * inverse).roundToInt().coerceIn(0, height)
                )
                if (box.width() <= 0 || box.height() <= 0) continue
                if (box.bottom <= statusCut) continue
                val centerX = box.centerX()
                val centerY = box.centerY()
                if (excludes.any { it.contains(centerX, centerY) }) {
                    selfSkipped++
                    continue
                }
                lines.add(OcrLine(content, box, blockIndex))
            }
        }
        return CollectedLines(lines, blockCount, rawLineCount, selfSkipped)
    }

    /** "Rp" yang terbaca sebagai baris terpisah digabung dengan angka di sebelah kanannya ("Rp" + "45.000"). */
    private fun mergeCurrencyFragments(lines: List<OcrLine>): List<OcrLine> {
        if (lines.none { ocrRpOnlyRegex.matches(it.text) }) return lines
        val used = BooleanArray(lines.size)
        val result = ArrayList<OcrLine>(lines.size)
        for ((index, line) in lines.withIndex()) {
            if (used[index] || !ocrRpOnlyRegex.matches(line.text)) continue
            var bestIndex = -1
            var bestLeft = Int.MAX_VALUE
            for ((otherIndex, other) in lines.withIndex()) {
                if (otherIndex == index || used[otherIndex]) continue
                val tolerance = max(line.box.height(), other.box.height()) * 0.6f
                if (abs(other.box.centerY() - line.box.centerY()) > tolerance) continue
                if (other.box.left < line.box.left) continue
                if (other.box.left - line.box.right > line.box.height() * 3) continue
                if (other.box.left < bestLeft) {
                    bestLeft = other.box.left
                    bestIndex = otherIndex
                }
            }
            if (bestIndex >= 0) {
                val other = lines[bestIndex]
                val box = Rect(line.box)
                box.union(other.box)
                result.add(OcrLine("Rp " + other.text, box, other.block))
                used[index] = true
                used[bestIndex] = true
            }
        }
        for ((index, line) in lines.withIndex()) {
            if (!used[index]) result.add(line)
        }
        return result
    }

    // ---------------------------------------------------------------------------------------------
    // v9: OCR — analisis kartu (tanpa ML Kit, bisa diuji terpisah)
    // ---------------------------------------------------------------------------------------------

    /**
     * Mengelompokkan baris OCR menjadi kartu order, mengevaluasi tiap kartu dengan filter yang sama seperti
     * jalur aksesibilitas, lalu memilih kartu teratas yang lolos dan punya area aksi.
     *
     * @param bitmap screenshot yang sama untuk [PaymentColorScorer] (boleh null saat pengujian).
     */
    internal fun analyzeOcrLines(
        lines: List<OcrLine>,
        bitmap: Bitmap?,
        width: Int,
        height: Int,
        rules: OrderRules,
        mapping: ScreenMapping
    ): OcrAnalysis {
        if (lines.isEmpty()) {
            return OcrAnalysis(
                OrderEvaluation.NoOrderVisible(0, "OCR tidak menemukan teks di layar"),
                emptyList(),
                emptyList(),
                0
            )
        }
        val lineHeight = medianLineHeight(lines)
        val sorted = lines.sortedWith(compareBy<OcrLine>({ it.box.top }, { it.box.left }))
        val statusCut = (height * STATUS_BAR_FRACTION).roundToInt()
        val contentBottom = (height * CONTENT_BOTTOM_FRACTION).roundToInt()
        val cards = segmentCards(sorted, lineHeight, statusCut, contentBottom)
        val fareSeen = sorted.any { it.fare != null }

        val outcomes = cards.mapIndexed { index, card ->
            evaluateCard(card, "OCR ${index + 1}/${cards.size}", bitmap, width, height, rules, lineHeight)
        }
        val statuses = outcomes.map { cardStatus(it) }

        val passed = outcomes.filterIsInstance<CardPassed>()
        val actionable = passed.firstOrNull { it.accept != null && it.actionRect != null }
            ?: passed.firstOrNull { it.actionRect != null }

        val evaluation: OrderEvaluation = when {
            actionable != null -> {
                val bitmapRect = actionable.actionRect ?: Rect()
                if (!mapping.valid) {
                    OrderEvaluation.Rejected(actionable.order, "[${actionable.label}] ${mapping.note} — aksi dibatalkan")
                } else {
                    OrderEvaluation.Matched(actionable.order.copy(actionRect = mapping.toScreen(bitmapRect)))
                }
            }
            passed.isNotEmpty() -> {
                val first = passed[0]
                OrderEvaluation.Rejected(
                    first.order,
                    "[${first.label}] Order lolos filter tetapi tombol Ambil/Terima/Geser tidak terbaca " +
                        "(${first.blocker ?: "-"})"
                )
            }
            else -> {
                val rejected = outcomes.filterIsInstance<CardRejected>().firstOrNull()
                if (rejected != null) {
                    OrderEvaluation.Rejected(rejected.order, "[${rejected.label}] ${rejected.reason}")
                } else {
                    val incomplete = outcomes.filterIsInstance<CardIncomplete>().firstOrNull()
                    OrderEvaluation.NoOrderVisible(
                        lines.size,
                        incomplete?.reason ?: "tidak ada kartu order",
                        fareSeen
                    )
                }
            }
        }
        return OcrAnalysis(evaluation, cards, statuses, lineHeight)
    }

    /**
     * Pembagian kartu berdasarkan posisi vertikal (top–bottom):
     * 1. Baris bertarif "Rp" yang berdekatan dikelompokkan → satu jangkar (tarif utama) per kartu.
     * 2. Di antara dua jangkar berurutan, batas kartu diletakkan pada celah vertikal TERBESAR
     *    (jarak antarkartu selalu lebih lebar daripada jarak antarbaris di dalam kartu).
     * 3. Tepi atas kartu pertama & tepi bawah kartu terakhir diperkirakan dari posisi khas tarif di
     *    kartu-kartu lain, sehingga header layar / kartu yang terpotong tidak ikut tercampur.
     * Bila hanya ada satu tarif (mis. layar detail order), seluruh layar dianggap satu kartu.
     */
    internal fun segmentCards(
        sorted: List<OcrLine>,
        lineHeight: Int,
        statusCut: Int,
        contentBottom: Int
    ): List<OcrCard> {
        if (sorted.isEmpty()) return emptyList()
        val fareIndices = sorted.indices.filter { sorted[it].fare != null }
        if (fareIndices.isEmpty()) {
            return listOf(OcrCard(sorted, null, cutTop = false, cutBottom = false))
        }

        val clusterGap = (lineHeight * 2.5f).roundToInt()
        val clusters = ArrayList<MutableList<Int>>()
        for (index in fareIndices) {
            val current = clusters.lastOrNull()
            if (current != null && sorted[index].box.top - sorted[current[0]].box.top <= clusterGap) {
                current.add(index)
            } else {
                clusters.add(mutableListOf(index))
            }
        }
        val anchors: List<Int> = clusters.map { cluster ->
            cluster.maxWith(compareBy<Int>({ sorted[it].box.height() }, { sorted[it].fare ?: 0 }, { -it }))
        }
        if (anchors.size == 1) {
            return listOf(OcrCard(sorted, sorted[anchors[0]], cutTop = false, cutBottom = false))
        }

        val count = anchors.size
        val starts = IntArray(count + 1)
        for (k in 0 until count - 1) {
            starts[k + 1] = bestCut(sorted, anchors[k], anchors[k + 1], lineHeight)
        }

        val aboveOffsets = (1 until count).map { k ->
            (sorted[anchors[k]].box.top - sorted[starts[k]].box.top).coerceAtLeast(0)
        }
        val belowOffsets = (0 until count - 1).map { k ->
            var maxBottom = sorted[anchors[k]].box.bottom
            for (i in anchors[k] until starts[k + 1]) maxBottom = max(maxBottom, sorted[i].box.bottom)
            (maxBottom - sorted[anchors[k]].box.bottom).coerceAtLeast(0)
        }
        val medianAbove = medianOf(aboveOffsets)
        val medianBelow = medianOf(belowOffsets)
        val slack = (lineHeight * 0.75f).roundToInt()

        val firstAnchor = sorted[anchors[0]]
        val topLimit = firstAnchor.box.top - medianAbove - slack
        var start = anchors[0]
        while (start > 0 && sorted[start - 1].box.top >= topLimit) start--
        starts[0] = start

        val lastAnchor = sorted[anchors[count - 1]]
        val bottomLimit = lastAnchor.box.bottom + medianBelow + slack
        var end = anchors[count - 1] + 1
        while (end < sorted.size && sorted[end].box.bottom <= bottomLimit) end++
        starts[count] = end

        val cards = ArrayList<OcrCard>(count)
        for (k in 0 until count) {
            val from = starts[k]
            val to = max(from, starts[k + 1])
            val cutTop = k == 0 && firstAnchor.box.top - medianAbove < statusCut + lineHeight / 2
            val cutBottom = k == count - 1 && lastAnchor.box.bottom + medianBelow > contentBottom - lineHeight / 2
            cards.add(OcrCard(sorted.subList(from, to).toList(), sorted[anchors[k]], cutTop, cutBottom))
        }
        return cards
    }

    /** Indeks baris pertama kartu berikutnya: celah vertikal terbesar di antara dua jangkar tarif. */
    private fun bestCut(sorted: List<OcrLine>, from: Int, to: Int, lineHeight: Int): Int {
        val anchorTop = sorted[from].box.top
        var runningBottom = sorted[from].box.bottom
        // Baris lain yang sejajar dengan tarif (mis. label armada di kiri) ikut diperhitungkan.
        var previous = from - 1
        while (previous >= 0 && sorted[previous].box.top >= anchorTop - lineHeight) {
            runningBottom = max(runningBottom, sorted[previous].box.bottom)
            previous--
        }
        var bestGap = Int.MIN_VALUE
        var best = to
        for (j in from + 1..to) {
            val gap = sorted[j].box.top - runningBottom
            if (gap > bestGap) {
                bestGap = gap
                best = j
            }
            runningBottom = max(runningBottom, sorted[j].box.bottom)
        }
        if (bestGap <= 0) {
            // Tidak ada celah jelas: potong di tengah-tengah kedua tarif.
            val middle = (sorted[from].box.centerY() + sorted[to].box.centerY()) / 2
            best = (from + 1..to).firstOrNull { sorted[it].box.centerY() >= middle } ?: to
        }
        return best
    }

    private fun evaluateCard(
        card: OcrCard,
        label: String,
        bitmap: Bitmap?,
        width: Int,
        height: Int,
        rules: OrderRules,
        lineHeight: Int
    ): CardOutcome {
        val anchor = card.anchor ?: return CardIncomplete(label, "tarif (Rp) tidak terbaca di layar")
        val ordered = readingOrder(card.lines, lineHeight)
        val fare = ordered.mapNotNull { it.fare }.maxOrNull()
            ?: return CardIncomplete(label, "tarif (Rp) tidak terbaca di layar")

        val fullNorm = ordered.joinToString(" | ") { it.norm }
        val lowerFull = ordered.joinToString(" | ") { it.lower }
        val distances = extractDistancesKm(fullNorm)
        val pickupDistanceKm: Float
        val deliveryDistanceKm: Float
        when {
            distances.size >= 2 -> {
                pickupDistanceKm = distances[0]
                deliveryDistanceKm = distances[1]
            }
            distances.size == 1 -> {
                pickupDistanceKm = 1.0f
                deliveryDistanceKm = distances[0]
            }
            else -> return CardIncomplete(label, "tarif Rp$fare terbaca tetapi jarak (km/m) tidak terbaca")
        }

        val destination = extractDestinations(paragraphNodes(ordered, lineHeight))
        // Tombol terima paling bawah di kartu (perilaku sama dengan jalur aksesibilitas).
        val accept = ordered.filter { isAcceptControlText(it.text) }.maxByOrNull { it.box.top }

        var order = ParsedOrder(
            fareRupiah = fare,
            pickupDistanceKm = pickupDistanceKm,
            deliveryDistanceKm = deliveryDistanceKm,
            isCash = PaymentClassifier.classifyFromText(lowerFull),
            serviceTier = ServiceAndFleetClassifier.detectServiceTier(lowerFull),
            vehicleType = ServiceAndFleetClassifier.detectVehicleType(lowerFull),
            actionRect = null,
            summary = "",
            destinationTexts = destination.texts,
            destinationSource = "ocr-${destination.source}",
            actionIsAcceptControl = accept != null
        )

        val earlyReason = rejectionReason(order, rules, checkPayment = false)
        if (earlyReason != null) {
            return CardRejected(label, order.copy(summary = ocrSummary(order)), earlyReason)
        }

        // Metode pembayaran tidak tertulis: nilai warna ikon langsung pada Bitmap yang SAMA
        // (tanpa screencap kedua), memakai area yang sama dengan PaymentClassifier.classifyFromColor.
        if (order.isCash == null && rules.paymentFilter != PaymentFilter.ALL && bitmap != null) {
            val box = anchor.box
            val hint = try {
                PaymentColorScorer.score(
                    bitmap,
                    box.left,
                    (box.top - 40).coerceAtLeast(0),
                    box.right + 120,
                    box.bottom + 80
                )
            } catch (_: Throwable) {
                0
            }
            when (hint) {
                1 -> order = order.copy(isCash = true)
                2 -> order = order.copy(isCash = false)
            }
        }

        order = order.copy(summary = ocrSummary(order))
        val paymentReason = paymentRejection(order, rules)
        if (paymentReason != null) return CardRejected(label, order, paymentReason)

        return if (accept != null) {
            CardPassed(
                label,
                order,
                accept,
                acceptActionRect(accept, card, width, height, rules.useSwipeGesture),
                null
            )
        } else {
            val blocker = fallbackBlocker(card, ordered, destination)
            val rect = if (blocker == null) fallbackActionRect(card, lineHeight, width, height) else null
            CardPassed(label, order, null, rect, blocker)
        }
    }

    private fun cardStatus(outcome: CardOutcome): String = when (outcome) {
        is CardIncomplete -> "tidak lengkap: ${outcome.reason}"
        is CardRejected -> "dilewati: ${outcome.reason}"
        is CardPassed -> {
            val accept = outcome.accept
            when {
                accept != null -> "LOLOS → tombol \"${shorten(accept.text, 32)}\""
                outcome.actionRect != null -> "LOLOS → tap tengah kartu (tombol belum terbaca)"
                else -> "LOLOS tetapi tanpa aksi: ${outcome.blocker ?: "-"}"
            }
        }
    }

    /**
     * Area aksi tombol terima (koordinat screenshot).
     * - Tap: kotak teks tombol (sedikit diperbesar) → `input tap` di tengahnya.
     * - Swipe "Geser/Slide": lintasan selebar layar agar titik awal swipe (16% lebar, lihat GestureExecutor)
     *   jatuh di kenop slider sisi kiri.
     * - Swipe tombol biasa: selebar isi kartu.
     */
    private fun acceptActionRect(accept: OcrLine, card: OcrCard, width: Int, height: Int, useSwipe: Boolean): Rect {
        val box = accept.box
        val padY = max(6, (box.height() * 0.35f).roundToInt())
        val top = (box.top - padY).coerceAtLeast(0)
        val bottom = (box.bottom + padY).coerceAtMost(height)
        if (!useSwipe) {
            val padX = max(6, (box.height() * 0.35f).roundToInt())
            return Rect((box.left - padX).coerceAtLeast(0), top, (box.right + padX).coerceAtMost(width), bottom)
        }
        if (sliderRegex.containsMatchIn(accept.text)) {
            return Rect(0, top, width, bottom)
        }
        val margin = (width * 0.03f).roundToInt()
        val left = min(box.left, card.lines.minOf { it.box.left } - margin).coerceAtLeast(0)
        val right = max(box.right, card.lines.maxOf { it.box.right } + margin).coerceAtMost(width)
        return Rect(left, top, right, bottom)
    }

    /** Tap cadangan di tengah kartu (membuka detail order) bila teks tombol terima tidak terbaca. */
    private fun fallbackActionRect(card: OcrCard, lineHeight: Int, width: Int, height: Int): Rect {
        val left = card.lines.minOf { it.box.left }
        val right = card.lines.maxOf { it.box.right }
        val top = card.lines.minOf { it.box.top }
        val bottom = card.lines.maxOf { it.box.bottom }
        val centerX = (left + right) / 2
        val centerY = (top + bottom) / 2
        val half = max(8, lineHeight / 2)
        return Rect(
            (centerX - half).coerceAtLeast(0),
            (centerY - half).coerceAtLeast(0),
            (centerX + half).coerceAtMost(width),
            (centerY + half).coerceAtMost(height)
        )
    }

    /** Alasan tap-kartu cadangan TIDAK aman dilakukan, atau null bila aman. */
    private fun fallbackBlocker(card: OcrCard, ordered: List<OcrLine>, destination: DestinationInfo): String? = when {
        card.cutBottom -> "kartu terpotong di bawah layar"
        card.cutTop -> "kartu terpotong di atas layar"
        ordered.any { isRejectControlText(it.text) } -> "ada tombol Tolak/Lewati di kartu"
        destination.texts.isEmpty() -> "alamat tidak terbaca, belum tentu kartu order"
        else -> null
    }

    private fun ocrSummary(order: ParsedOrder): String = "[OCR] " + buildSummary(order)

    private fun isAcceptControlText(text: String): Boolean {
        if (!acceptBoundaryRegex.containsMatchIn(text)) return false
        if (thankYouRegex.containsMatchIn(text)) return false
        return wordRegex.findAll(text).count() <= 6
    }

    private fun isRejectControlText(text: String): Boolean =
        rejectControlRegex.containsMatchIn(text) && wordRegex.findAll(text).count() <= 4

    // ---------------------------------------------------------------------------------------------
    // v9: OCR — paragraf alamat untuk filter Orderan Searah
    // ---------------------------------------------------------------------------------------------

    /**
     * Mengubah baris OCR menjadi node teks untuk [extractDestinations]:
     * - "Tujuan Jl. Sudirman" dipecah menjadi label + nilai agar strategi label bekerja.
     * - Alamat panjang yang terpotong ke beberapa baris (blok ML Kit sama, rata kiri, berdekatan)
     *   digabung kembali, sehingga baris kedua alamat JEMPUT tidak dianggap alamat tujuan.
     */
    private fun paragraphNodes(ordered: List<OcrLine>, lineHeight: Int): List<UiNode> {
        val pieces = ArrayList<OcrPiece>(ordered.size + 4)
        for (line in ordered) {
            val split = splitLeadingLabel(line.text)
            if (split != null) {
                pieces.add(OcrPiece(split.first, Rect(line.box), line.block, true))
                pieces.add(OcrPiece(split.second, Rect(line.box), line.block, false))
            } else {
                pieces.add(OcrPiece(line.text, Rect(line.box), line.block, isLabelText(line.lower)))
            }
        }

        val merged = ArrayList<OcrPiece>(pieces.size)
        for (piece in pieces) {
            val previous = merged.lastOrNull()
            if (previous != null && canMergeParagraph(previous, piece, lineHeight)) {
                val box = Rect(previous.box)
                box.union(piece.box)
                merged[merged.size - 1] = OcrPiece("${previous.text} ${piece.text}", box, previous.block, false)
            } else {
                merged.add(piece)
            }
        }

        val root = UiNode("", "", null, false, null)
        val nodes = ArrayList<UiNode>(merged.size + 1)
        nodes.add(root)
        for (piece in merged) {
            nodes.add(UiNode(piece.text, "", piece.box, false, root))
        }
        finalizeSnapshot(root, nodes)
        return nodes.subList(1, nodes.size)
    }

    private fun canMergeParagraph(previous: OcrPiece, next: OcrPiece, lineHeight: Int): Boolean {
        if (previous.block != next.block || previous.isLabel || next.isLabel) return false
        if (!isPlausiblePlace(previous.text) || !isPlausiblePlace(next.text)) return false
        // Harus baris di bawahnya (bukan sebaris) dan cukup dekat.
        if (next.box.top < previous.box.top + lineHeight / 3) return false
        if (next.box.top - previous.box.bottom > (lineHeight * 0.9f).roundToInt()) return false
        return abs(next.box.left - previous.box.left) <= (lineHeight * 1.2f).roundToInt()
    }

    private fun isLabelText(lower: String): Boolean {
        val label = normalizeLabel(lower)
        return label in destinationLabels || label in pickupLabels
    }

    /** "Tujuan Jl. Sudirman 5" → ("Tujuan", "Jl. Sudirman 5"); null bila bukan pola label + alamat. */
    private fun splitLeadingLabel(text: String): Pair<String, String>? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        // "Label: nilai" sudah ditangani inlineLabelValue.
        if (lower.contains(':')) return null
        for (label in leadingLabels) {
            if (lower.length <= label.length + 2 || !lower.startsWith(label)) continue
            val separator = lower[label.length]
            if (separator != ' ' && separator != '-' && separator != '•' && separator != '·') continue
            val rest = trimmed.substring(label.length).trimStart(' ', '-', '•', '·').trim()
            if (rest.length >= 3 && isPlaceCandidate(rest)) {
                return trimmed.substring(0, label.length) to rest
            }
        }
        return null
    }

    /** Urutan baca: dikelompokkan per baris visual (atas → bawah), lalu kiri → kanan. */
    private fun readingOrder(lines: List<OcrLine>, lineHeight: Int): List<OcrLine> {
        if (lines.size < 2) return lines
        val byCenter = lines.sortedBy { it.box.centerY() }
        val rows = ArrayList<MutableList<OcrLine>>()
        var rowCenter = 0
        val rowTolerance = lineHeight * 0.55f
        for (line in byCenter) {
            val centerY = line.box.centerY()
            if (rows.isEmpty() || centerY - rowCenter > rowTolerance) {
                rows.add(mutableListOf(line))
                rowCenter = centerY
            } else {
                rows[rows.size - 1].add(line)
            }
        }
        return rows.flatMap { row -> row.sortedBy { it.box.left } }
    }

    // ---------------------------------------------------------------------------------------------
    // v9: OCR — utilitas gambar & diagnostik
    // ---------------------------------------------------------------------------------------------

    /** Proporsi piksel hampir hitam (sampel grid, di luar status/nav bar). */
    private fun measureDarkRatio(bitmap: Bitmap): Float {
        val width = bitmap.width
        val height = bitmap.height
        val top = (height * 0.06f).roundToInt()
        val bottom = (height * 0.92f).roundToInt()
        if (bottom <= top || width <= 0) return 0f
        var dark = 0
        var total = 0
        for (row in 0 until DARK_SAMPLE_ROWS) {
            val y = (top + (bottom - top) * (2 * row + 1) / (2 * DARK_SAMPLE_ROWS)).coerceIn(0, height - 1)
            for (column in 0 until DARK_SAMPLE_COLS) {
                val x = (width * (2 * column + 1) / (2 * DARK_SAMPLE_COLS)).coerceIn(0, width - 1)
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) <= DARK_CHANNEL_MAX &&
                    Color.green(pixel) <= DARK_CHANNEL_MAX &&
                    Color.blue(pixel) <= DARK_CHANNEL_MAX
                ) {
                    dark++
                }
                total++
            }
        }
        return if (total == 0) 0f else dark.toFloat() / total
    }

    private fun secureHint(darkRatio: Float): String =
        "screenshot ${(darkRatio * 100).roundToInt()}% hitam — kemungkinan Lalamove memakai FLAG_SECURE " +
            "sehingga screencap tidak bisa melihat isinya"

    private fun buildTextDump(analysis: OcrAnalysis, lines: List<OcrLine>, collected: CollectedLines): String {
        val builder = StringBuilder()
        builder.append("Teks OCR: ").append(lines.size).append(" baris dari ").append(collected.blockCount).append(" blok")
        if (collected.selfSkipped > 0) {
            builder.append(" (").append(collected.selfSkipped).append(" baris Toast/widget Asisten diabaikan)")
        }
        builder.append('\n')
        if (lines.isEmpty()) return builder.toString().trimEnd()

        val lineHeight = if (analysis.lineHeight > 0) analysis.lineHeight else medianLineHeight(lines)
        var printed = 0
        val inCards = HashSet<OcrLine>()
        for ((index, card) in analysis.cards.withIndex()) {
            inCards.addAll(card.lines)
            builder.append("── Kartu ").append(index + 1).append('/').append(analysis.cards.size)
            val status = analysis.statuses.getOrNull(index)
            if (status != null) builder.append(" • ").append(status)
            builder.append('\n')
            for (line in readingOrder(card.lines, lineHeight)) {
                if (printed >= MAX_DUMP_LINES) break
                appendDumpLine(builder, line)
                printed++
            }
        }
        val outside = lines.filter { it !in inCards }.sortedBy { it.box.top }
        if (outside.isNotEmpty() && printed < MAX_DUMP_LINES) {
            builder.append("── Di luar kartu (header / kartu terpotong)\n")
            for (line in outside) {
                if (printed >= MAX_DUMP_LINES) break
                appendDumpLine(builder, line)
                printed++
            }
        }
        if (printed >= MAX_DUMP_LINES) builder.append("… (daftar dipotong)\n")
        return builder.toString().trimEnd()
    }

    private fun appendDumpLine(builder: StringBuilder, line: OcrLine) {
        builder.append("  y=").append(line.box.top)
            .append(" x=").append(line.box.left)
            .append("  ").append(shorten(line.text.replace('\n', ' '), 70))
            .append('\n')
    }

    private fun expandRect(rect: Rect, margin: Int, width: Int, height: Int): Rect = Rect(
        (rect.left - margin).coerceAtLeast(0),
        (rect.top - margin).coerceAtLeast(0),
        (rect.right + margin).coerceAtMost(width),
        (rect.bottom + margin).coerceAtMost(height)
    )

    private fun medianLineHeight(lines: List<OcrLine>): Int {
        if (lines.isEmpty()) return 8
        val heights = lines.map { it.box.height() }.sorted()
        return heights[heights.size / 2].coerceAtLeast(8)
    }

    private fun medianOf(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    /** Merapikan kesalahan OCR yang umum KHUSUS untuk membaca angka ("IDR", "krn" → km, "2O.000" → 20.000). */
    internal fun normalizeOcrText(raw: String): String {
        var text = ocrIdrRegex.replace(raw, "Rp")
        text = ocrKmFixRegex.replace(text, "$1 km")
        text = ocrSeparatorSpaceRegex.replace(text, "$1$2$3")
        text = ocrNumericTokenRegex.replace(text) { match -> fixDigitConfusion(match.value) }
        return text
    }

    /** Nilai rupiah terbesar di dalam teks, atau null. */
    internal fun fareIn(normalized: String): Int? = rupiahRegex.findAll(normalized)
        .mapNotNull { it.groupValues[1].replace(".", "").replace(",", "").toIntOrNull() }
        .filter { it > 0 }
        .maxOrNull()

    private fun fixDigitConfusion(token: String): String {
        var digits = 0
        var letters = 0
        for (ch in token) {
            if (ch in '0'..'9') {
                digits++
            } else if (ch == 'O' || ch == 'o' || ch == 'I' || ch == 'l' || ch == '|') {
                letters++
            }
        }
        if (digits == 0 || letters == 0) return token
        // Bentuk ribuan ("2O.OOO") pasti angka walau hurufnya lebih banyak; selain itu wajib mayoritas digit.
        if (letters > digits && !ocrGroupedNumberRegex.matches(token)) return token
        val builder = StringBuilder(token.length)
        for (ch in token) {
            builder.append(
                when (ch) {
                    'O', 'o' -> '0'
                    'I', 'l', '|' -> '1'
                    else -> ch
                }
            )
        }
        return builder.toString()
    }

    // ---------------------------------------------------------------------------------------------
    // v9: mesin OCR ML Kit (satu klien untuk seluruh proses)
    // ---------------------------------------------------------------------------------------------

    private object OcrEngine {

        /** Hasil satu kali OCR. [scale] = lebar input OCR ÷ lebar screenshot asli. */
        class Result(val text: Text?, val scale: Float, val error: String?)

        private val directExecutor = Executor { command -> command.run() }

        /** Mencegah OCR bertumpuk: input OCR tetap dipakai ML Kit sampai task benar-benar selesai. */
        private val busy = AtomicBoolean(false)

        @Volatile
        private var client: TextRecognizer? = null

        private fun recognizer(): TextRecognizer {
            client?.let { return it }
            synchronized(this) {
                client?.let { return it }
                val created = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                client = created
                return created
            }
        }

        /**
         * OCR sinkron. ML Kit diberi SALINAN bitmap miliknya sendiri yang baru di-recycle saat task selesai,
         * sehingga pemanggil bebas me-recycle [source] di blok finally walaupun OCR melewati batas waktu.
         */
        fun recognize(source: Bitmap, timeoutMs: Long): Result {
            if (!busy.compareAndSet(false, true)) {
                return Result(null, 1f, "OCR sebelumnya masih berjalan, dilewati")
            }
            var input: Bitmap? = null
            var handedOver = false
            try {
                val targetScale = if (source.width > OCR_MAX_INPUT_WIDTH) {
                    OCR_MAX_INPUT_WIDTH.toFloat() / source.width
                } else {
                    1f
                }
                val prepared = prepareInput(source, targetScale)
                    ?: return Result(null, 1f, "gagal menyiapkan bitmap untuk OCR")
                input = prepared
                val scale = prepared.width.toFloat() / source.width
                val task = recognizer().process(InputImage.fromBitmap(prepared, 0))
                task.addOnCompleteListener(directExecutor) {
                    prepared.recycle()
                    busy.set(false)
                }
                handedOver = true
                val text: Text? = Tasks.await(task, timeoutMs, TimeUnit.MILLISECONDS)
                return if (text == null) {
                    Result(null, scale, "ML Kit mengembalikan hasil kosong")
                } else {
                    Result(text, scale, null)
                }
            } catch (_: TimeoutException) {
                return Result(null, 1f, "OCR melewati batas $timeoutMs ms")
            } catch (e: ExecutionException) {
                return Result(null, 1f, "OCR gagal: ${describe(e.cause ?: e)}")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result(null, 1f, "OCR terinterupsi")
            } catch (t: Throwable) {
                return Result(null, 1f, "OCR error: ${describe(t)}")
            } finally {
                if (!handedOver) {
                    input?.recycle()
                    busy.set(false)
                }
            }
        }

        /** Memuat model ML Kit di latar (tanpa menunggu hasil). */
        fun warmUp() {
            if (client != null) return
            if (!busy.compareAndSet(false, true)) return
            var handedOver = false
            var tiny: Bitmap? = null
            try {
                val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                tiny = bitmap
                bitmap.eraseColor(Color.WHITE)
                val task = recognizer().process(InputImage.fromBitmap(bitmap, 0))
                task.addOnCompleteListener(directExecutor) {
                    bitmap.recycle()
                    busy.set(false)
                }
                handedOver = true
            } catch (_: Throwable) {
            } finally {
                if (!handedOver) {
                    tiny?.recycle()
                    busy.set(false)
                }
            }
        }

        private fun prepareInput(source: Bitmap, scale: Float): Bitmap? {
            return try {
                val copy: Bitmap? = if (scale < 0.999f) {
                    val width = (source.width * scale).roundToInt().coerceAtLeast(32)
                    val height = (source.height * scale).roundToInt().coerceAtLeast(32)
                    Bitmap.createScaledBitmap(source, width, height, true)
                } else {
                    source.copy(Bitmap.Config.ARGB_8888, false)
                }
                when {
                    copy == null -> null
                    copy === source -> source.copy(Bitmap.Config.ARGB_8888, false)
                    else -> copy
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Utilitas teks
    // ---------------------------------------------------------------------------------------------

    /** v9: semua jarak (km & m) diurutkan sesuai posisinya di teks. */
    private fun extractDistancesKm(text: String): List<Float> {
        val found = ArrayList<Pair<Int, Float>>()
        kmRegex.findAll(text).forEach { match ->
            match.groupValues[1].replace(",", ".").toFloatOrNull()?.let { found.add(match.range.first to it) }
        }
        meterRegex.findAll(text).forEach { match ->
            match.groupValues[1].toFloatOrNull()?.let { meters ->
                if (meters in 50f..999f) found.add(match.range.first to meters / 1000f)
            }
        }
        return found.sortedBy { it.first }.map { it.second }
    }

    private fun hasMeterDistance(text: String): Boolean {
        return meterRegex.findAll(text).any { match ->
            val meters = match.groupValues[1].toFloatOrNull()
            meters != null && meters in 50f..999f
        }
    }

    private fun joinTexts(text: String, desc: String): String = when {
        text.isEmpty() -> desc
        desc.isEmpty() || desc == text -> text
        else -> "$text $desc"
    }

    private fun normalizeLabel(lower: String): String =
        lower.trim().trimEnd(':', '-', ' ').replace(whitespaceRegex, " ")

    private fun normalizeForMatch(text: String): String =
        nonAlphaNumRegex.replace(text.lowercase(Locale.ROOT), " ").trim().replace(whitespaceRegex, " ")

    private fun letterCount(text: String): Int = letterRegex.findAll(text).count()

    private fun shorten(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    private fun formatKm(value: Float): String = String.format(Locale.US, "%.1f", value)

    private fun describe(t: Throwable?): String {
        if (t == null) return "-"
        val detail = t.message?.take(160)
        return if (detail.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $detail"
    }

    private fun parseBounds(boundsStr: String): Rect? {
        val match = boundsRegex.find(boundsStr) ?: return null
        val left = match.groupValues[1].toIntOrNull() ?: return null
        val top = match.groupValues[2].toIntOrNull() ?: return null
        val right = match.groupValues[3].toIntOrNull() ?: return null
        val bottom = match.groupValues[4].toIntOrNull() ?: return null
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }
}
