package com.assistant.lalamoveauto.pembaca

import android.app.Application
import android.os.Process
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import rikka.shizuku.ShizukuProvider
import kotlin.system.exitProcess

class AsistenApp : Application() {

    companion object {
        private const val TAG = "AsistenApp"
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0

        init {
            // Dipanggil "sedini mungkin" (blok statis Application) sesuai panduan Shizuku-API.
            // Karena ini jalan SEBELUM ShizukuProvider.attachInfo(), provider tetap menandai proses utama
            // sebagai proses provider, sehingga binder Shizuku diterima langsung saat aplikasi dibuka.
            try {
                ShizukuProvider.enableMultiProcessSupport(false)
            } catch (t: Throwable) {
                Log.w(TAG, "enableMultiProcessSupport gagal", t)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Beberapa varian Shizuku membuat objek Application di dalam proses UserService (uid shell/root).
        // Di sana tidak boleh ada inisialisasi UI, SharedPreferences, maupun listener Shizuku.
        val uid = Process.myUid()
        if (uid == SHELL_UID || uid == ROOT_UID) {
            Log.i(TAG, "Berjalan di proses shell Shizuku (uid $uid): inisialisasi aplikasi dilewati")
            return
        }

        // Paksa mode gelap konsisten, apa pun pengaturan tema sistem.
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        installCrashLoopGuard()
        ShizukuBridge.init(this)
    }

    /**
     * Jaring pengaman terakhir: bila proses mati saat (atau karena) floating widget menyala,
     * saklar overlay langsung dimatikan secara sinkron agar onResume() berikutnya tidak
     * menyalakannya lagi (mencegah crash loop).
     */
    private fun installCrashLoopGuard() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val overlayRelated = FloatingWidgetService.isOverlayStarting ||
                    FloatingWidgetService.isOverlayRunning ||
                    mentionsClass(throwable, "FloatingWidgetService")
                if (overlayRelated) {
                    OrderRulesStorage.setOverlayEnabledNow(this, false)
                    OrderRulesStorage.saveCrashNote(
                        this,
                        "Aplikasi sempat berhenti saat Floating Widget aktif " +
                            "(${throwable.javaClass.simpleName}: ${throwable.message ?: "-"}). " +
                            "Widget dimatikan otomatis agar aplikasi tidak crash berulang. " +
                            "Silakan aktifkan lagi saklar widget."
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Crash guard gagal", t)
            }

            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    private fun mentionsClass(throwable: Throwable, simpleName: String): Boolean {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8) {
            if (current.stackTrace.any { it.className.contains(simpleName) }) return true
            current = current.cause
            depth++
        }
        return false
    }
}
