package com.assistant.lalamoveauto.pembaca

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Jembatan koneksi Shizuku dengan dua jalur:
 *
 * 1. **UserService IPC** — `bindUserService` (app_process) ditunggu MAKSIMAL 4 detik.
 * 2. **Direct Shell** — bila UserService tidak merespons, langsung diuji
 *    `IShizukuService.newProcess(["sh","-c","id"])`. Bila output berisi uid=2000 (shell) atau uid=0 (root),
 *    status menjadi TERHUBUNG (Direct Shell). Jalur ini tidak membutuhkan app_process sama sekali,
 *    sehingga tetap berfungsi di ROM Android 15 yang menggantung/memblokir UserService.
 *
 * Semua perubahan status dikirim ke [ConnectionListener] (dipakai MainActivity & floating widget).
 * Perintah shell untuk fitur aplikasi dijalankan lewat [shell] apa pun mode yang aktif.
 */
object ShizukuBridge {

    enum class State {
        /** Server Shizuku tidak berjalan (pingBinder = false). */
        UNAVAILABLE,

        /** Shizuku berjalan tetapi aplikasi ini belum diberi izin. */
        NO_PERMISSION,

        /** Diizinkan, belum ada jalur shell yang aktif. */
        IDLE,

        /** Sedang mencoba UserService (maks 4 detik) atau menguji Direct Shell. */
        BINDING,

        /** Jalur shell aktif — lihat [mode]. */
        CONNECTED,

        /** UserService dan Direct Shell sama-sama gagal. Lihat [statusMessage]. */
        FAILED
    }

    enum class Mode { NONE, USER_SERVICE, DIRECT_SHELL }

    fun interface ConnectionListener {
        /** Bisa dipanggil dari thread mana pun. Pemanggil wajib pindah ke UI thread sendiri. */
        fun onShizukuStateChanged(state: State, message: String)
    }

    private enum class Phase { NONE, USER_SERVICE, DIRECT_TEST }

    private const val TAG = "ShizukuBridge"
    private const val USER_SERVICE_TIMEOUT_MS = 4_000L
    private const val DIRECT_TEST_TIMEOUT_MS = 6_000L
    private const val DIRECT_DEFAULT_TIMEOUT_MS = 8_000L
    private const val AUTO_RETRY_BACKOFF_MS = 30_000L
    private const val MIN_USER_SERVICE_SERVER_VERSION = 10
    private const val MAX_STDOUT_BYTES = 12 * 1024 * 1024
    private const val MAX_STDERR_BYTES = 64 * 1024
    private const val SHELL_UID = 2000
    private const val ROOT_UID = 0

    private val uidRegex = Regex("""uid=(\d+)""")
    private val uidLabelRegex = Regex("""uid=\d+\([^)]*\)""")
    private val selinuxContextRegex = Regex("""context=(\S+)""")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<ConnectionListener>()
    private val initialized = AtomicBoolean(false)
    private val attemptCounter = AtomicInteger(0)
    private val lock = Any()

    /** Thread latar untuk uji Direct Shell & cek ulang (tidak pernah di main thread). */
    private val workerThread: HandlerThread by lazy {
        HandlerThread("shizuku-bridge").also { it.start() }
    }
    private val worker: Handler by lazy { Handler(workerThread.looper) }

    /** Pembaca stdout/stderr proses newProcess. */
    private val ioExecutor: ExecutorService by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "shizuku-direct-io").apply { isDaemon = true }
        }
    }

    /** Jalur shell yang sedang aktif (UserService atau Direct Shell), null bila belum terhubung. */
    @Volatile
    var shell: ShizukuShell? = null
        private set

    /** Proxy AIDL UserService — hanya terisi pada mode USER_SERVICE. */
    @Volatile
    var readerService: IShizukuReaderService? = null
        private set

    @Volatile
    var mode: Mode = Mode.NONE
        private set

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var statusMessage: String = "Belum dihubungkan"
        private set

    @Volatile
    var shellUid: Int = -1
        private set

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var phase: Phase = Phase.NONE

    @Volatile
    private var currentAttempt = 0

    @Volatile
    private var lastFailureAt = 0L

    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var activeConnection: ServiceConnection? = null
    private var linkedBinder: IBinder? = null
    private var linkedDeathRecipient: IBinder.DeathRecipient? = null
    private var pendingTimeout: Runnable? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val context = appContext
        if (context != null && hasPermission()) {
            connect(context, force = true)
        } else {
            publishDerivedState()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        resetConnection()
        updateState(State.UNAVAILABLE, "Server Shizuku berhenti. Jalankan ulang Shizuku lalu hubungkan kembali.")
    }

    // ---------------------------------------------------------------------------------------------
    // Inisialisasi & listener
    // ---------------------------------------------------------------------------------------------

    /**
     * Dipanggil sekali (idempoten) dari Application / Activity / Service. Listener sticky membuat binder
     * Shizuku yang sudah berjalan langsung terdeteksi begitu aplikasi dibuka.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        if (!initialized.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Gagal mendaftarkan listener Shizuku", t)
        }
    }

    fun addConnectionListener(listener: ConnectionListener) {
        listeners.add(listener)
    }

    fun removeConnectionListener(listener: ConnectionListener) {
        listeners.remove(listener)
    }

    // ---------------------------------------------------------------------------------------------
    // Status
    // ---------------------------------------------------------------------------------------------

    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return try {
            isShizukuAvailable() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /** True bila pengguna menolak izin secara permanen di dialog Shizuku. */
    fun isPermissionPermanentlyDenied(): Boolean {
        return try {
            isShizukuAvailable() && Shizuku.shouldShowRequestPermissionRationale()
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission(requestCode: Int) {
        try {
            if (isShizukuAvailable() && !hasPermission()) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (t: Throwable) {
            markFailed("Gagal meminta izin Shizuku: ${describe(t)}")
        }
    }

    /** Cek ringan tanpa menjalankan perintah: jalur shell ada dan binder-nya masih hidup. */
    fun isConnected(): Boolean {
        if (shell == null) return false
        return when (mode) {
            Mode.USER_SERVICE -> try {
                readerService?.asBinder()?.isBinderAlive == true
            } catch (_: Throwable) {
                false
            }
            Mode.DIRECT_SHELL -> isShizukuAvailable()
            Mode.NONE -> false
        }
    }

    /** Status terkini yang sudah direkonsiliasi dengan kondisi server Shizuku saat ini. */
    fun currentState(): State {
        if (!isShizukuAvailable()) return State.UNAVAILABLE
        if (!hasPermission()) return State.NO_PERMISSION
        if (phase != Phase.NONE) return State.BINDING
        return when (val current = state) {
            State.CONNECTED -> if (isConnected()) State.CONNECTED else State.FAILED
            State.UNAVAILABLE, State.NO_PERMISSION -> if (isConnected()) State.CONNECTED else State.IDLE
            else -> current
        }
    }

    fun describeShellUid(): String = when (shellUid) {
        ROOT_UID -> "uid 0 • root"
        SHELL_UID -> "uid 2000 • shell"
        -1 -> "uid tidak diketahui"
        else -> "uid $shellUid"
    }

    fun serverInfo(): String {
        return try {
            val version = Shizuku.getVersion()
            val serverUid = Shizuku.getUid()
            val modeLabel = when (serverUid) {
                ROOT_UID -> "root"
                SHELL_UID -> "ADB/Wireless debugging"
                else -> "uid $serverUid"
            }
            "Shizuku v$version • mode $modeLabel"
        } catch (_: Throwable) {
            "Server Shizuku tidak terbaca"
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Koneksi: UserService (maks 4 detik) → Direct Shell
    // ---------------------------------------------------------------------------------------------

    /** Hubungkan bila belum (dengan jeda coba-ulang otomatis 30 detik setelah gagal). */
    fun bindService(context: Context): Boolean = connect(context, force = false)

    /** Paksa ulang seluruh urutan koneksi sekarang (tombol di MainActivity). */
    fun reconnect(context: Context): Boolean = connect(context, force = true)

    /** Dipanggil berkala oleh layanan aksesibilitas. */
    fun ensureBound(context: Context) {
        if (!isConnected() && hasPermission()) {
            connect(context, force = false)
        }
    }

    private fun connect(context: Context, force: Boolean): Boolean {
        appContext = context.applicationContext
        if (!isShizukuAvailable()) {
            resetConnection()
            updateState(State.UNAVAILABLE, "Layanan Shizuku belum berjalan (pingBinder = false). Buka aplikasi Shizuku lalu tekan Start.")
            return false
        }
        if (!hasPermission()) {
            resetConnection()
            updateState(State.NO_PERMISSION, "Shizuku berjalan, tetapi aplikasi ini belum diberi izin.")
            return false
        }

        val attempt: Int
        synchronized(lock) {
            if (!force && isConnected()) return true
            if (!force && phase != Phase.NONE) return true
            if (!force && state == State.FAILED &&
                SystemClock.elapsedRealtime() - lastFailureAt < AUTO_RETRY_BACKOFF_MS
            ) {
                return false
            }
            attempt = attemptCounter.incrementAndGet()
            currentAttempt = attempt
            phase = Phase.USER_SERVICE
        }

        tearDownUserService(kill = true)
        clearActiveShell()

        val serverVersion = try {
            Shizuku.getVersion()
        } catch (_: Throwable) {
            -1
        }
        if (serverVersion in 0 until MIN_USER_SERVICE_SERVER_VERSION) {
            startDirectShellTest(attempt, "server Shizuku v$serverVersion belum mendukung UserService")
            return true
        }

        updateState(
            State.BINDING,
            "Mencoba UserService Shizuku (maks ${USER_SERVICE_TIMEOUT_MS / 1000} detik)…"
        )

        val connection = createConnection(attempt)
        try {
            val args = userServiceArgs ?: buildArgs(context).also { userServiceArgs = it }
            synchronized(lock) { activeConnection = connection }
            scheduleUserServiceTimeout(attempt)
            Shizuku.bindUserService(args, connection)
        } catch (t: Throwable) {
            cancelUserServiceTimeout()
            synchronized(lock) { activeConnection = null }
            startDirectShellTest(attempt, "bindUserService gagal (${describe(t)})")
        }
        return true
    }

    private fun buildArgs(context: Context): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuReaderService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("reader_shell")
            // SELALU false: flag debug membuat app_process ikut opsi JDWP/debuggable yang di sebagian
            // ROM Android 15 membuat UserService macet sebelum binder terkirim.
            .debuggable(false)
            .version(BuildConfig.VERSION_CODE)
    }

    private fun createConnection(attempt: Int): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            onUserServiceConnected(attempt, this, service)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            onUserServiceLost(attempt, "onServiceDisconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            onUserServiceLost(attempt, "onBindingDied")
        }
    }

    private fun scheduleUserServiceTimeout(attempt: Int) {
        val runnable = Runnable { onUserServiceTimeout(attempt) }
        synchronized(lock) {
            pendingTimeout?.let { mainHandler.removeCallbacks(it) }
            pendingTimeout = runnable
        }
        mainHandler.postDelayed(runnable, USER_SERVICE_TIMEOUT_MS)
    }

    private fun cancelUserServiceTimeout() {
        synchronized(lock) {
            pendingTimeout?.let { mainHandler.removeCallbacks(it) }
            pendingTimeout = null
        }
    }

    private fun onUserServiceTimeout(attempt: Int) {
        synchronized(lock) {
            if (attempt != currentAttempt || phase != Phase.USER_SERVICE) return
            pendingTimeout = null
        }
        // UserService macet: matikan proses app_process yang menggantung, lalu langsung uji Direct Shell
        // (tanpa menampilkan error timeout ke pengguna).
        tearDownUserService(kill = true)
        startDirectShellTest(attempt, "UserService tidak merespons dalam ${USER_SERVICE_TIMEOUT_MS / 1000} detik")
    }

    private fun onUserServiceConnected(attempt: Int, connection: ServiceConnection, binder: IBinder?) {
        val accept = synchronized(lock) {
            attempt == currentAttempt && (phase == Phase.USER_SERVICE || phase == Phase.DIRECT_TEST)
        }
        if (!accept) {
            // Callback basi dari percobaan lama: lepas koneksinya saja.
            val args = userServiceArgs
            if (args != null) {
                try {
                    Shizuku.unbindUserService(args, connection, false)
                } catch (_: Throwable) {
                }
            }
            return
        }
        cancelUserServiceTimeout()

        if (binder == null || !binder.pingBinder()) {
            tearDownUserService(kill = true)
            startDirectShellTest(attempt, "UserService mengembalikan binder kosong/mati")
            return
        }

        val reader = IShizukuReaderService.Stub.asInterface(binder)
        val pingOk = try {
            reader.ping()
        } catch (t: Throwable) {
            tearDownUserService(kill = true)
            startDirectShellTest(attempt, "ping() UserService gagal (${describe(t)})")
            return
        }
        if (!pingOk) {
            tearDownUserService(kill = true)
            startDirectShellTest(attempt, "ping() UserService mengembalikan false")
            return
        }

        val uid = try {
            reader.serviceUid()
        } catch (_: Throwable) {
            -1
        }
        val deathRecipient = IBinder.DeathRecipient { onUserServiceLost(attempt, "binder UserService mati") }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {
        }

        synchronized(lock) {
            if (attempt != currentAttempt) return
            phase = Phase.NONE
            mode = Mode.USER_SERVICE
            readerService = reader
            shell = UserServiceShell(reader)
            linkedBinder = binder
            linkedDeathRecipient = deathRecipient
            shellUid = uid
        }
        updateState(State.CONNECTED, "UserService IPC aktif • ping OK • ${describeShellUid()}")
    }

    private fun onUserServiceLost(attempt: Int, reason: String) {
        val wasActive = synchronized(lock) {
            attempt == currentAttempt && mode == Mode.USER_SERVICE
        }
        if (!wasActive) return
        tearDownUserService(kill = false)
        clearActiveShell()
        // UserService yang tadinya hidup mati: jangan berhenti di status gagal, langsung pindah ke Direct Shell.
        val newAttempt = synchronized(lock) {
            val next = attemptCounter.incrementAndGet()
            currentAttempt = next
            next
        }
        startDirectShellTest(newAttempt, "UserService terputus ($reason)")
    }

    private fun startDirectShellTest(attempt: Int, userServiceIssue: String) {
        synchronized(lock) {
            if (attempt != currentAttempt) return
            phase = Phase.DIRECT_TEST
        }
        updateState(
            State.BINDING,
            "UserService belum tersedia ($userServiceIssue). Menguji Direct Shell (newProcess)…"
        )

        worker.post {
            val startedAt = SystemClock.elapsedRealtime()
            val (exitCode, output) = runDirectShellCommand("id", DIRECT_TEST_TIMEOUT_MS)
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val uid = uidRegex.find(output)?.groupValues?.get(1)?.toIntOrNull()
            val privileged = uid == SHELL_UID || uid == ROOT_UID

            val stillCurrent = synchronized(lock) {
                val current = attempt == currentAttempt && phase == Phase.DIRECT_TEST
                if (current) {
                    phase = Phase.NONE
                    if (privileged) {
                        mode = Mode.DIRECT_SHELL
                        shell = DirectShell
                        readerService = null
                        shellUid = uid ?: -1
                    } else {
                        mode = Mode.NONE
                        shell = null
                    }
                }
                current
            }
            if (!stillCurrent) return@post

            if (privileged) {
                val uidPart = uidLabelRegex.find(output)?.value ?: "uid=$uid"
                val selinux = selinuxContextRegex.find(output)?.groupValues?.get(1)
                val idLine = if (selinux != null) "$uidPart • SELinux $selinux" else uidPart
                updateState(
                    State.CONNECTED,
                    "Direct Shell aktif • $idLine • $elapsedMs ms • UserService: $userServiceIssue"
                )
            } else {
                val detail = output.trim().ifEmpty { "(tanpa output)" }.take(300)
                markFailed(
                    "UserService: $userServiceIssue. Direct Shell newProcess(\"id\") gagal → exit=$exitCode • $detail"
                )
            }
        }
    }

    /**
     * Cek ulang koneksi aktif di thread latar (tombol "Cek Ulang" di MainActivity).
     * Hasilnya dikirim lewat [ConnectionListener]; bila gagal, urutan koneksi diulang otomatis.
     */
    fun verifyAsync(context: Context) {
        appContext = context.applicationContext
        val activeShell = shell
        val activeMode = mode
        if (activeShell == null || activeMode == Mode.NONE) {
            reconnect(context)
            return
        }
        worker.post {
            val startedAt = SystemClock.elapsedRealtime()
            val ok = when (activeMode) {
                Mode.USER_SERVICE -> activeShell.ping()
                Mode.DIRECT_SHELL -> {
                    val output = runDirectShellCommand("id", DIRECT_TEST_TIMEOUT_MS).second
                    val uid = uidRegex.find(output)?.groupValues?.get(1)?.toIntOrNull()
                    uid == SHELL_UID || uid == ROOT_UID
                }
                Mode.NONE -> false
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            if (ok && shell === activeShell) {
                updateState(
                    State.CONNECTED,
                    "${activeShell.modeName} aktif • cek ulang OK ($elapsedMs ms) • ${describeShellUid()}"
                )
            } else {
                mainHandler.post { reconnect(context) }
            }
        }
    }

    /** Putuskan semua jalur (dipanggil saat layanan aksesibilitas dimatikan). */
    fun unbindService() {
        resetConnection()
        updateState(State.IDLE, "Koneksi shell ditutup.")
    }

    private fun resetConnection() {
        synchronized(lock) {
            currentAttempt = attemptCounter.incrementAndGet()
            phase = Phase.NONE
        }
        cancelUserServiceTimeout()
        tearDownUserService(kill = true)
        clearActiveShell()
    }

    private fun clearActiveShell() {
        synchronized(lock) {
            shell = null
            readerService = null
            mode = Mode.NONE
        }
    }

    private fun tearDownUserService(kill: Boolean) {
        val connection: ServiceConnection?
        val binder: IBinder?
        val recipient: IBinder.DeathRecipient?
        synchronized(lock) {
            connection = activeConnection
            activeConnection = null
            binder = linkedBinder
            linkedBinder = null
            recipient = linkedDeathRecipient
            linkedDeathRecipient = null
            if (mode == Mode.USER_SERVICE) {
                mode = Mode.NONE
                shell = null
                readerService = null
            }
        }
        if (binder != null && recipient != null) {
            try {
                binder.unlinkToDeath(recipient, 0)
            } catch (_: Throwable) {
            }
        }
        val args = userServiceArgs ?: return
        if (connection != null) {
            try {
                Shizuku.unbindUserService(args, connection, false)
            } catch (_: Throwable) {
            }
            if (kill) {
                // remove = true → server Shizuku mematikan proses UserService yang menggantung.
                try {
                    Shizuku.unbindUserService(args, connection, true)
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Direct Shell: IShizukuService.newProcess
    // ---------------------------------------------------------------------------------------------

    /**
     * Menjalankan [command] lewat `sh -c` sebagai proses anak server Shizuku (tanpa UserService).
     * BLOCKING — jangan dipanggil dari main thread.
     *
     * @return Pair(exitCode, output). Output = stdout, ditambah baris "[stderr] …" dan/atau "[error] …"
     * bila ada. exitCode = -1 bila proses gagal dibuat atau melewati batas waktu.
     */
    fun runDirectShellCommand(command: String, timeoutMs: Long = DIRECT_DEFAULT_TIMEOUT_MS): Pair<Int, String> {
        val result = execDirect(command, timeoutMs)
        val text = buildString {
            append(String(result.stdout, Charsets.UTF_8).trimEnd())
            if (result.stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append("[stderr] ").append(result.stderr.trim())
            }
            val error = result.error
            if (error != null) {
                if (isNotEmpty()) append('\n')
                append("[error] ").append(error)
            }
        }
        return result.exitCode to text
    }

    /** Stdout saja (tanpa stderr), atau null bila proses gagal/timeout. Untuk XML uiautomator. */
    fun runDirectShellStdout(command: String, timeoutMs: Long = DIRECT_DEFAULT_TIMEOUT_MS): String? {
        val result = execDirect(command, timeoutMs)
        if (result.error != null) return null
        return String(result.stdout, Charsets.UTF_8)
    }

    /** Stdout mentah (mis. PNG dari `screencap -p`), atau null bila gagal/timeout/exit ≠ 0. */
    fun runDirectShellBytes(command: String, timeoutMs: Long = DIRECT_DEFAULT_TIMEOUT_MS): ByteArray? {
        val result = execDirect(command, timeoutMs)
        if (result.error != null || result.exitCode != 0) return null
        return result.stdout
    }

    private class DirectResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String,
        val error: String?
    )

    /** Abstraksi proses jarak jauh: AIDL IRemoteProcess atau java.lang.Process (fallback refleksi). */
    private interface RemoteProc {
        fun stdout(): InputStream
        fun stderr(): InputStream
        fun closeStdin()

        /** Exit code, atau null bila belum selesai dalam [timeoutMs] / gagal. Tidak pernah melempar. */
        fun waitFor(timeoutMs: Long): Int?
        fun destroy()
    }

    private class AidlRemoteProc(private val remote: IRemoteProcess) : RemoteProc {
        override fun stdout(): InputStream {
            val pfd = remote.inputStream ?: throw IllegalStateException("IRemoteProcess.getInputStream() = null")
            return ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }

        override fun stderr(): InputStream {
            val pfd = remote.errorStream ?: throw IllegalStateException("IRemoteProcess.getErrorStream() = null")
            return ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }

        override fun closeStdin() {
            try {
                remote.outputStream?.close()
            } catch (_: Throwable) {
            }
        }

        override fun waitFor(timeoutMs: Long): Int? {
            val safeTimeout = timeoutMs.coerceAtLeast(1L)
            try {
                if (!remote.alive()) {
                    return remote.exitValue()
                }
            } catch (_: Throwable) {
            }
            return try {
                if (remote.waitForTimeout(safeTimeout, TimeUnit.MILLISECONDS.name)) {
                    remote.exitValue()
                } else {
                    null
                }
            } catch (_: Throwable) {
                val deadline = SystemClock.elapsedRealtime() + safeTimeout
                try {
                    while (remote.alive()) {
                        if (SystemClock.elapsedRealtime() >= deadline) return null
                        Thread.sleep(20L)
                    }
                    remote.exitValue()
                } catch (_: Throwable) {
                    null
                }
            }
        }

        override fun destroy() {
            try {
                remote.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private class JavaRemoteProc(private val process: Process) : RemoteProc {
        override fun stdout(): InputStream = process.inputStream
        override fun stderr(): InputStream = process.errorStream

        override fun closeStdin() {
            try {
                process.outputStream.close()
            } catch (_: Throwable) {
            }
        }

        override fun waitFor(timeoutMs: Long): Int? {
            return try {
                if (process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)) {
                    process.exitValue()
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }

        override fun destroy() {
            try {
                process.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Membuat proses lewat `IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(...)`.
     * Fallback: refleksi ke `rikka.shizuku.Shizuku#newProcess` (private sejak API 13).
     */
    private fun openRemoteProcess(command: Array<String>): RemoteProc {
        val binder = Shizuku.getBinder()
            ?: throw IllegalStateException("Shizuku.getBinder() = null (binder belum diterima)")

        val aidlError: Throwable = try {
            val service = IShizukuService.Stub.asInterface(binder)
                ?: throw IllegalStateException("IShizukuService.Stub.asInterface() = null")
            val remote = service.newProcess(command, null, null)
            if (remote != null) return AidlRemoteProc(remote)
            IllegalStateException("IShizukuService.newProcess() mengembalikan null")
        } catch (t: Throwable) {
            // Izin ditolak: fallback refleksi pun akan ditolak, jadi langsung laporkan.
            if (t is SecurityException) throw t
            t
        }

        try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, command, null, null) as? Process
                ?: throw IllegalStateException("Shizuku.newProcess (refleksi) mengembalikan null")
            return JavaRemoteProc(process)
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            throw IllegalStateException(
                "newProcess gagal • AIDL: ${describe(aidlError)} • refleksi: ${describe(cause)}",
                cause
            )
        }
    }

    private fun execDirect(command: String, timeoutMs: Long): DirectResult {
        val process = try {
            openRemoteProcess(arrayOf("sh", "-c", command))
        } catch (t: Throwable) {
            onDirectChannelBroken(t)
            return DirectResult(-1, ByteArray(0), "", describe(t))
        }

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val stderrFuture = ioExecutor.submit(Callable {
            try {
                process.stderr().use { input -> String(readLimited(input, MAX_STDERR_BYTES), Charsets.UTF_8) }
            } catch (_: Throwable) {
                ""
            }
        })
        val stdoutFuture = ioExecutor.submit(Callable {
            process.stdout().use { input -> readLimited(input, MAX_STDOUT_BYTES) }
        })
        process.closeStdin()

        var error: String? = null
        var exitCode = -1
        val stdout: ByteArray = try {
            stdoutFuture.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            error = "Timeout $timeoutMs ms: perintah dihentikan paksa"
            process.destroy()
            stdoutFuture.cancel(true)
            ByteArray(0)
        } catch (t: Throwable) {
            error = "Gagal membaca stdout: ${describe(t.cause ?: t)}"
            process.destroy()
            ByteArray(0)
        }

        if (error == null) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(500L)
            val code = process.waitFor(remaining)
            if (code == null) {
                error = "Proses belum selesai setelah $timeoutMs ms (dihentikan paksa)"
                process.destroy()
            } else {
                exitCode = code
            }
        }

        val stderr = try {
            stderrFuture.get(1_000L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            stderrFuture.cancel(true)
            ""
        }
        return DirectResult(exitCode, stdout, stderr, error)
    }

    /** Membaca sampai EOF; byte di atas [maxBytes] tetap dikuras (agar proses tidak macet) tetapi dibuang. */
    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val room = maxBytes - output.size()
            if (room > 0) output.write(buffer, 0, minOf(read, room))
        }
        return output.toByteArray()
    }

    /** newProcess sendiri gagal (bukan exit code perintah): kanal Direct Shell rusak → turunkan status. */
    private fun onDirectChannelBroken(t: Throwable) {
        val wasDirect = synchronized(lock) {
            val direct = mode == Mode.DIRECT_SHELL
            if (direct) {
                mode = Mode.NONE
                shell = null
            }
            direct
        }
        if (wasDirect) {
            markFailed("Direct Shell terputus: ${describe(t)}")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Utilitas status
    // ---------------------------------------------------------------------------------------------

    private fun publishDerivedState() {
        when (val derived = currentState()) {
            State.UNAVAILABLE -> updateState(derived, "Layanan Shizuku belum berjalan (pingBinder = false).")
            State.NO_PERMISSION -> updateState(derived, "Shizuku berjalan, tetapi aplikasi ini belum diberi izin.")
            else -> updateState(derived, statusMessage)
        }
    }

    private fun markFailed(message: String) {
        lastFailureAt = SystemClock.elapsedRealtime()
        updateState(State.FAILED, message)
    }

    private fun updateState(newState: State, message: String) {
        state = newState
        statusMessage = message
        if (newState == State.FAILED) {
            Log.w(TAG, message)
        } else {
            Log.i(TAG, "$newState [$mode]: $message")
        }
        for (listener in listeners) {
            try {
                listener.onShizukuStateChanged(newState, message)
            } catch (t: Throwable) {
                Log.w(TAG, "Listener Shizuku melempar error", t)
            }
        }
    }

    private fun describe(t: Throwable?): String {
        if (t == null) return "-"
        val detail = t.message?.take(200)
        return if (detail.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $detail"
    }
}
