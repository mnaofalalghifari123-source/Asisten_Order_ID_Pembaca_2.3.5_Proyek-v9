package com.assistant.lalamoveauto.pembaca

import android.content.Context
import android.content.SharedPreferences

object OrderRulesStorage {
    // Nama file preferensi sengaja TIDAK diganti di v2.3.5 agar semua pengaturan & filter lama tetap terbawa.
    private const val PREF_NAME = "asisten_order_id_234_prefs"

    const val KEY_ENABLED = "enabled"
    const val KEY_OVERLAY = "floating_overlay_enabled"
    const val KEY_LAST_MATCH = "last_matched_summary"
    const val KEY_LAST_SKIP = "last_skipped_summary"
    const val KEY_SEARAH_ENABLED = "searah_enabled"
    const val KEY_SEARAH_KEYWORDS = "searah_keywords"

    /** v9: ringkasan diagnostik baca layar terakhir (aksesibilitas / OCR ML Kit / tes). */
    const val KEY_SCREEN_DIAG = "screen_read_diagnostic"

    private const val KEY_MIN_FARE = "min_fare"
    private const val KEY_MAX_PICKUP = "max_pickup_dist"
    private const val KEY_MIN_DIST = "min_delivery_dist"
    private const val KEY_MAX_DIST = "max_delivery_dist"
    private const val KEY_PAYMENT = "payment_filter"
    private const val KEY_SERVICE_TIER = "service_tier_filter"
    private const val KEY_VEHICLE = "vehicle_filter"
    private const val KEY_SWIPE = "use_swipe"
    private const val KEY_COOLDOWN = "cooldown_ms"
    private const val KEY_OVERLAY_X = "overlay_pos_x"
    private const val KEY_OVERLAY_Y = "overlay_pos_y"
    private const val KEY_CRASH_NOTE = "overlay_crash_note"
    private const val KEY_SCREEN_DIAG_DETAIL = "screen_read_diagnostic_detail"

    private const val DEFAULT_LAST_MATCH = "Belum ada order diambil"
    private const val DEFAULT_LAST_SKIP = "Belum ada order yang dilewati"
    private const val DEFAULT_SCREEN_DIAG =
        "Belum ada pembacaan layar. Buka Lalamove Driver dengan otomasi aktif, atau ketuk ikon pindai " +
            "(Tes Baca Layar) di floating widget saat Lalamove tampil."
    private const val DEFAULT_SCREEN_DIAG_DETAIL =
        "Belum ada detail. Log ini terisi otomatis saat aplikasi membaca layar Lalamove Driver " +
            "(aksesibilitas, lalu screenshot Shizuku + OCR ML Kit), atau saat tombol Tes Baca Layar ditekan."

    private const val MAX_DIAG_SUMMARY_CHARS = 600
    private const val MAX_DIAG_DETAIL_CHARS = 8000

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): OrderRules {
        val prefs = prefs(context)
        val maxPickup = prefs.getFloat(KEY_MAX_PICKUP, 5.0f).coerceIn(1.0f, 5.0f)
        val minDist = prefs.getFloat(KEY_MIN_DIST, 1.0f).coerceIn(1.0f, 40.0f)
        val maxDist = prefs.getFloat(KEY_MAX_DIST, 40.0f).coerceIn(minDist, 40.0f)

        return OrderRules(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            minFareRupiah = prefs.getInt(KEY_MIN_FARE, 15000).coerceAtLeast(0),
            maxPickupDistanceKm = maxPickup,
            minDeliveryDistanceKm = minDist,
            maxDeliveryDistanceKm = maxDist,
            paymentFilter = PaymentFilter.fromCode(prefs.getInt(KEY_PAYMENT, PaymentFilter.ALL.code)),
            serviceTierFilter = ServiceTierFilter.fromCode(prefs.getInt(KEY_SERVICE_TIER, ServiceTierFilter.ALL.code)),
            vehicleFilter = VehicleFilter.fromCode(prefs.getInt(KEY_VEHICLE, VehicleFilter.ALL.code)),
            useSwipeGesture = prefs.getBoolean(KEY_SWIPE, true),
            floatingOverlayEnabled = prefs.getBoolean(KEY_OVERLAY, false),
            cooldownMs = prefs.getLong(KEY_COOLDOWN, 2200L).coerceAtLeast(1000L),
            searahEnabled = prefs.getBoolean(KEY_SEARAH_ENABLED, false),
            searahKeywords = SearahKeywords.parse(prefs.getString(KEY_SEARAH_KEYWORDS, ""))
        )
    }

    fun save(context: Context, rules: OrderRules) {
        val safePickup = rules.maxPickupDistanceKm.coerceIn(1.0f, 5.0f)
        val safeMin = rules.minDeliveryDistanceKm.coerceIn(1.0f, 40.0f)
        val safeMax = rules.maxDeliveryDistanceKm.coerceIn(safeMin, 40.0f)
        val cleanKeywords = SearahKeywords.parse(SearahKeywords.format(rules.searahKeywords))

        prefs(context).edit()
            .putBoolean(KEY_ENABLED, rules.enabled)
            .putInt(KEY_MIN_FARE, rules.minFareRupiah.coerceAtLeast(0))
            .putFloat(KEY_MAX_PICKUP, safePickup)
            .putFloat(KEY_MIN_DIST, safeMin)
            .putFloat(KEY_MAX_DIST, safeMax)
            .putInt(KEY_PAYMENT, rules.paymentFilter.code)
            .putInt(KEY_SERVICE_TIER, rules.serviceTierFilter.code)
            .putInt(KEY_VEHICLE, rules.vehicleFilter.code)
            .putBoolean(KEY_SWIPE, rules.useSwipeGesture)
            .putBoolean(KEY_OVERLAY, rules.floatingOverlayEnabled)
            .putLong(KEY_COOLDOWN, rules.cooldownMs.coerceAtLeast(1000L))
            .putBoolean(KEY_SEARAH_ENABLED, rules.searahEnabled)
            .putString(KEY_SEARAH_KEYWORDS, SearahKeywords.format(cleanKeywords))
            .apply()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun setOverlayEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_OVERLAY, enabled)
            .apply()
    }

    /**
     * Versi sinkron (commit) dari [setOverlayEnabled]. Dipakai di jalur kegagalan/crash agar nilai
     * benar-benar tertulis ke disk sebelum proses berhenti, sehingga tidak terjadi crash loop.
     */
    fun setOverlayEnabledNow(context: Context, enabled: Boolean): Boolean {
        return prefs(context).edit()
            .putBoolean(KEY_OVERLAY, enabled)
            .commit()
    }

    fun isOverlayEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OVERLAY, false)

    fun saveLastMatchedSummary(context: Context, summary: String) {
        prefs(context).edit()
            .putString(KEY_LAST_MATCH, summary)
            .apply()
    }

    fun getLastMatchedSummary(context: Context): String {
        return prefs(context).getString(KEY_LAST_MATCH, DEFAULT_LAST_MATCH) ?: DEFAULT_LAST_MATCH
    }

    fun saveLastSkippedSummary(context: Context, summary: String) {
        prefs(context).edit()
            .putString(KEY_LAST_SKIP, summary)
            .apply()
    }

    fun getLastSkippedSummary(context: Context): String {
        return prefs(context).getString(KEY_LAST_SKIP, DEFAULT_LAST_SKIP) ?: DEFAULT_LAST_SKIP
    }

    /**
     * v9: menyimpan log diagnostik baca layar. [summary] tampil ringkas di MainActivity; [detail] (termasuk
     * daftar teks hasil OCR per kartu) tampil saat ringkasan diketuk dan bisa disalin.
     */
    fun saveScreenDiagnostic(context: Context, summary: String, detail: String) {
        prefs(context).edit()
            .putString(KEY_SCREEN_DIAG, summary.take(MAX_DIAG_SUMMARY_CHARS))
            .putString(KEY_SCREEN_DIAG_DETAIL, detail.take(MAX_DIAG_DETAIL_CHARS))
            .apply()
    }

    fun getScreenDiagnostic(context: Context): String {
        return prefs(context).getString(KEY_SCREEN_DIAG, DEFAULT_SCREEN_DIAG) ?: DEFAULT_SCREEN_DIAG
    }

    fun getScreenDiagnosticDetail(context: Context): String {
        return prefs(context).getString(KEY_SCREEN_DIAG_DETAIL, DEFAULT_SCREEN_DIAG_DETAIL)
            ?: DEFAULT_SCREEN_DIAG_DETAIL
    }

    fun saveOverlayPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit()
            .putInt(KEY_OVERLAY_X, x)
            .putInt(KEY_OVERLAY_Y, y)
            .apply()
    }

    fun getOverlayPosition(context: Context): Pair<Int, Int>? {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_OVERLAY_X) || !prefs.contains(KEY_OVERLAY_Y)) return null
        return prefs.getInt(KEY_OVERLAY_X, 0) to prefs.getInt(KEY_OVERLAY_Y, 0)
    }

    /** Catatan crash disimpan sinkron (commit) dari penangan crash global. */
    fun saveCrashNote(context: Context, note: String) {
        prefs(context).edit()
            .putString(KEY_CRASH_NOTE, note.take(600))
            .commit()
    }

    /** Mengambil lalu menghapus catatan crash terakhir (null bila tidak ada). */
    fun consumeCrashNote(context: Context): String? {
        val prefs = prefs(context)
        val note = prefs.getString(KEY_CRASH_NOTE, null)
        if (note != null) {
            prefs.edit().remove(KEY_CRASH_NOTE).apply()
        }
        return note
    }

    fun registerListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
