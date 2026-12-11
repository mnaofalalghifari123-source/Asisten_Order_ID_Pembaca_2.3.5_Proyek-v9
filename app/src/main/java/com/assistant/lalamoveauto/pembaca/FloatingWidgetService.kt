package com.assistant.lalamoveauto.pembaca

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

/**
 * Floating widget overlay (pill) di atas Lalamove Driver.
 *
 * Urutan aman untuk Android 14/15 (targetSdk 35):
 * 1. startForeground() SELALU dipanggil lebih dulu di onStartCommand (wajib setelah startForegroundService),
 *    dengan tipe FOREGROUND_SERVICE_TYPE_SPECIAL_USE yang sama dengan manifest.
 * 2. Layout overlay di-inflate memakai ContextThemeWrapper bertema aplikasi (Service tidak punya tema AppCompat,
 *    inilah penyebab crash "Failed to resolve attribute" pada v5).
 * 3. Semua langkah dibungkus try-catch(Throwable). Bila gagal: Toast penjelasan + overlay otomatis dimatikan
 *    (commit sinkron) sehingga tidak pernah terjadi crash loop saat aplikasi dibuka ulang.
 *
 * v9: tombol ikon pindai = "Tes Baca Layar" (screenshot Shizuku + OCR ML Kit tanpa tap/swipe), dan posisi
 * pill di layar dipublikasikan ke [overlayScreenBounds] agar OCR tidak membaca teks pill ini sendiri.
 */
class FloatingWidgetService : Service() {

    fun interface StateListener {
        fun onOverlayStateChanged(running: Boolean, error: String?)
    }

    companion object {
        private const val TAG = "FloatingWidget"
        private const val CHANNEL_ID = "asisten_order_overlay_channel"
        private const val NOTIFICATION_ID = 2341
        private const val ACTION_START = "com.assistant.lalamoveauto.pembaca.action.OVERLAY_START"
        private const val ACTION_STOP = "com.assistant.lalamoveauto.pembaca.action.OVERLAY_STOP"
        private const val REQUEST_OPEN_APP = 10
        private const val REQUEST_OPEN_LALAMOVE = 11
        private const val REQUEST_STOP = 12

        @Volatile
        var isOverlayRunning: Boolean = false
            private set

        /** True sejak start() dipanggil sampai overlay tampil/gagal. Dipakai penangan crash global. */
        @Volatile
        var isOverlayStarting: Boolean = false
            private set

        /** Pesan kegagalan terakhir (null bila sukses). */
        @Volatile
        var lastError: String? = null
            private set

        /**
         * v9: posisi pill di layar (px, koordinat layar) — null bila widget tidak tampil.
         * Dipakai OCR (LalamoveAccessibilityService) untuk mengabaikan teks pill di screenshot.
         */
        @Volatile
        var overlayScreenBounds: Rect? = null
            private set

        private val mainHandler = Handler(Looper.getMainLooper())
        private val stateListeners = CopyOnWriteArraySet<StateListener>()

        fun addStateListener(listener: StateListener) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: StateListener) {
            stateListeners.remove(listener)
        }

        /**
         * Menyalakan overlay. Tidak pernah melempar exception.
         * @return false bila gagal (Toast sudah ditampilkan dan saklar overlay sudah dimatikan otomatis).
         */
        fun start(context: Context): Boolean {
            val app = context.applicationContext
            if (!Settings.canDrawOverlays(app)) {
                reportFailure(app, "Izin \"Tampilkan di atas aplikasi lain\" belum aktif. Floating widget dimatikan.")
                return false
            }
            isOverlayStarting = true
            return try {
                val intent = Intent(app, FloatingWidgetService::class.java).setAction(ACTION_START)
                ContextCompat.startForegroundService(app, intent)
                true
            } catch (t: Throwable) {
                reportFailure(app, describeStartError(t))
                false
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            isOverlayStarting = false
            try {
                app.stopService(Intent(app, FloatingWidgetService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "stopService gagal", t)
            }
        }

        internal fun describeStartError(t: Throwable): String {
            val name = t.javaClass.name
            val detail = t.message?.take(160).orEmpty()
            return when {
                name == "android.app.ForegroundServiceStartNotAllowedException" ->
                    "Android menolak menyalakan layanan widget dari latar belakang. Buka aplikasi lalu aktifkan ulang saklar widget."
                name == "android.app.MissingForegroundServiceTypeException" ||
                    name == "android.app.InvalidForegroundServiceTypeException" ->
                    "Tipe layanan latar depan ditolak sistem ($detail)."
                t is SecurityException ->
                    "Izin layanan latar depan ditolak sistem: $detail"
                t is WindowManager.BadTokenException ->
                    "Izin overlay ditolak saat menampilkan widget: $detail"
                t is IllegalStateException ->
                    "Sistem menolak memulai layanan widget: $detail"
                else ->
                    "Gagal menyalakan widget (${t.javaClass.simpleName}): $detail"
            }
        }

        internal fun reportFailure(context: Context, message: String) {
            Log.w(TAG, message)
            lastError = message
            isOverlayRunning = false
            isOverlayStarting = false
            try {
                OrderRulesStorage.setOverlayEnabledNow(context, false)
            } catch (_: Throwable) {
            }
            mainHandler.post {
                try {
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                }
            }
            notifyStateChanged()
        }

        internal fun markRunning() {
            isOverlayRunning = true
            isOverlayStarting = false
            lastError = null
            notifyStateChanged()
        }

        internal fun markStopped() {
            isOverlayRunning = false
            isOverlayStarting = false
            overlayScreenBounds = null
            notifyStateChanged()
        }

        internal fun updateOverlayBounds(bounds: Rect?) {
            overlayScreenBounds = bounds
        }

        private fun notifyStateChanged() {
            val running = isOverlayRunning
            val error = lastError
            mainHandler.post {
                for (listener in stateListeners) {
                    try {
                        listener.onOverlayStateChanged(running, error)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private val serviceHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var txtToggle: TextView? = null
    private var txtMode: TextView? = null
    private var pulseView: View? = null
    private var btnTestRead: ImageButton? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var listenersRegistered = false
    private var readTestRunning = false

    private val shizukuListener = ShizukuBridge.ConnectionListener { _, _ ->
        serviceHandler.post { refreshPillUi() }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == OrderRulesStorage.KEY_ENABLED) {
            serviceHandler.post { refreshPillUi() }
        }
    }

    /** Ukuran pill bisa berubah (mis. teks AUTO: ON/OFF) → perbarui area yang diabaikan OCR. */
    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        publishOverlayBounds()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Tetap penuhi kontrak foreground bila (secara teori) dipanggil via startForegroundService.
            promoteToForeground()
            OrderRulesStorage.setOverlayEnabledNow(applicationContext, false)
            shutdown()
            return START_NOT_STICKY
        }

        // 1) Foreground dulu — wajib setelah startForegroundService().
        val foregroundError = promoteToForeground()
        if (foregroundError != null) {
            failAndStop(foregroundError)
            return START_NOT_STICKY
        }

        // 2) Izin overlay bisa dicabut kapan saja.
        if (!Settings.canDrawOverlays(this)) {
            failAndStop("Izin \"Tampilkan di atas aplikasi lain\" dicabut. Floating widget dimatikan.")
            return START_NOT_STICKY
        }

        // 3) Pasang overlay sekali saja.
        if (floatingView == null) {
            val overlayError = setupFloatingOverlay()
            if (overlayError != null) {
                failAndStop(overlayError)
                return START_NOT_STICKY
            }
        } else {
            refreshPillUi()
        }

        markRunning()
        // NOT_STICKY: jangan biarkan sistem menghidupkan ulang service dari latar belakang
        // (di Android 15 itu memicu ForegroundServiceStartNotAllowedException).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        removeOverlay()
        markStopped()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Foreground & notifikasi
    // ---------------------------------------------------------------------------------------------

    /** @return null bila sukses, atau pesan error yang jelas bila gagal. */
    private fun promoteToForeground(): String? {
        return try {
            ensureNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            null
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground gagal", t)
            describeStartError(t)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Kontrol Mengambang Asisten Order ID",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Notifikasi wajib agar floating widget tetap berjalan di atas Lalamove Driver."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        val openAppIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openAppPending = PendingIntent.getActivity(this, REQUEST_OPEN_APP, openAppIntent, piFlags)

        val stopIntent = Intent(this, FloatingWidgetService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, REQUEST_STOP, stopIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Asisten Order ID aktif")
            .setContentText("Widget mengambang siap memantau Lalamove Driver.")
            .setContentIntent(openAppPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setColor(ContextCompat.getColor(this, R.color.brand_orange))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Tutup Widget", stopPending)

        val lalamoveIntent = try {
            packageManager.getLaunchIntentForPackage(LalamoveLauncher.PACKAGE)
        } catch (_: Throwable) {
            null
        }
        if (lalamoveIntent != null) {
            lalamoveIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val lalamovePending = PendingIntent.getActivity(this, REQUEST_OPEN_LALAMOVE, lalamoveIntent, piFlags)
            builder.addAction(0, "Buka Lalamove", lalamovePending)
        }
        return builder.build()
    }

    // ---------------------------------------------------------------------------------------------
    // Overlay
    // ---------------------------------------------------------------------------------------------

    /** @return null bila sukses, atau pesan error yang jelas bila gagal. */
    private fun setupFloatingOverlay(): String? {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return "WindowManager tidak tersedia di perangkat ini."
        var addedView: View? = null
        return try {
            // Service tidak memiliki tema AppCompat/Material → wajib dibungkus ContextThemeWrapper.
            val themedContext = ContextThemeWrapper(this, R.style.Theme_AsistenOrderID_Overlay)
            val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_floating_widget, null, false)

            val toggle = view.findViewById<TextView>(R.id.txtFloatingToggle)
            val mode = view.findViewById<TextView>(R.id.txtFloatingMode)
            val pulse = view.findViewById<View>(R.id.viewFloatingPulse)
            val btnLalamove = view.findViewById<TextView>(R.id.btnFloatingOpenLalamove)
            val btnTest = view.findViewById<ImageButton>(R.id.btnFloatingTestRead)
            val btnOpenApp = view.findViewById<ImageButton>(R.id.btnFloatingOpenApp)

            toggle.setOnClickListener { toggleAutomation() }
            btnLalamove.setOnClickListener { LalamoveLauncher.open(applicationContext) }
            btnTest.setOnClickListener { runScreenReadTest() }
            btnOpenApp.setOnClickListener { openSettingsScreen() }

            val params = buildLayoutParams()
            view.setOnTouchListener(DragTouchListener(params))

            wm.addView(view, params)
            addedView = view

            windowManager = wm
            floatingView = view
            txtToggle = toggle
            txtMode = mode
            pulseView = pulse
            btnTestRead = btnTest

            view.addOnLayoutChangeListener(layoutChangeListener)
            ShizukuBridge.addConnectionListener(shizukuListener)
            OrderRulesStorage.registerListener(applicationContext, prefsListener)
            listenersRegistered = true

            refreshPillUi()
            publishOverlayBounds()
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal memasang overlay", t)
            if (addedView != null) {
                try {
                    wm.removeView(addedView)
                } catch (_: Throwable) {
                }
            }
            floatingView = null
            if (t is WindowManager.BadTokenException || t is SecurityException) {
                describeStartError(t)
            } else {
                "Gagal menampilkan widget mengambang (${t.javaClass.simpleName}): ${t.message?.take(160) ?: "-"}"
            }
        }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val metrics = resources.displayMetrics
        val saved = OrderRulesStorage.getOverlayPosition(this)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (saved?.first ?: (16 * metrics.density).toInt()).coerceAtLeast(0)
            y = (saved?.second ?: (metrics.heightPixels * 0.28f).toInt()).coerceAtLeast(0)
            windowAnimations = android.R.style.Animation_Toast
        }
    }

    private fun removeOverlay() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (listenersRegistered) {
            ShizukuBridge.removeConnectionListener(shizukuListener)
            OrderRulesStorage.unregisterListener(applicationContext, prefsListener)
            listenersRegistered = false
        }
        val view = floatingView
        if (view != null) {
            try {
                view.removeOnLayoutChangeListener(layoutChangeListener)
            } catch (_: Throwable) {
            }
            try {
                windowManager?.removeView(view)
            } catch (_: Throwable) {
            }
        }
        floatingView = null
        txtToggle = null
        txtMode = null
        pulseView = null
        btnTestRead = null
        updateOverlayBounds(null)
    }

    /** Simpan posisi pill di layar (setelah layout/geser) untuk dikecualikan dari OCR. */
    private fun publishOverlayBounds() {
        val view = floatingView ?: return
        view.post {
            if (floatingView !== view || !view.isAttachedToWindow) return@post
            val width = view.width
            val height = view.height
            if (width <= 0 || height <= 0) return@post
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            updateOverlayBounds(Rect(location[0], location[1], location[0] + width, location[1] + height))
        }
    }

    private fun failAndStop(message: String) {
        reportFailure(applicationContext, message)
        shutdown()
    }

    private fun shutdown() {
        removeOverlay()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        markStopped()
        stopSelf()
    }

    // ---------------------------------------------------------------------------------------------
    // Aksi tombol pill
    // ---------------------------------------------------------------------------------------------

    private fun toggleAutomation() {
        val nextState = !OrderRulesStorage.load(applicationContext).enabled
        OrderRulesStorage.setEnabled(applicationContext, nextState)
        refreshPillUi()
        val message = when {
            nextState && !LalamoveAccessibilityService.isServiceRunning ->
                "Otomasi AKTIF, tetapi Layanan Aksesibilitas belum menyala sehingga order belum bisa dibaca."
            nextState -> "Otomasi Order AKTIF"
            else -> "Otomasi Order NONAKTIF"
        }
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * v9 "Tes Baca Layar": screenshot Shizuku + OCR ML Kit atas layar saat ini (biasanya Lalamove di bawah
     * pill), TANPA tap/swipe. Hasil singkat tampil sebagai Toast; detail lengkap tersimpan di
     * "Diagnostik Baca Layar" pada layar utama aplikasi.
     *
     * Sengaja tidak ada Toast sebelum screenshot, agar Toast tidak menutupi tombol Lalamove di bagian bawah.
     */
    private fun runScreenReadTest() {
        if (readTestRunning) {
            Toast.makeText(applicationContext, "Asisten Order: Tes Baca Layar masih berjalan…", Toast.LENGTH_SHORT).show()
            return
        }
        readTestRunning = true
        btnTestRead?.alpha = 0.4f
        btnTestRead?.isEnabled = false
        try {
            LalamoveAccessibilityService.runReadTest(applicationContext) { outcome ->
                readTestRunning = false
                btnTestRead?.alpha = 1f
                btnTestRead?.isEnabled = true
                try {
                    Toast.makeText(applicationContext, outcome.toast, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            readTestRunning = false
            btnTestRead?.alpha = 1f
            btnTestRead?.isEnabled = true
            Toast.makeText(
                applicationContext,
                "Asisten Order: Tes Baca Layar gagal dimulai (${t.javaClass.simpleName})",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openSettingsScreen() {
        try {
            val intent = Intent(applicationContext, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(
                applicationContext,
                "Gagal membuka pengaturan: ${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun refreshPillUi() {
        val toggle = txtToggle ?: return
        val enabled = OrderRulesStorage.load(applicationContext).enabled
        toggle.text = if (enabled) "AUTO: ON" else "AUTO: OFF"
        toggle.setBackgroundResource(if (enabled) R.drawable.bg_status_badge else R.drawable.bg_status_badge_off)
        updatePulse(enabled)

        txtMode?.let { mode ->
            val shellReady = ShizukuBridge.isConnected()
            mode.text = if (shellReady) "SHZ" else "ACC"
            mode.setTextColor(
                ContextCompat.getColor(this, if (shellReady) R.color.accent_cyan else R.color.text_secondary)
            )
        }
    }

    private fun updatePulse(enabled: Boolean) {
        val dot = pulseView ?: return
        if (enabled) {
            dot.setBackgroundResource(R.drawable.bg_pulse_dot_on)
            if (pulseAnimator == null && ValueAnimator.areAnimatorsEnabled()) {
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    dot,
                    PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.35f),
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.4f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.4f)
                ).apply {
                    duration = 900L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            pulseAnimator?.cancel()
            pulseAnimator = null
            dot.alpha = 1f
            dot.scaleX = 1f
            dot.scaleY = 1f
            dot.setBackgroundResource(R.drawable.bg_pulse_dot_off)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Geser (drag) pill
    // ---------------------------------------------------------------------------------------------

    private inner class DragTouchListener(
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private val touchSlop = 8f * resources.displayMetrics.density
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    // Wajib true agar ACTION_MOVE berikutnya diterima (bug drag di v5).
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = clamp(startX + dx.toInt(), resources.displayMetrics.widthPixels - v.width)
                        params.y = clamp(startY + dy.toInt(), resources.displayMetrics.heightPixels - v.height)
                        try {
                            windowManager?.updateViewLayout(v, params)
                        } catch (_: Throwable) {
                        }
                        publishOverlayBounds()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        OrderRulesStorage.saveOverlayPosition(applicationContext, params.x, params.y)
                        publishOverlayBounds()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                    dragging = false
                    return true
                }
            }
            return false
        }

        private fun clamp(value: Int, max: Int): Int = value.coerceIn(0, max.coerceAtLeast(0))
    }
}
