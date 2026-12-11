package com.assistant.lalamoveauto.pembaca

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Satu pintu untuk semua perintah shell Shizuku (dump layar, tap, swipe, screencap).
 * Ada dua implementasi:
 *  - [UserServiceShell]: proses UserService (app_process) lewat AIDL [IShizukuReaderService].
 *  - [DirectShell]: perintah dijalankan langsung oleh server Shizuku lewat
 *    `IShizukuService.newProcess` — tidak butuh app_process, sehingga tetap jalan di ROM Android 15
 *    yang memblokir/menggantung UserService.
 *
 * Semua metode bersifat blocking: panggil dari thread latar, jangan dari main thread.
 */
interface ShizukuShell {
    /** Label mode untuk UI, mis. "UserService IPC" atau "Direct Shell". */
    val modeName: String

    /** Keterangan screenshot terakhir (jalur, ukuran PNG, resolusi, durasi) untuk log diagnostik. */
    val lastCaptureInfo: String

    fun ping(): Boolean
    fun dumpWindowXml(): String
    fun performTap(x: Int, y: Int): Boolean
    fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean

    /** 1 = Tunai, 2 = Non-Tunai, 0 = tidak jelas. */
    fun detectPaymentColorHint(left: Int, top: Int, right: Int, bottom: Int): Int

    /**
     * v9: screenshot layar penuh (`screencap -p`) sebagai Bitmap ARGB_8888 yang siap dipakai ML Kit
     * (`InputImage.fromBitmap(bitmap, 0)`) maupun [PaymentColorScorer], atau null bila gagal.
     * BLOCKING. Pemanggil WAJIB memanggil `recycle()` pada Bitmap setelah selesai.
     */
    fun captureScreenBitmap(): Bitmap?
}

/** Batas waktu satu kali screencap (PNG layar penuh) di kedua mode. */
private const val SCREENCAP_TIMEOUT_MS = 8_000L

/** Mode IPC: memanggil proses UserService Shizuku (uid shell/root) lewat AIDL. */
class UserServiceShell(private val reader: IShizukuReaderService) : ShizukuShell {

    override val modeName: String = "UserService IPC"

    @Volatile
    private var captureInfo: String = "belum ada screenshot"

    /** Setelah IPC screenshot gagal, langsung pakai Direct Shell selama jeda ini (hindari menunggu timeout tiap siklus). */
    @Volatile
    private var ipcCaptureRetryAt = 0L

    override val lastCaptureInfo: String
        get() = captureInfo

    override fun ping(): Boolean {
        return try {
            reader.asBinder().isBinderAlive && reader.ping()
        } catch (_: Throwable) {
            false
        }
    }

    override fun dumpWindowXml(): String {
        return try {
            reader.dumpWindowXml() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    override fun performTap(x: Int, y: Int): Boolean {
        return try {
            reader.performTap(x, y)
        } catch (_: Throwable) {
            false
        }
    }

    override fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean {
        return try {
            reader.performSwipe(startX, startY, endX, endY, durationMs)
        } catch (_: Throwable) {
            false
        }
    }

    override fun detectPaymentColorHint(left: Int, top: Int, right: Int, bottom: Int): Int {
        return try {
            reader.detectPaymentColorHint(left, top, right, bottom)
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Jalur utama: AIDL `captureScreenPng()` (pipa dari proses UserService). Bila IPC tidak mengembalikan
     * gambar (proses lama, pipa gagal, PNG rusak), otomatis jatuh ke [DirectShell.captureScreenBitmap].
     */
    override fun captureScreenBitmap(): Bitmap? {
        val startedAt = SystemClock.elapsedRealtime()
        if (startedAt < ipcCaptureRetryAt) {
            val direct = DirectShell.captureScreenBitmap()
            captureInfo = "IPC screenshot dijeda → ${DirectShell.lastCaptureInfo}"
            return direct
        }
        var ipcIssue: String
        val viaIpc: Bitmap? = try {
            val pfd = reader.captureScreenPng()
            if (pfd == null) {
                ipcIssue = "IPC tidak mengirim pipa"
                null
            } else {
                val png = ScreenCaptureCodec.readPipe(pfd, SCREENCAP_TIMEOUT_MS)
                if (png == null) {
                    ipcIssue = "pipa IPC timeout/terlalu besar"
                    null
                } else {
                    val decoded = ScreenCaptureCodec.decodePng(png)
                    ipcIssue = if (decoded == null) {
                        "PNG IPC ${ScreenCaptureCodec.formatBytes(png.size)} gagal di-decode"
                    } else {
                        ""
                    }
                    if (decoded != null) {
                        captureInfo = "UserService IPC • PNG ${ScreenCaptureCodec.formatBytes(png.size)} • " +
                            "${decoded.width}×${decoded.height} • ${SystemClock.elapsedRealtime() - startedAt} ms"
                    }
                    decoded
                }
            }
        } catch (t: Throwable) {
            ipcIssue = "IPC error ${t.javaClass.simpleName}"
            null
        }
        if (viaIpc != null) return viaIpc

        ipcCaptureRetryAt = SystemClock.elapsedRealtime() + IPC_CAPTURE_BACKOFF_MS
        val direct = DirectShell.captureScreenBitmap()
        captureInfo = "$ipcIssue → cadangan ${DirectShell.lastCaptureInfo}"
        return direct
    }

    private companion object {
        const val IPC_CAPTURE_BACKOFF_MS = 60_000L
    }
}

/**
 * Mode Direct Shell (Android 15): setiap perintah dijalankan sebagai proses anak server Shizuku
 * (uid 2000 shell / uid 0 root) melalui [ShizukuBridge.runDirectShellCommand].
 */
object DirectShell : ShizukuShell {

    private const val DUMP_PATH = "/data/local/tmp/asisten_lalamove_ui.xml"
    private const val DUMP_TIMEOUT_MS = 10_000L
    private const val TAP_TIMEOUT_MS = 5_000L
    private const val SWIPE_TIMEOUT_MS = 6_000L

    override val modeName: String = "Direct Shell"

    @Volatile
    private var captureInfo: String = "belum ada screenshot"

    override val lastCaptureInfo: String
        get() = captureInfo

    override fun ping(): Boolean = ShizukuBridge.isShizukuAvailable() && ShizukuBridge.hasPermission()

    override fun dumpWindowXml(): String {
        // Exit code uiautomator berbeda-beda antar ROM, jadi cukup pastikan isinya XML hierarki.
        val xml = ShizukuBridge.runDirectShellStdout(
            "rm -f $DUMP_PATH; uiautomator dump $DUMP_PATH >/dev/null 2>&1; cat $DUMP_PATH 2>/dev/null; rm -f $DUMP_PATH",
            DUMP_TIMEOUT_MS
        ) ?: return ""
        return if (xml.contains("<hierarchy")) xml else ""
    }

    override fun performTap(x: Int, y: Int): Boolean {
        return ShizukuBridge.runDirectShellCommand("input tap $x $y", TAP_TIMEOUT_MS).first == 0
    }

    override fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean {
        val safeDuration = durationMs.coerceIn(120, 1200)
        return ShizukuBridge.runDirectShellCommand(
            "input swipe $startX $startY $endX $endY $safeDuration",
            SWIPE_TIMEOUT_MS
        ).first == 0
    }

    override fun detectPaymentColorHint(left: Int, top: Int, right: Int, bottom: Int): Int {
        // screencap tanpa nama file menulis PNG ke stdout → dibaca langsung lewat pipa newProcess.
        val png = ShizukuBridge.runDirectShellBytes("screencap -p", SCREENCAP_TIMEOUT_MS) ?: return 0
        if (png.isEmpty()) return 0
        val bitmap = ScreenCaptureCodec.decodePng(png, Bitmap.Config.RGB_565) ?: return 0
        return try {
            PaymentColorScorer.score(bitmap, left, top, right, bottom)
        } catch (_: Throwable) {
            0
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * v9: `screencap -p` → stdout PNG lewat pipa Shizuku Shell (uid 2000) → Bitmap ARGB_8888.
     */
    override fun captureScreenBitmap(): Bitmap? {
        val startedAt = SystemClock.elapsedRealtime()
        val png = ShizukuBridge.runDirectShellBytes("screencap -p", SCREENCAP_TIMEOUT_MS)
        if (png == null || png.isEmpty()) {
            captureInfo = "Direct Shell: screencap gagal/timeout"
            return null
        }
        val bitmap = ScreenCaptureCodec.decodePng(png)
        captureInfo = if (bitmap == null) {
            "Direct Shell: PNG ${ScreenCaptureCodec.formatBytes(png.size)} gagal di-decode"
        } else {
            "Direct Shell • PNG ${ScreenCaptureCodec.formatBytes(png.size)} • ${bitmap.width}×${bitmap.height} • " +
                "${SystemClock.elapsedRealtime() - startedAt} ms"
        }
        return bitmap
    }
}

/**
 * Utilitas bersama screenshot: decode PNG `screencap` dan membaca pipa ParcelFileDescriptor dengan
 * batas waktu (dipakai mode UserService IPC).
 */
internal object ScreenCaptureCodec {

    /** Batas ukuran PNG yang diterima dari pipa IPC. */
    const val MAX_PNG_BYTES = 16 * 1024 * 1024

    /** Tanda tangan file PNG: 0x89 'P' 'N' 'G'. */
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

    /** Sebagian ROM menulis teks peringatan sebelum data PNG; tanda tangan dicari di awal stdout. */
    private const val SIGNATURE_SEARCH_BYTES = 1024

    private val pipeExecutor: ExecutorService by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "asisten-screencap-pipe").apply { isDaemon = true }
        }
    }

    /**
     * Decode PNG screencap. ARGB_8888 (bawaan) aman untuk ML Kit `InputImage.fromBitmap(bitmap, 0)`;
     * RGB_565 cukup untuk penilaian warna saja. Null bila data bukan PNG / rusak / terlalu kecil.
     */
    fun decodePng(png: ByteArray?, config: Bitmap.Config = Bitmap.Config.ARGB_8888): Bitmap? {
        if (png == null || png.size < 64) return null
        val offset = signatureOffset(png)
        if (offset < 0) return null
        return try {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = config
                inMutable = false
            }
            val bitmap = BitmapFactory.decodeByteArray(png, offset, png.size - offset, options) ?: return null
            if (bitmap.width < 32 || bitmap.height < 32) {
                bitmap.recycle()
                null
            } else {
                bitmap
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Membaca seluruh isi pipa sampai EOF dengan batas waktu. Null bila timeout, gagal, atau melebihi
     * [maxBytes]. Pipa selalu ditutup.
     */
    fun readPipe(pfd: ParcelFileDescriptor, timeoutMs: Long, maxBytes: Int = MAX_PNG_BYTES): ByteArray? {
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        val future = try {
            pipeExecutor.submit(Callable { input.use { stream -> readAll(stream, maxBytes) } })
        } catch (_: Throwable) {
            closeQuietly(input)
            return null
        }
        return try {
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            future.cancel(true)
            // Menutup stream membangunkan thread pembaca yang masih menunggu data.
            closeQuietly(input)
            null
        }
    }

    /** Membaca sampai EOF. Null bila melebihi [maxBytes] (sisa data tetap dikuras agar pengirim tidak macet). */
    fun readAll(input: InputStream, maxBytes: Int): ByteArray? {
        val output = ByteArrayOutputStream(512 * 1024)
        val buffer = ByteArray(64 * 1024)
        var overflow = false
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (overflow) continue
            if (output.size() + read > maxBytes) {
                overflow = true
                continue
            }
            output.write(buffer, 0, read)
        }
        return if (overflow) null else output.toByteArray()
    }

    fun formatBytes(size: Int): String = when {
        size >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", size / (1024f * 1024f))
        size >= 1024 -> String.format(Locale.US, "%d KB", size / 1024)
        else -> "$size B"
    }

    private fun signatureOffset(data: ByteArray): Int {
        val limit = minOf(data.size - PNG_SIGNATURE.size, SIGNATURE_SEARCH_BYTES)
        var index = 0
        while (index <= limit) {
            if (data[index] == PNG_SIGNATURE[0] &&
                data[index + 1] == PNG_SIGNATURE[1] &&
                data[index + 2] == PNG_SIGNATURE[2] &&
                data[index + 3] == PNG_SIGNATURE[3]
            ) {
                return index
            }
            index++
        }
        return -1
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: Throwable) {
        }
    }
}
