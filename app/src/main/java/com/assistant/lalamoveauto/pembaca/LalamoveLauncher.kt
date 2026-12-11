package com.assistant.lalamoveauto.pembaca

import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Pintasan untuk membuka aplikasi Lalamove Driver (com.lalamove.global.driver.sea).
 * Package ini sudah dideklarasikan di <queries> AndroidManifest agar terlihat di Android 11+.
 */
object LalamoveLauncher {
    const val PACKAGE = "com.lalamove.global.driver.sea"

    fun isInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getLaunchIntentForPackage(PACKAGE) != null
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Membuka Lalamove Driver. Mengembalikan true bila berhasil.
     * Bila belum terpasang, menampilkan Toast informatif.
     */
    fun open(context: Context): Boolean {
        val launchIntent = try {
            context.packageManager.getLaunchIntentForPackage(PACKAGE)
        } catch (_: Throwable) {
            null
        }

        if (launchIntent == null) {
            Toast.makeText(
                context,
                "Aplikasi Lalamove Driver belum terpasang di HP ini ($PACKAGE). Pasang dulu dari Play Store.",
                Toast.LENGTH_LONG
            ).show()
            return false
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(launchIntent)
            true
        } catch (t: Throwable) {
            Toast.makeText(
                context,
                "Gagal membuka Lalamove Driver: ${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
            false
        }
    }
}
