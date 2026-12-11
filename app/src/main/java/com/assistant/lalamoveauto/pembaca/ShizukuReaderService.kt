package com.assistant.lalamoveauto.pembaca

import android.graphics.BitmapFactory
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Berjalan di proses UserService terpisah yang dijalankan Shizuku lewat app_process (uid 2000 / root).
 *
 * PENTING untuk stabilitas di Android 15:
 * - Konstruktor publik TANPA argumen dan tanpa pekerjaan berat (tidak ada blok init, tidak ada field
 *   yang diinisialisasi saat kelas dimuat selain konstanta compile-time). Shizuku membuat objek ini
 *   lewat refleksi, sehingga konstruktor harus ringan agar binder segera dikirim balik.
 * - Tidak memakai Context / SharedPreferences / kelas UI aplikasi.
 */
class ShizukuReaderService constructor() : IShizukuReaderService.Stub() {

    companion object {
        // Kode transaksi destroy yang dikirim server Shizuku (FIRST_CALL_TRANSACTION + 16777114).
        private const val SHIZUKU_DESTROY_TRANSACTION = 16777115

        // Cadangan untuk server/varian lama.
        private const val SHIZUKU_DESTROY_TRANSACTION_LEGACY = 16777114

        private const val DUMP_PATH = "/data/local/tmp/asisten_lalamove_ui.xml"
        private const val CAPTURE_PATH = "/data/local/tmp/asisten_lalamove_cap.png"

        // Batas waktu screencap untuk captureScreenPng(); proses yang menggantung dimatikan paksa
        // sehingga pipa pasti tertutup dan sisi aplikasi tidak menunggu selamanya.
        private const val PIPE_CAPTURE_TIMEOUT_SECONDS = 10L
        private const val PIPE_BUFFER_BYTES = 64 * 1024
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == SHIZUKU_DESTROY_TRANSACTION || code == SHIZUKU_DESTROY_TRANSACTION_LEGACY) {
            destroy()
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun destroy() {
        exitProcess(0)
    }

    /** Selalu true: bila panggilan ini sampai, berarti proses shell hidup dan merespons. */
    override fun ping(): Boolean = true

    override fun serviceUid(): Int = Process.myUid()

    override fun dumpWindowXml(): String {
        return try {
            val dumpFile = File(DUMP_PATH)
            if (dumpFile.exists()) dumpFile.delete()
            // Exit code uiautomator berbeda-beda antar ROM, jadi cukup pastikan perintah selesai & file ada.
            runShell("uiautomator dump $DUMP_PATH >/dev/null 2>&1", 8L) ?: return ""
            if (!dumpFile.exists()) return ""
            dumpFile.readText()
        } catch (_: Throwable) {
            ""
        }
    }

    override fun performTap(x: Int, y: Int): Boolean {
        return try {
            runShell("input tap $x $y", 5L) == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun performSwipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int
    ): Boolean {
        return try {
            val safeDuration = durationMs.coerceIn(120, 1200)
            runShell("input swipe $startX $startY $endX $endY $safeDuration", 6L) == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun detectPaymentColorHint(left: Int, top: Int, right: Int, bottom: Int): Int {
        return try {
            if (runShell("screencap -p $CAPTURE_PATH", 6L) != 0) return 0
            if (!File(CAPTURE_PATH).exists()) return 0

            val bitmap = BitmapFactory.decodeFile(CAPTURE_PATH) ?: return 0
            try {
                PaymentColorScorer.score(bitmap, left, top, right, bottom)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * v9: menjalankan `screencap -p` dan mengalirkan PNG-nya ke pipa. Yang dikembalikan adalah ujung BACA
     * pipa; aplikasi membacanya sampai EOF lalu men-decode menjadi Bitmap (lihat UserServiceShell).
     *
     * Data tidak dikirim sebagai byte[] karena PNG layar penuh (sering 0,5–3 MB) melewati batas
     * transaksi Binder dan memicu TransactionTooLargeException.
     */
    override fun captureScreenPng(): ParcelFileDescriptor? {
        val pipe: Array<ParcelFileDescriptor> = try {
            ParcelFileDescriptor.createPipe()
        } catch (_: Throwable) {
            return null
        }
        val readSide = pipe[0]
        val writeSide = pipe[1]

        val process: java.lang.Process = try {
            // stderr dibuang ke /dev/null agar peringatan "multiple displays" tidak memblokir proses.
            Runtime.getRuntime().exec(arrayOf("sh", "-c", "screencap -p 2>/dev/null"))
        } catch (_: Throwable) {
            closeQuietly(readSide)
            closeQuietly(writeSide)
            return null
        }
        closeQuietly(process.outputStream)

        // Penjaga waktu: screencap yang menggantung dimatikan → stdout tertutup → pipa ikut tertutup.
        val watchdog = Thread({
            try {
                if (!process.waitFor(PIPE_CAPTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
            } catch (_: Throwable) {
                try {
                    process.destroyForcibly()
                } catch (_: Throwable) {
                }
            }
        }, "reader-screencap-watchdog")
        watchdog.isDaemon = true

        // Penyalin: stdout screencap → ujung tulis pipa. Bila aplikasi menutup pipa lebih dulu (timeout),
        // penulisan gagal dan screencap dihentikan.
        val copier = Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { output ->
                    process.inputStream.use { input ->
                        val buffer = ByteArray(PIPE_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
            } catch (_: Throwable) {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
            } finally {
                closeQuietly(process.errorStream)
            }
        }, "reader-screencap-pipe")
        copier.isDaemon = true

        return try {
            watchdog.start()
            copier.start()
            // Saat dikirim sebagai nilai kembalian AIDL (PARCELABLE_WRITE_RETURN_VALUE), salinan ujung baca
            // di proses ini otomatis ditutup; aplikasi menerima duplikat fd-nya.
            readSide
        } catch (_: Throwable) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
            closeQuietly(readSide)
            closeQuietly(writeSide)
            null
        }
    }

    /**
     * Menjalankan perintah shell dengan batas waktu agar binder thread tidak pernah macet.
     * Mengembalikan exit code, atau null bila melewati batas waktu (proses dihentikan paksa).
     */
    private fun runShell(command: String, timeoutSeconds: Long): Int? {
        val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        return try {
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                null
            } else {
                process.exitValue()
            }
        } finally {
            try {
                process.inputStream.close()
                process.errorStream.close()
                process.outputStream.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: Throwable) {
        }
    }
}
