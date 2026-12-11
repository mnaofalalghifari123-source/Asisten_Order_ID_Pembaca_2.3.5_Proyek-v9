package com.assistant.lalamoveauto.pembaca

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class LalamoveAccessibilityService : AccessibilityService() {

    /** Hasil tombol "Tes Baca Layar" di floating widget. */
    class ReadTestOutcome(val toast: String, val summary: String, val detail: String)

    /**
     * Apakah Lalamove Driver sedang tampil di layar, beserta alasannya (untuk log diagnostik).
     * [key] = versi stabil dari [detail] (tanpa angka yang berubah tiap siklus) untuk pembatas tulis log.
     */
    private class Presence(val onScreen: Boolean, val detail: String, val key: String)

    /** Hasil pembacaan lewat Shizuku Shell (OCR ML Kit atau uiautomator). */
    private class ShellRead(
        val evaluation: OrderEvaluation,
        val summary: String,
        val stableKey: String,
        val detail: String,
        /** Screenshot hampir hitam total (indikasi FLAG_SECURE). */
        val blackScreen: Boolean = false
    )

    companion object {
        const val TARGET_PACKAGE = LalamoveLauncher.PACKAGE

        private const val TAG = "LalamoveA11y"
        private const val WATCHER_INTERVAL_MS = 850L
        private const val RECENT_TARGET_EVENT_MS = 8000L
        private const val MIN_READABLE_TEXTS = 3
        private const val SKIP_SUMMARY_MIN_INTERVAL_MS = 1500L

        /** Jeda minimum antar-screenshot OCR saat aksesibilitas kosong (teks < MIN_READABLE_TEXTS). */
        private const val OCR_FAST_INTERVAL_MS = 1500L

        /** Jeda lebih panjang bila aksesibilitas membaca teks tetapi tanpa tarif (isi kartu tersembunyi). */
        private const val OCR_SLOW_INTERVAL_MS = 3500L

        /** Jeda minimum uiautomator dump (cadangan terakhir, hanya bila screencap gagal). */
        private const val SHELL_DUMP_MIN_INTERVAL_MS = 2500L

        private const val FOCUS_CACHE_MS = 3000L
        private const val FOCUS_QUERY_TIMEOUT_MS = 4000L

        /** Tap-kartu cadangan (tanpa tombol terbaca) untuk order yang sama tidak diulang dalam jeda ini. */
        private const val FALLBACK_REPEAT_BLOCK_MS = 45_000L

        /** Log diagnostik yang sama tetap disegarkan (jam diperbarui) paling cepat tiap jeda ini. */
        private const val DIAG_REFRESH_MS = 15_000L

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        private var instanceRef: WeakReference<LalamoveAccessibilityService>? = null

        private val uiHandler = Handler(Looper.getMainLooper())
        private val windowPackageRegex = Regex("""\s([A-Za-z][\w]*(?:\.[\w]+)+)/""")

        /** Jendela sistem yang menutupi aplikasi (fokus bukan milik Lalamove walau mFocusedApp = Lalamove). */
        private val systemWindowMarkers = listOf(
            "NotificationShade", "StatusBar", "Keyguard", "InputMethod", "NavigationBar", "Recents",
            "ShellDropTarget", "VolumeDialog", "GlobalActions", "Application Not Responding", "Application Error"
        )

        /**
         * Tombol "Tes Baca Layar": baca layar SEKARANG (aksesibilitas + screenshot Shizuku + OCR ML Kit)
         * TANPA tap/swipe apa pun, simpan hasilnya ke log diagnostik, lalu panggil [callback] di main thread.
         * Bila layanan aksesibilitas tidak aktif, uji OCR tetap dijalankan langsung dari proses aplikasi.
         */
        fun runReadTest(context: Context, callback: (ReadTestOutcome) -> Unit) {
            val app = context.applicationContext
            val service = instanceRef?.get()
            val handler = service?.worker
            if (service != null && handler != null && isServiceRunning) {
                val posted = handler.post {
                    val outcome = try {
                        service.performReadTest()
                    } catch (t: Throwable) {
                        failureOutcome(t)
                    }
                    persistTest(app, outcome)
                    uiHandler.post { callback(outcome) }
                }
                if (posted) return
            }
            val thread = Thread({
                val outcome = try {
                    standaloneReadTest(app)
                } catch (t: Throwable) {
                    failureOutcome(t)
                }
                persistTest(app, outcome)
                uiHandler.post { callback(outcome) }
            }, "asisten-tes-baca-layar")
            thread.isDaemon = true
            thread.start()
        }

        /** Ukuran layar nyata (px, orientasi saat ini) untuk memetakan koordinat screenshot → `input tap`. */
        @Suppress("DEPRECATION")
        fun displaySize(context: Context): Point? {
            return try {
                val manager = context.getSystemService(DisplayManager::class.java) ?: return null
                val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
                val metrics = DisplayMetrics()
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    Point(metrics.widthPixels, metrics.heightPixels)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }

        /** Area pill floating widget (ikut terekam screenshot) yang harus diabaikan OCR. */
        private fun overlayExcludes(): List<Rect> = listOfNotNull(FloatingWidgetService.overlayScreenBounds)

        /**
         * Jalur utama Shizuku: screenshot → OCR ML Kit. Bitmap SELALU di-recycle di blok finally.
         * @return null bila captureScreenBitmap() gagal (pemanggil boleh mencoba uiautomator).
         */
        private fun captureAndOcr(context: Context, shell: ShizukuShell, rules: OrderRules): ShellRead? {
            val captureStartedAt = SystemClock.elapsedRealtime()
            val bmp = try {
                shell.captureScreenBitmap()
            } catch (t: Throwable) {
                Log.w(TAG, "captureScreenBitmap gagal", t)
                null
            }
            val captureMs = SystemClock.elapsedRealtime() - captureStartedAt
            if (bmp == null) return null
            try {
                val screen = displaySize(context)
                // analyzeBitmapReport = ScreenOrderCheck.analyzeBitmap(bmp, rules) + statistik diagnostik.
                val report = ScreenOrderCheck.analyzeBitmapReport(
                    bmp,
                    rules,
                    screen?.x ?: 0,
                    screen?.y ?: 0,
                    overlayExcludes()
                )
                val outcome = ScreenOrderCheck.describeEvaluation(report.evaluation)
                val summary = "OCR ML Kit: ${report.statsLabel()} • screencap $captureMs ms"
                val detail = buildString {
                    append("Screenshot: ").append(shell.lastCaptureInfo).append('\n')
                    append("OCR: ").append(report.statsLabel()).append('\n')
                    if (report.note.isNotEmpty()) append("Catatan: ").append(report.note).append('\n')
                    append("Hasil: ").append(outcome).append("\n\n")
                    append(report.textDump)
                }
                val key = "ocr|${report.looksSecureBlack}|${report.cardCount}|$outcome"
                return ShellRead(report.evaluation, summary, key, detail, report.looksSecureBlack)
            } finally {
                bmp.recycle()
            }
        }

        /** Uji baca layar saat layanan aksesibilitas TIDAK aktif: hanya screenshot + OCR. */
        private fun standaloneReadTest(context: Context): ReadTestOutcome {
            val rules = OrderRulesStorage.load(context)
            val shell = ShizukuBridge.shell
            val a11yLine = "Aksesibilitas: layanan NONAKTIF"
            if (shell == null) {
                return buildTestOutcome(a11yLine, "Lalamove: tidak dicek", null, "Shizuku Shell belum terhubung")
            }
            val focused = queryFocusedPackage()
            val presence = "Fokus jendela: ${focused ?: "tidak terbaca"}"
            val read = captureAndOcr(context, shell, rules)
            return buildTestOutcome(a11yLine, presence, read, if (read == null) "screencap gagal (${shell.lastCaptureInfo})" else null)
        }

        private fun buildTestOutcome(
            a11yLine: String,
            presenceLine: String,
            read: ShellRead?,
            problem: String?
        ): ReadTestOutcome {
            val time = timeLabel()
            val shellLine = when {
                read != null -> read.summary
                problem != null -> "OCR tidak jalan: $problem"
                else -> "OCR tidak dijalankan"
            }
            val outcome = read?.let { ScreenOrderCheck.describeEvaluation(it.evaluation) } ?: "-"
            val summary = "[$time] TES • $a11yLine → $shellLine ⇒ $outcome"
            val detail = buildString {
                append("Tes Baca Layar ").append(time).append(" (tanpa tap/swipe)\n")
                append(a11yLine).append('\n')
                append(presenceLine).append('\n')
                append(shellLine).append('\n')
                append("Hasil: ").append(outcome)
                if (read != null && read.detail.isNotEmpty()) append("\n\n").append(read.detail)
            }
            val toastBody = when {
                read == null -> "OCR tidak jalan — ${problem ?: "tidak diketahui"}"
                read.blackScreen -> "LAYAR HITAM (FLAG_SECURE?) — screencap tidak melihat isi Lalamove"
                else -> outcome
            }
            val toast = shorten("Asisten Order • Tes Baca Layar: $toastBody", 160)
            return ReadTestOutcome(toast, summary, detail)
        }

        private fun failureOutcome(t: Throwable): ReadTestOutcome {
            val message = "${t.javaClass.simpleName}: ${t.message ?: "-"}"
            return ReadTestOutcome(
                shorten("Asisten Order • Tes Baca Layar gagal: $message", 160),
                "[${timeLabel()}] TES gagal: $message",
                "Tes Baca Layar gagal: $message"
            )
        }

        private fun persistTest(context: Context, outcome: ReadTestOutcome) {
            try {
                OrderRulesStorage.saveScreenDiagnostic(context, outcome.summary, outcome.detail)
            } catch (_: Throwable) {
            }
        }

        /**
         * Paket jendela yang sedang fokus menurut `dumpsys window` (lewat Shizuku Shell), atau null.
         * Jendela sistem tanpa paket (mis. NotificationShade) dilaporkan sebagai "sistem: …".
         */
        private fun queryFocusedPackage(): String? {
            if (!ShizukuBridge.hasPermission()) return null
            val output = try {
                ShizukuBridge.runDirectShellStdout(
                    "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                    FOCUS_QUERY_TIMEOUT_MS
                )
            } catch (_: Throwable) {
                null
            } ?: return null
            return parseFocusedPackage(output)
        }

        /**
         * Prioritas: paket di mCurrentFocus. Bila fokus berupa jendela tanpa paket:
         * - jendela sistem (NotificationShade, keyboard, dll.) → "sistem: …" (Lalamove tertutup);
         * - popup aplikasi (mis. "PopupWindow:…") atau fokus null → pakai mFocusedApp.
         */
        private fun parseFocusedPackage(output: String): String? {
            var focusSeen = false
            var focusPackage: String? = null
            var appPackage: String? = null
            for (raw in output.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("mCurrentFocus=") && !focusSeen) {
                    focusSeen = true
                    focusPackage = windowPackageRegex.find(line)?.groupValues?.get(1)
                    if (focusPackage == null && systemWindowMarkers.any { line.contains(it) }) {
                        return "sistem: " + shorten(line.substringAfter('='), 48)
                    }
                } else if (line.startsWith("mFocusedApp=") && appPackage == null) {
                    appPackage = windowPackageRegex.find(line)?.groupValues?.get(1)
                }
            }
            return focusPackage ?: appPackage
        }

        private fun timeLabel(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

        private fun shorten(text: String, max: Int): String =
            if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null

    // Semua pembacaan layar, panggilan shell Shizuku, OCR, dan gestur berjalan di satu thread latar
    // (bukan main thread) agar aplikasi tidak pernah ANR / "tidak merespons".
    @Volatile
    private var worker: Handler? = null
    private val evaluationQueued = AtomicBoolean(false)

    @Volatile
    private var lastTriggerTimestamp = 0L

    @Volatile
    private var lastTargetEventAt = 0L

    @Volatile
    private var lastShellReadAt = 0L

    @Volatile
    private var lastShellDumpAt = 0L

    @Volatile
    private var lastSkipSavedAt = 0L

    @Volatile
    private var lastSkipSummary = ""

    @Volatile
    private var focusCheckedAt = 0L

    @Volatile
    private var focusIsLalamove = false

    @Volatile
    private var lastFocusLabel = "-"

    @Volatile
    private var lastFallbackSignature = ""

    @Volatile
    private var lastFallbackAt = 0L

    @Volatile
    private var lastDiagKey = ""

    @Volatile
    private var lastDiagSavedAt = 0L

    @Volatile
    private var ocrWarmedUp = false

    private val watcherRunnable = object : Runnable {
        override fun run() {
            val rules = OrderRulesStorage.load(applicationContext)
            if (rules.enabled) {
                ShizukuBridge.ensureBound(applicationContext)
                if (!ocrWarmedUp && ShizukuBridge.shell != null) {
                    ocrWarmedUp = true
                    ScreenOrderCheck.warmUpOcr()
                }
                safeEvaluate(rules)
            }
            worker?.postDelayed(this, WATCHER_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceRunning = true
        instanceRef = WeakReference(this)
        ShizukuBridge.init(applicationContext)

        val thread = HandlerThread("asisten-order-evaluator").also { it.start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        worker = handler
        handler.postDelayed(watcherRunnable, WATCHER_INTERVAL_MS)

        if (ShizukuBridge.hasPermission()) {
            ShizukuBridge.bindService(applicationContext)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != TARGET_PACKAGE) return
        lastTargetEventAt = SystemClock.elapsedRealtime()

        val handler = worker ?: return
        // Gabungkan event yang beruntun menjadi satu evaluasi di thread latar.
        if (evaluationQueued.compareAndSet(false, true)) {
            handler.post {
                evaluationQueued.set(false)
                val rules = OrderRulesStorage.load(applicationContext)
                if (rules.enabled) {
                    safeEvaluate(rules)
                }
            }
        }
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        isServiceRunning = false
        if (instanceRef?.get() === this) instanceRef = null
        worker?.removeCallbacksAndMessages(null)
        worker = null
        workerThread?.quitSafely()
        workerThread = null
        ShizukuBridge.unbindService()
        super.onDestroy()
    }

    private fun safeEvaluate(rules: OrderRules) {
        try {
            evaluateAndTrigger(rules)
        } catch (t: Throwable) {
            Log.w(TAG, "Evaluasi order gagal", t)
        }
    }

    private fun evaluateAndTrigger(rules: OrderRules) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTimestamp < rules.cooldownMs) return

        // Shell aktif: UserService IPC atau Direct Shell (newProcess) — keduanya punya API yang sama.
        val shizuku = ShizukuBridge.shell
        val root = findLalamoveRoot()

        // 1. Pembacaan standar melalui AccessibilityNodeInfo (tetap dicoba lebih dulu).
        var result: OrderEvaluation = if (root != null) {
            ScreenOrderCheck.analyzeAccessibility(root, rules, shizuku)
        } else {
            OrderEvaluation.NoOrderVisible(0, "rootInActiveWindow Lalamove = null")
        }
        val a11yLabel = accessibilityLabel(root, result)
        var shellLabel: String? = null
        var shellKey = ""
        var detail = ""
        var record = result !is OrderEvaluation.NoOrderVisible

        // 2. Jalur UTAMA Shizuku OCR: aksesibilitas kosong (node < MIN_READABLE_TEXTS) — atau terbaca tetapi
        //    tanpa satu pun tarif "Rp" (isi kartu disembunyikan) dengan jeda lebih panjang.
        //    Hanya dijalankan saat Lalamove Driver memang tampil di layar.
        val noOrder = result as? OrderEvaluation.NoOrderVisible
        if (noOrder != null && needsShellRead(noOrder)) {
            val elapsed = SystemClock.elapsedRealtime()
            val interval = if (noOrder.readableTexts < MIN_READABLE_TEXTS) OCR_FAST_INTERVAL_MS else OCR_SLOW_INTERVAL_MS
            if (shizuku == null) {
                if (elapsed - lastShellReadAt >= interval &&
                    lalamovePresence(root, elapsed, allowShellQuery = false).onScreen
                ) {
                    lastShellReadAt = elapsed
                    shellLabel = "OCR tidak bisa jalan: Shizuku Shell belum terhubung"
                    shellKey = "no-shell"
                    record = true
                }
            } else if (elapsed - lastShellReadAt >= interval) {
                lastShellReadAt = elapsed
                val presence = lalamovePresence(root, elapsed, allowShellQuery = true)
                if (presence.onScreen) {
                    val read = readScreenViaShell(shizuku, rules)
                    // Jeda dihitung dari SELESAINYA screenshot+OCR agar CPU sempat istirahat di antara pembacaan.
                    lastShellReadAt = SystemClock.elapsedRealtime()
                    result = read.evaluation
                    shellLabel = read.summary
                    shellKey = read.stableKey
                    detail = read.detail
                } else {
                    shellLabel = "OCR dilewati: Lalamove tidak terdeteksi di layar (${presence.detail})"
                    shellKey = "absent|${presence.key}"
                }
                record = true
            }
        }

        if (record) {
            recordDiagnostic(root != null, a11yLabel, shellLabel, shellKey, result, detail)
        }

        when (result) {
            is OrderEvaluation.Matched -> trigger(result.order, rules)
            is OrderEvaluation.Rejected -> rememberSkip(result)
            is OrderEvaluation.NoOrderVisible -> Unit
        }
    }

    private fun needsShellRead(noOrder: OrderEvaluation.NoOrderVisible): Boolean =
        noOrder.readableTexts < MIN_READABLE_TEXTS || !noOrder.fareSeen

    /**
     * Screenshot Shizuku → OCR ML Kit. `dumpWindowXml()` (uiautomator) HANYA dipakai bila
     * `captureScreenBitmap()` mengembalikan null.
     */
    private fun readScreenViaShell(shell: ShizukuShell, rules: OrderRules): ShellRead {
        val ocr = captureAndOcr(applicationContext, shell, rules)
        if (ocr != null) return ocr

        // 3. Cadangan terakhir: uiautomator dump.
        val captureIssue = shell.lastCaptureInfo
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - lastShellDumpAt < SHELL_DUMP_MIN_INTERVAL_MS) {
            return ShellRead(
                OrderEvaluation.NoOrderVisible(0, "screencap gagal"),
                "screencap gagal ($captureIssue); uiautomator menunggu jeda",
                "cap-fail",
                ""
            )
        }
        lastShellDumpAt = elapsed
        val xml = try {
            shell.dumpWindowXml()
        } catch (_: Throwable) {
            ""
        }
        if (xml.contains(TARGET_PACKAGE)) {
            val evaluation = ScreenOrderCheck.analyzeXml(xml, rules, shell)
            return ShellRead(
                evaluation,
                "screencap gagal ($captureIssue) → uiautomator dump ${xml.length} karakter",
                "xml|${ScreenOrderCheck.describeEvaluation(evaluation)}",
                ""
            )
        }
        val xmlState = if (xml.isEmpty()) "kosong" else "tanpa node Lalamove"
        return ShellRead(
            OrderEvaluation.NoOrderVisible(0, "screencap & uiautomator gagal"),
            "screencap gagal ($captureIssue) • uiautomator $xmlState",
            "cap-xml-fail|$xmlState",
            ""
        )
    }

    /**
     * Lalamove dianggap tampil bila: root aksesibilitas Lalamove ada, ATAU ada event Lalamove dalam
     * [RECENT_TARGET_EVENT_MS] terakhir, ATAU (bila keduanya tidak ada — mis. rootInActiveWindow null)
     * jendela fokus menurut `dumpsys window` lewat Shizuku adalah Lalamove (di-cache [FOCUS_CACHE_MS]).
     */
    private fun lalamovePresence(root: AccessibilityNodeInfo?, elapsed: Long, allowShellQuery: Boolean): Presence {
        if (root != null) return Presence(true, "root aksesibilitas Lalamove", "root")
        val sinceEvent = elapsed - lastTargetEventAt
        if (lastTargetEventAt > 0L && sinceEvent < RECENT_TARGET_EVENT_MS) {
            return Presence(true, "event Lalamove $sinceEvent ms lalu", "event")
        }
        if (!allowShellQuery) return Presence(false, "tanpa root & event Lalamove", "no-signal")
        if (focusCheckedAt > 0L && elapsed - focusCheckedAt < FOCUS_CACHE_MS) {
            return Presence(focusIsLalamove, "fokus jendela (cache): $lastFocusLabel", "focus|$lastFocusLabel")
        }
        val focused = queryFocusedPackage()
        focusCheckedAt = SystemClock.elapsedRealtime()
        focusIsLalamove = focused == TARGET_PACKAGE
        lastFocusLabel = focused ?: "tidak terbaca"
        return Presence(focusIsLalamove, "fokus jendela: $lastFocusLabel", "focus|$lastFocusLabel")
    }

    private fun accessibilityLabel(root: AccessibilityNodeInfo?, result: OrderEvaluation): String = when {
        root == null -> "Aksesibilitas: root Lalamove null"
        result is OrderEvaluation.NoOrderVisible -> "Aksesibilitas: ${result.readableTexts} teks"
        else -> "Aksesibilitas: order terbaca"
    }

    private fun recordDiagnostic(
        hasRoot: Boolean,
        a11yLabel: String,
        shellLabel: String?,
        shellKey: String,
        result: OrderEvaluation,
        detail: String
    ) {
        val outcome = ScreenOrderCheck.describeEvaluation(result)
        val key = "${if (hasRoot) "root" else "-"}|$shellKey|$outcome"
        val elapsed = SystemClock.elapsedRealtime()
        if (key == lastDiagKey && elapsed - lastDiagSavedAt < DIAG_REFRESH_MS) return
        lastDiagKey = key
        lastDiagSavedAt = elapsed

        val core = buildString {
            append(a11yLabel)
            if (shellLabel != null) append(" → ").append(shellLabel)
            append(" ⇒ ").append(outcome)
        }
        val summary = "[${timeLabel()}] $core"
        val fullDetail = if (detail.isEmpty()) summary else "$summary\n\n$detail"
        OrderRulesStorage.saveScreenDiagnostic(applicationContext, summary, fullDetail)
    }

    /** Dijalankan di thread worker (berurutan dengan loop otomatis); tidak pernah melakukan tap/swipe. */
    private fun performReadTest(): ReadTestOutcome {
        val rules = OrderRulesStorage.load(applicationContext)
        val shell = ShizukuBridge.shell
        val root = findLalamoveRoot()
        val a11y: OrderEvaluation = if (root != null) {
            ScreenOrderCheck.analyzeAccessibility(root, rules, null)
        } else {
            OrderEvaluation.NoOrderVisible(0, "rootInActiveWindow Lalamove = null")
        }
        val a11yLine = "${accessibilityLabel(root, a11y)} (${ScreenOrderCheck.describeEvaluation(a11y)})"

        // Paksa cek fokus jendela yang segar untuk tes.
        focusCheckedAt = 0L
        val presence = lalamovePresence(root, SystemClock.elapsedRealtime(), allowShellQuery = shell != null)
        val presenceLine = "Lalamove di layar: ${if (presence.onScreen) "YA" else "TIDAK"} (${presence.detail})"

        if (shell == null) {
            return buildTestOutcome(a11yLine, presenceLine, null, "Shizuku Shell belum terhubung")
        }
        lastShellDumpAt = 0L
        val read = readScreenViaShell(shell, rules)
        return buildTestOutcome(a11yLine, presenceLine, read, null)
    }

    private fun trigger(order: ParsedOrder, rules: OrderRules) {
        val rect = order.actionRect ?: return
        if (!order.actionIsAcceptControl) {
            // Tap-kartu cadangan (OCR tidak menemukan teks tombol): sekali saja per order agar tidak berulang.
            val signature = "${order.fareRupiah}|${order.pickupDistanceKm}|${order.deliveryDistanceKm}"
            val elapsed = SystemClock.elapsedRealtime()
            if (signature == lastFallbackSignature && elapsed - lastFallbackAt < FALLBACK_REPEAT_BLOCK_MS) {
                rememberSkip(
                    OrderEvaluation.Rejected(
                        order,
                        "Kartu ini sudah dibuka; menunggu tombol Ambil/Terima/Geser terbaca"
                    )
                )
                return
            }
            lastFallbackSignature = signature
            lastFallbackAt = elapsed
        }

        lastTriggerTimestamp = System.currentTimeMillis()
        // Tap-kartu cadangan selalu TAP (tidak pernah swipe) agar tidak memicu gestur geser di daftar order.
        val useSwipe = rules.useSwipeGesture && order.actionIsAcceptControl
        GestureExecutor.performAcceptAction(this, rect, useSwipe)

        val message = if (order.actionIsAcceptControl) {
            OrderRulesStorage.saveLastMatchedSummary(applicationContext, order.summary)
            "Asisten Order: order cocok diambil • ${order.summary}"
        } else {
            "Asisten Order: membuka detail kartu (tombol terima belum terbaca) • ${order.summary}"
        }

        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun rememberSkip(result: OrderEvaluation.Rejected) {
        val summary = "${result.reason} • ${result.order.summary}"
        val elapsed = SystemClock.elapsedRealtime()
        if (summary == lastSkipSummary || elapsed - lastSkipSavedAt < SKIP_SUMMARY_MIN_INTERVAL_MS) return
        lastSkipSummary = summary
        lastSkipSavedAt = elapsed
        OrderRulesStorage.saveLastSkippedSummary(applicationContext, summary)
    }

    /**
     * Root jendela Lalamove Driver. Bila jendela aktif adalah overlay/aplikasi lain,
     * cari jendela milik Lalamove dari daftar jendela interaktif.
     */
    private fun findLalamoveRoot(): AccessibilityNodeInfo? {
        val active = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (active?.packageName?.toString() == TARGET_PACKAGE) return active

        val windowList = try {
            windows
        } catch (_: Throwable) {
            null
        } ?: return null

        for (window in windowList) {
            val windowRoot = try {
                window.root
            } catch (_: Throwable) {
                null
            } ?: continue
            if (windowRoot.packageName?.toString() == TARGET_PACKAGE) return windowRoot
        }
        return null
    }
}
