package com.assistant.lalamoveauto.pembaca

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.assistant.lalamoveauto.pembaca.databinding.ActivityMainBinding
import com.assistant.lalamoveauto.pembaca.ui.GlowClock
import com.assistant.lalamoveauto.pembaca.ui.PulseDotView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }

    private lateinit var binding: ActivityMainBinding
    private val shizukuPermissionRequestCode = 2340

    /** true saat UI diubah dari kode, agar listener saklar tidak ikut terpicu. */
    private var suppressUiCallbacks = false

    /** Pengguna menyalakan saklar overlay tetapi harus memberi izin overlay dulu. */
    private var pendingOverlayEnable = false

    /** Tampilkan Toast hasil koneksi Shizuku hanya bila pengguna yang memintanya. */
    private var userRequestedShizukuConnect = false

    private var lalamoveInstalled = false
    private var shizukuListenerRegistered = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast(
                    "Izin notifikasi ditolak. Widget tetap berjalan, tetapi notifikasi layanannya tidak tampil.",
                    long = true
                )
            }
            startOverlayService()
        }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == shizukuPermissionRequestCode) {
                runOnUiThread {
                    onShizukuPermissionResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
        }

    /** Dipicu langsung saat onServiceConnected / onServiceDisconnected / gagal / timeout. */
    private val shizukuConnectionListener = ShizukuBridge.ConnectionListener { state, message ->
        runOnUiThread { onShizukuStateChanged(state, message) }
    }

    private val overlayStateListener = FloatingWidgetService.StateListener { _, _ ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                syncSwitchesFromStorage()
                refreshStatuses()
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                syncSwitchesFromStorage()
                refreshStatuses()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        applyWindowInsets()

        ShizukuBridge.init(applicationContext)
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            shizukuListenerRegistered = true
        } catch (_: Throwable) {
        }

        lalamoveInstalled = LalamoveLauncher.isInstalled(this)
        loadSavedRulesToUi()
        setupListeners()
        refreshStatuses()

        if (savedInstanceState == null) {
            playEntranceAnimation()
        }
        showCrashNoteIfAny()
    }

    override fun onStart() {
        super.onStart()
        GlowClock.setPaused(false)
        ShizukuBridge.addConnectionListener(shizukuConnectionListener)
        FloatingWidgetService.addStateListener(overlayStateListener)
        OrderRulesStorage.registerListener(this, prefsListener)
    }

    override fun onResume() {
        super.onResume()
        lalamoveInstalled = LalamoveLauncher.isInstalled(this)

        if (ShizukuBridge.hasPermission()) {
            ShizukuBridge.bindService(applicationContext)
        }
        syncSwitchesFromStorage()

        if (pendingOverlayEnable) {
            pendingOverlayEnable = false
            if (Settings.canDrawOverlays(this)) {
                beginEnableOverlay()
            } else {
                toast("Izin \"Tampilkan di atas aplikasi lain\" belum diberikan, widget tetap mati.", long = true)
            }
        } else {
            autoRestoreOverlay()
        }
        refreshStatuses()
    }

    override fun onStop() {
        ShizukuBridge.removeConnectionListener(shizukuConnectionListener)
        FloatingWidgetService.removeStateListener(overlayStateListener)
        OrderRulesStorage.unregisterListener(this, prefsListener)
        GlowClock.setPaused(true)
        super.onStop()
    }

    override fun onDestroy() {
        if (shizukuListenerRegistered) {
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            } catch (_: Throwable) {
            }
            shizukuListenerRegistered = false
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Setup UI
    // ---------------------------------------------------------------------------------------------

    /** Android 15 (targetSdk 35) memaksa edge-to-edge: beri padding sesuai status bar, nav bar & keyboard. */
    private fun applyWindowInsets() {
        val scroll = binding.scrollContent
        val baseLeft = scroll.paddingLeft
        val baseTop = scroll.paddingTop
        val baseRight = scroll.paddingRight
        val baseBottom = scroll.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val keyboardVisible = ime.bottom > bars.bottom

            scroll.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + if (keyboardVisible) 0 else bars.bottom
            )
            val params = scroll.layoutParams as ViewGroup.MarginLayoutParams
            val newBottomMargin = if (keyboardVisible) ime.bottom else 0
            if (params.bottomMargin != newBottomMargin) {
                params.bottomMargin = newBottomMargin
                scroll.layoutParams = params
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun loadSavedRulesToUi() {
        val rules = OrderRulesStorage.load(this)
        withSuppressedCallbacks {
            binding.switchEnableService.isChecked = rules.enabled
            binding.switchFloatingOverlay.isChecked = rules.floatingOverlayEnabled
            binding.editMinFare.setText(rules.minFareRupiah.toString())
            binding.editMaxPickupDistance.setText(rules.maxPickupDistanceKm.toString())
            binding.editMinDistance.setText(rules.minDeliveryDistanceKm.toString())
            binding.editMaxDistance.setText(rules.maxDeliveryDistanceKm.toString())

            when (rules.paymentFilter) {
                PaymentFilter.ALL -> binding.radioPaymentAll.isChecked = true
                PaymentFilter.CASH_ONLY -> binding.radioPaymentCash.isChecked = true
                PaymentFilter.NON_CASH_ONLY -> binding.radioPaymentNonCash.isChecked = true
            }

            when (rules.serviceTierFilter) {
                ServiceTierFilter.ALL -> binding.radioServiceAll.isChecked = true
                ServiceTierFilter.PRIORITY -> binding.radioServicePriority.isChecked = true
                ServiceTierFilter.REGULAR -> binding.radioServiceRegular.isChecked = true
                ServiceTierFilter.POOLING -> binding.radioServicePooling.isChecked = true
            }

            when (rules.vehicleFilter) {
                VehicleFilter.ALL -> binding.radioVehicleAll.isChecked = true
                VehicleFilter.MOTOR -> binding.radioVehicleMotor.isChecked = true
                VehicleFilter.MOBIL -> binding.radioVehicleMobil.isChecked = true
                VehicleFilter.VAN -> binding.radioVehicleVan.isChecked = true
                VehicleFilter.PICKUP -> binding.radioVehiclePickup.isChecked = true
            }

            binding.switchUseSwipe.isChecked = rules.useSwipeGesture
            binding.switchSearahFilter.isChecked = rules.searahEnabled
            binding.editSearahKeywords.setText(SearahKeywords.format(rules.searahKeywords))
        }
        updateSearahPreview()
    }

    private fun setupListeners() {
        binding.btnOpenLalamove.setOnClickListener {
            LalamoveLauncher.open(this)
        }

        binding.btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }

        binding.btnRequestShizuku.setOnClickListener {
            onShizukuButtonClicked()
        }

        binding.switchFloatingOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            if (isChecked) beginEnableOverlay() else disableOverlay()
        }

        binding.switchEnableService.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            saveRulesFromUi(showToast = false)
            if (isChecked && !LalamoveAccessibilityService.isServiceRunning) {
                toast(
                    "Otomasi aktif, tetapi Layanan Aksesibilitas belum menyala. Aktifkan agar order bisa dibaca.",
                    long = true
                )
            }
        }

        binding.switchSearahFilter.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            validateSearahField(showErrorIfEmpty = isChecked)
            saveRulesFromUi(showToast = false)
            toast(if (isChecked) "Filter Orderan Searah AKTIF" else "Filter Orderan Searah NONAKTIF")
        }

        binding.editSearahKeywords.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            }

            override fun afterTextChanged(s: Editable?) {
                if (suppressUiCallbacks) return
                updateSearahPreview()
                if (binding.layoutSearahKeywords.error != null) {
                    validateSearahField(showErrorIfEmpty = binding.switchSearahFilter.isChecked)
                }
            }
        })

        binding.btnSaveRules.setOnClickListener {
            saveRulesFromUi(showToast = true)
        }

        binding.textScreenDiagnostic.setOnClickListener {
            showScreenDiagnosticDetail()
        }
    }

    private fun playEntranceAnimation() {
        val column = binding.contentColumn
        val offset = 26f * resources.displayMetrics.density
        for (index in 0 until column.childCount) {
            val child = column.getChildAt(index)
            child.alpha = 0f
            child.translationY = offset
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(55L * index.coerceAtMost(8))
                .setDuration(420L)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
    }

    private fun showCrashNoteIfAny() {
        val note = OrderRulesStorage.consumeCrashNote(this) ?: return
        try {
            MaterialAlertDialogBuilder(this)
                .setTitle("Floating Widget dimatikan otomatis")
                .setMessage(note)
                .setPositiveButton("Mengerti", null)
                .show()
        } catch (_: Throwable) {
            toast(note, long = true)
        }
    }

    /** v9: detail log baca layar (termasuk teks OCR per kartu) + tombol salin untuk dikirim/diperiksa. */
    private fun showScreenDiagnosticDetail() {
        val detail = OrderRulesStorage.getScreenDiagnosticDetail(this)
        try {
            MaterialAlertDialogBuilder(this)
                .setTitle("Diagnostik Baca Layar")
                .setMessage(detail)
                .setPositiveButton("Tutup", null)
                .setNeutralButton("Salin") { _, _ -> copyToClipboard("Diagnostik Baca Layar", detail) }
                .show()
        } catch (_: Throwable) {
            toast(detail.take(300), long = true)
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = getSystemService(ClipboardManager::class.java)
            if (clipboard == null) {
                toast("Clipboard tidak tersedia di perangkat ini.")
                return
            }
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            toast("Diagnostik disalin ke clipboard.")
        } catch (_: Throwable) {
            toast("Gagal menyalin diagnostik.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Floating overlay
    // ---------------------------------------------------------------------------------------------

    private fun beginEnableOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlayEnable = true
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            toast(
                "Izinkan \"Tampilkan di atas aplikasi lain\" untuk Asisten Order ID, lalu kembali ke aplikasi ini.",
                long = true
            )
            openOverlayPermissionSettings()
            return
        }

        // Android 13+: minta izin notifikasi dulu (notifikasi layanan latar depan).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            setCheckedSilently(binding.switchFloatingOverlay, true)
            try {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: Throwable) {
                startOverlayService()
            }
            return
        }

        startOverlayService()
    }

    private fun startOverlayService() {
        if (!Settings.canDrawOverlays(this)) {
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            refreshStatuses()
            return
        }
        OrderRulesStorage.setOverlayEnabledNow(this, true)
        // start() tidak pernah melempar; bila gagal ia sudah menampilkan Toast & mematikan saklar di storage.
        val started = FloatingWidgetService.start(this)
        setCheckedSilently(binding.switchFloatingOverlay, started)
        refreshStatuses()
    }

    private fun disableOverlay() {
        pendingOverlayEnable = false
        OrderRulesStorage.setOverlayEnabledNow(this, false)
        FloatingWidgetService.stop(this)
        refreshStatuses()
    }

    /** Menyalakan ulang overlay yang tersimpan aktif — dengan aman (tanpa crash loop). */
    private fun autoRestoreOverlay() {
        if (!OrderRulesStorage.isOverlayEnabled(this) || FloatingWidgetService.isOverlayRunning) return
        if (!Settings.canDrawOverlays(this)) {
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            toast("Izin overlay dicabut, Floating Widget dimatikan otomatis.", long = true)
            return
        }
        val started = FloatingWidgetService.start(this)
        if (!started) {
            setCheckedSilently(binding.switchFloatingOverlay, false)
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (_: Throwable) {
            openAppDetailsSettings()
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (_: Throwable) {
            toast("Tidak bisa membuka pengaturan aplikasi di perangkat ini.")
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            toast("Tidak bisa membuka Pengaturan Aksesibilitas di perangkat ini.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shizuku
    // ---------------------------------------------------------------------------------------------

    private fun onShizukuButtonClicked() {
        when (ShizukuBridge.currentState()) {
            ShizukuBridge.State.UNAVAILABLE -> {
                toast(
                    "Layanan Shizuku belum berjalan. Buka aplikasi Shizuku lalu tekan Start (Wireless debugging / root).",
                    long = true
                )
                openShizukuApp()
            }
            ShizukuBridge.State.NO_PERMISSION -> {
                if (ShizukuBridge.isPermissionPermanentlyDenied()) {
                    toast(
                        "Izin Shizuku ditolak permanen. Buka aplikasi Shizuku → aplikasi terotorisasi → izinkan Asisten Order ID.",
                        long = true
                    )
                    openShizukuApp()
                } else {
                    userRequestedShizukuConnect = true
                    ShizukuBridge.requestPermission(shizukuPermissionRequestCode)
                }
            }
            ShizukuBridge.State.CONNECTED -> {
                userRequestedShizukuConnect = true
                toast("Mengecek ulang koneksi ${ShizukuBridge.shell?.modeName ?: "Shizuku"}…")
                ShizukuBridge.verifyAsync(applicationContext)
            }
            ShizukuBridge.State.BINDING -> {
                toast("Sedang menghubungkan Shizuku Shell, tunggu beberapa detik…")
            }
            ShizukuBridge.State.IDLE, ShizukuBridge.State.FAILED -> {
                userRequestedShizukuConnect = true
                toast("Menghubungkan Shizuku Shell (UserService → Direct Shell)…")
                ShizukuBridge.reconnect(applicationContext)
            }
        }
        refreshStatuses()
    }

    private fun onShizukuPermissionResult(granted: Boolean) {
        if (isFinishing || isDestroyed) return
        if (granted) {
            userRequestedShizukuConnect = true
            toast("Izin Shizuku diberikan. Menghubungkan shell…")
            ShizukuBridge.reconnect(applicationContext)
        } else {
            userRequestedShizukuConnect = false
            toast("Izin Shizuku ditolak.")
        }
        refreshStatuses()
    }

    private fun onShizukuStateChanged(state: ShizukuBridge.State, message: String) {
        if (isFinishing || isDestroyed) return
        refreshStatuses()
        if (!userRequestedShizukuConnect) return
        when (state) {
            ShizukuBridge.State.CONNECTED -> {
                userRequestedShizukuConnect = false
                toast("Shizuku Shell TERHUBUNG ✓ — ${shizukuModeLabel()} (${ShizukuBridge.describeShellUid()})")
            }
            ShizukuBridge.State.FAILED -> {
                userRequestedShizukuConnect = false
                toast(message, long = true)
            }
            else -> Unit
        }
    }

    private fun shizukuModeLabel(): String = when (ShizukuBridge.mode) {
        ShizukuBridge.Mode.USER_SERVICE -> "UserService IPC"
        ShizukuBridge.Mode.DIRECT_SHELL -> "Direct Shell Android 15"
        ShizukuBridge.Mode.NONE -> "Shizuku"
    }

    private fun openShizukuApp() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } else {
                toast("Aplikasi Shizuku belum terpasang.")
            }
        } catch (_: Throwable) {
            toast("Tidak bisa membuka aplikasi Shizuku.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Simpan & muat aturan
    // ---------------------------------------------------------------------------------------------

    private fun saveRulesFromUi(showToast: Boolean) {
        val stored = OrderRulesStorage.load(this)

        val minFare = binding.editMinFare.text?.toString().orEmpty()
            .filter { it.isDigit() }
            .take(9)
            .toIntOrNull() ?: 15000
        val rawPickup = binding.editMaxPickupDistance.text?.toString().orEmpty()
            .replace(",", ".").toFloatOrNull() ?: 5.0f
        val rawMinDist = binding.editMinDistance.text?.toString().orEmpty()
            .replace(",", ".").toFloatOrNull() ?: 1.0f
        val rawMaxDist = binding.editMaxDistance.text?.toString().orEmpty()
            .replace(",", ".").toFloatOrNull() ?: 40.0f

        val safePickup = rawPickup.coerceIn(1.0f, 5.0f)
        val safeMinDist = rawMinDist.coerceIn(1.0f, 40.0f)
        val safeMaxDist = rawMaxDist.coerceIn(safeMinDist, 40.0f)

        val paymentFilter = when {
            binding.radioPaymentCash.isChecked -> PaymentFilter.CASH_ONLY
            binding.radioPaymentNonCash.isChecked -> PaymentFilter.NON_CASH_ONLY
            else -> PaymentFilter.ALL
        }

        val serviceTierFilter = when {
            binding.radioServicePriority.isChecked -> ServiceTierFilter.PRIORITY
            binding.radioServiceRegular.isChecked -> ServiceTierFilter.REGULAR
            binding.radioServicePooling.isChecked -> ServiceTierFilter.POOLING
            else -> ServiceTierFilter.ALL
        }

        val vehicleFilter = when {
            binding.radioVehicleMotor.isChecked -> VehicleFilter.MOTOR
            binding.radioVehicleMobil.isChecked -> VehicleFilter.MOBIL
            binding.radioVehicleVan.isChecked -> VehicleFilter.VAN
            binding.radioVehiclePickup.isChecked -> VehicleFilter.PICKUP
            else -> VehicleFilter.ALL
        }

        val searahKeywords = SearahKeywords.parse(binding.editSearahKeywords.text?.toString())

        val updatedRules = OrderRules(
            enabled = binding.switchEnableService.isChecked,
            minFareRupiah = minFare,
            maxPickupDistanceKm = safePickup,
            minDeliveryDistanceKm = safeMinDist,
            maxDeliveryDistanceKm = safeMaxDist,
            paymentFilter = paymentFilter,
            serviceTierFilter = serviceTierFilter,
            vehicleFilter = vehicleFilter,
            useSwipeGesture = binding.switchUseSwipe.isChecked,
            floatingOverlayEnabled = stored.floatingOverlayEnabled,
            cooldownMs = stored.cooldownMs,
            searahEnabled = binding.switchSearahFilter.isChecked,
            searahKeywords = searahKeywords
        )

        OrderRulesStorage.save(this, updatedRules)

        withSuppressedCallbacks {
            binding.editMinFare.setText(minFare.toString())
            binding.editMaxPickupDistance.setText(safePickup.toString())
            binding.editMinDistance.setText(safeMinDist.toString())
            binding.editMaxDistance.setText(safeMaxDist.toString())
            if (showToast) {
                // Rapikan daftar kata kunci hanya saat tombol simpan ditekan (agar kursor tidak meloncat saat mengetik).
                binding.editSearahKeywords.setText(SearahKeywords.format(searahKeywords))
            }
        }
        updateSearahPreview()

        if (showToast) {
            if (updatedRules.searahEnabled && searahKeywords.isEmpty()) {
                validateSearahField(showErrorIfEmpty = true)
            }
            val searahInfo = if (updatedRules.isSearahActive) " • Searah: ${searahKeywords.size} wilayah" else ""
            toast("Semua pengaturan tersimpan$searahInfo")
        }
        refreshStatuses()
    }

    private fun updateSearahPreview() {
        val keywords = SearahKeywords.parse(binding.editSearahKeywords.text?.toString())
        val enabled = binding.switchSearahFilter.isChecked
        val (text, colorRes) = when {
            keywords.isEmpty() && enabled ->
                "⚠ Filter aktif tetapi belum ada kata kunci, jadi semua tujuan masih diterima." to R.color.status_warn
            keywords.isEmpty() ->
                "Belum ada kata kunci wilayah tujuan." to R.color.text_secondary
            enabled ->
                "✓ ${keywords.size} wilayah tujuan: ${keywords.joinToString(" • ")}" to R.color.accent_cyan
            else ->
                "${keywords.size} wilayah tersimpan (filter nonaktif): ${keywords.joinToString(" • ")}" to R.color.text_secondary
        }
        binding.textSearahPreview.text = text
        binding.textSearahPreview.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun validateSearahField(showErrorIfEmpty: Boolean) {
        val keywords = SearahKeywords.parse(binding.editSearahKeywords.text?.toString())
        binding.layoutSearahKeywords.error = if (showErrorIfEmpty && keywords.isEmpty()) {
            "Isi minimal satu kata kunci wilayah tujuan"
        } else {
            null
        }
    }

    private fun syncSwitchesFromStorage() {
        val rules = OrderRulesStorage.load(this)
        if (!pendingOverlayEnable) {
            setCheckedSilently(binding.switchFloatingOverlay, rules.floatingOverlayEnabled)
        }
        setCheckedSilently(binding.switchEnableService, rules.enabled)
    }

    // ---------------------------------------------------------------------------------------------
    // Status
    // ---------------------------------------------------------------------------------------------

    private fun refreshStatuses() {
        val rules = OrderRulesStorage.load(this)

        // Aksesibilitas
        val accActive = LalamoveAccessibilityService.isServiceRunning
        binding.textAccessibilityStatus.text = if (accActive) {
            "Aksesibilitas: AKTIF"
        } else {
            "Aksesibilitas: NONAKTIF (ketuk tombol di bawah)"
        }
        binding.dotAccessibility.status = if (accActive) PulseDotView.Status.ACTIVE else PulseDotView.Status.INACTIVE

        // Shizuku
        val shizukuState = ShizukuBridge.currentState()
        binding.textShizukuStatus.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE -> "Shizuku Shell: BELUM BERJALAN"
            ShizukuBridge.State.NO_PERMISSION -> "Shizuku Shell: PERLU IZIN"
            ShizukuBridge.State.IDLE -> "Shizuku Shell: DIIZINKAN (siap dihubungkan)"
            ShizukuBridge.State.BINDING -> "Shizuku Shell: MENGHUBUNGKAN…"
            ShizukuBridge.State.CONNECTED -> "Shizuku Shell: TERHUBUNG (${shizukuModeLabel()})"
            ShizukuBridge.State.FAILED -> "Shizuku Shell: GAGAL TERHUBUNG"
        }
        binding.textShizukuDetail.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE ->
                "Layanan Shizuku belum berjalan (pingBinder = false). Buka aplikasi Shizuku lalu tekan Start (Wireless debugging / root)."
            ShizukuBridge.State.NO_PERMISSION ->
                "${ShizukuBridge.serverInfo()} • izin belum diberikan. Ketuk \"Minta Izin Shizuku\" di bawah."
            ShizukuBridge.State.CONNECTED ->
                "${ShizukuBridge.statusMessage} • ${ShizukuBridge.serverInfo()}"
            else -> ShizukuBridge.statusMessage
        }
        binding.textShizukuDetail.setTextColor(
            ContextCompat.getColor(
                this,
                when (shizukuState) {
                    ShizukuBridge.State.FAILED -> R.color.status_error
                    ShizukuBridge.State.BINDING -> R.color.status_warn
                    else -> R.color.text_secondary
                }
            )
        )
        binding.dotShizuku.status = when (shizukuState) {
            ShizukuBridge.State.CONNECTED -> PulseDotView.Status.ACTIVE
            ShizukuBridge.State.BINDING -> PulseDotView.Status.WARNING
            ShizukuBridge.State.FAILED -> PulseDotView.Status.ERROR
            else -> PulseDotView.Status.INACTIVE
        }
        binding.btnRequestShizuku.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE -> "Buka Aplikasi Shizuku"
            ShizukuBridge.State.NO_PERMISSION -> "Minta Izin Shizuku"
            ShizukuBridge.State.IDLE -> "Hubungkan Shizuku Shell"
            ShizukuBridge.State.BINDING -> "Menghubungkan…"
            ShizukuBridge.State.CONNECTED -> "Cek Ulang Koneksi Shizuku"
            ShizukuBridge.State.FAILED -> "Coba Hubungkan Ulang Shizuku Shell"
        }

        // Floating overlay
        val overlayPermission = Settings.canDrawOverlays(this)
        val overlayError = FloatingWidgetService.lastError
        binding.textOverlayStatus.text = when {
            !overlayPermission -> "Floating Overlay: PERLU IZIN OVERLAY"
            FloatingWidgetService.isOverlayRunning -> "Floating Overlay: AKTIF DI LAYAR"
            overlayError != null && !rules.floatingOverlayEnabled -> "Floating Overlay: GAGAL — $overlayError"
            else -> "Floating Overlay: SIAP (aktifkan saklar di bawah)"
        }
        binding.dotOverlay.status = when {
            FloatingWidgetService.isOverlayRunning -> PulseDotView.Status.ACTIVE
            overlayError != null && !rules.floatingOverlayEnabled -> PulseDotView.Status.ERROR
            !overlayPermission -> PulseDotView.Status.WARNING
            else -> PulseDotView.Status.INACTIVE
        }

        // Badge otomasi
        when {
            rules.enabled && accActive -> {
                binding.automationBadgeText.text = "OTOMASI AKTIF"
                binding.automationBadgeDot.status = PulseDotView.Status.ACTIVE
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_active)
            }
            rules.enabled -> {
                binding.automationBadgeText.text = "OTOMASI MENUNGGU AKSESIBILITAS"
                binding.automationBadgeDot.status = PulseDotView.Status.WARNING
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_warning)
            }
            else -> {
                binding.automationBadgeText.text = "OTOMASI NONAKTIF"
                binding.automationBadgeDot.status = PulseDotView.Status.INACTIVE
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_idle)
            }
        }

        // Lalamove Driver
        binding.textLalamoveInstallStatus.text = if (lalamoveInstalled) {
            "Lalamove Driver terpasang ✓ — ketuk untuk langsung membuka"
        } else {
            "Lalamove Driver (${LalamoveLauncher.PACKAGE}) belum terdeteksi"
        }
        binding.textLalamoveInstallStatus.setTextColor(
            ContextCompat.getColor(this, if (lalamoveInstalled) R.color.text_secondary else R.color.status_warn)
        )

        // Ringkasan order
        binding.textLastOrderSummary.text = OrderRulesStorage.getLastMatchedSummary(this)
        binding.textLastSkipSummary.text = OrderRulesStorage.getLastSkippedSummary(this)

        // v9: diagnostik baca layar (jumlah blok teks OCR ML Kit, alasan order dilewati, layar hitam, dll.)
        binding.textScreenDiagnostic.text = OrderRulesStorage.getScreenDiagnostic(this)
    }

    // ---------------------------------------------------------------------------------------------
    // Utilitas
    // ---------------------------------------------------------------------------------------------

    private inline fun withSuppressedCallbacks(block: () -> Unit) {
        val previous = suppressUiCallbacks
        suppressUiCallbacks = true
        try {
            block()
        } finally {
            suppressUiCallbacks = previous
        }
    }

    private fun setCheckedSilently(view: CompoundButton, checked: Boolean) {
        if (view.isChecked == checked) return
        withSuppressedCallbacks { view.isChecked = checked }
    }

    private fun toast(message: String, long: Boolean = false) {
        Toast.makeText(this, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
}
