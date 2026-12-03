package com.scrcpy.remote.session

import android.util.Log
import com.scrcpy.remote.adb.AdbDeviceConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * The ADB connection and the transfers running on it, held for the whole process rather than for
 * one screen.
 *
 * A download of a few gigabytes takes far longer than a user keeps one screen open, and Android
 * freezes a background process that has no foreground service. Both problems had the same
 * symptom: the transfer simply stopped. Keeping the connection and the transfer scope here means
 * leaving the file manager — or turning the screen off — no longer cancels anything; the screen
 * becomes a view onto work that continues without it.
 */
object FileManagerSession {

    enum class TransferKind { DOWNLOAD, UPLOAD }

    /** What the one in-flight transfer is doing, and how far it has got. */
    data class TransferState(
        val running: Boolean = false,
        val kind: TransferKind = TransferKind.DOWNLOAD,
        val name: String = "",
        val transferred: Long = 0,
        val total: Long = 0,
        val bytesPerSecond: Long = 0,
        /** True while a dropped connection is being resumed from where it stopped. */
        val retrying: Boolean = false,
    ) {
        /** 0–100, or 0 when the total is not known. */
        val percent: Int
            get() = if (total <= 0) 0 else ((transferred * 100) / total).toInt().coerceIn(0, 100)

        /** Remaining time in milliseconds, or 0 when it cannot be estimated yet. */
        val remainingMs: Long
            get() {
                if (total <= 0 || bytesPerSecond <= 0) return 0
                val left = total - transferred
                if (left <= 0) return 0
                return (left * 1000) / bytesPerSecond
            }
    }

    /**
     * Outlives every screen. `SupervisorJob` so one failed transfer does not take the next one
     * down with it.
     */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * One sync transaction at a time on the shared connection.
     *
     * Downloads now run on this session's scope rather than a screen's, so the lock has to live
     * here too — otherwise an upload from the file manager and a queued download could interleave
     * two `SEND`/`RECV` streams on the same socket.
     */
    val syncLock = Mutex()

    private val _transfer = MutableStateFlow(TransferState())
    val transfer: StateFlow<TransferState> = _transfer.asStateFlow()

    @Volatile
    var connection: AdbDeviceConnection? = null
        private set

    @Volatile
    var host: String = ""
        private set

    @Volatile
    var port: Int = 5555
        private set

    /** Whether a screen is currently watching this session. */
    @Volatile
    var attached: Boolean = false
        private set

    /** Start of the current speed sample window. */
    @Volatile private var sampledAt = 0L
    @Volatile private var sampledBytes = 0L

    /** The existing connection, when it is the device the caller just asked for. */
    fun connectionFor(host: String, port: Int): AdbDeviceConnection? =
        connection?.takeIf { this.host == host && this.port == port }

    /** Keeps an existing connection for the screen that is (re)opening it. */
    fun attachExisting(host: String, port: Int) {
        this.host = host
        this.port = port
        attached = true
    }

    fun attach(device: AdbDeviceConnection, host: String, port: Int) {
        connection = device
        this.host = host
        this.port = port
        attached = true
    }

    /**
     * The screen has gone. A transfer in flight keeps the connection open until it finishes,
     * because closing the socket under it would abandon the very download the user is waiting for.
     */
    fun detach() {
        attached = false
        closeIfIdle()
    }

    fun beginTransfer(kind: TransferKind, name: String, total: Long, transferred: Long = 0) {
        sampledAt = System.currentTimeMillis()
        sampledBytes = transferred
        _transfer.value = TransferState(
            running = true, kind = kind, name = name, transferred = transferred, total = total,
        )
    }

    fun updateProgress(transferred: Long) {
        val current = _transfer.value
        if (!current.running) return
        // Speed is sampled over a window rather than per callback: the progress hook fires every
        // 64 KiB, which is far too short an interval to read a rate from.
        val now = System.currentTimeMillis()
        val elapsed = now - sampledAt
        val speed = if (elapsed >= SPEED_SAMPLE_MS) {
            val rate = ((transferred - sampledBytes) * 1000) / elapsed
            sampledAt = now
            sampledBytes = transferred
            rate.coerceAtLeast(0)
        } else {
            current.bytesPerSecond
        }
        _transfer.value = current.copy(transferred = transferred, bytesPerSecond = speed)
    }

    /** Marks the transfer as paused for a resume attempt, so the notification can say so. */
    fun markRetrying(retrying: Boolean) {
        val current = _transfer.value
        if (!current.running) return
        if (current.retrying == retrying) return
        _transfer.value = current.copy(retrying = retrying)
    }

    /**
     * Ends the transfer and lets the connection go when nothing else needs it.
     *
     * The state is cleared here rather than by the screen because the screen may already be gone;
     * whoever comes back reads [transfer] and finds nothing running, which is the truth.
     */
    fun finishTransfer() {
        _transfer.value = TransferState()
        closeIfIdle()
    }

    /** Closes the connection (and any transfer) outright. */
    fun close() {
        val device = connection
        connection = null
        attached = false
        _transfer.value = TransferState()
        runCatching { device?.disconnect() }
            .onFailure { Log.w(TAG, "Closing the file manager connection failed", it) }
    }

    /**
     * Closes only when nobody is looking and nothing is running.
     *
     * A finished download leaves the connection idle; without this the socket would sit open
     * until the process died, which on a device that values battery is not free.
     */
    private fun closeIfIdle() {
        if (attached) return
        if (_transfer.value.running) return
        val device = connection ?: return
        connection = null
        runCatching { device.disconnect() }
            .onFailure { Log.w(TAG, "Closing the idle file manager connection failed", it) }
    }

    private const val TAG = "FileManagerSession"

    /** Long enough for a stable rate, short enough that the notification feels live. */
    private const val SPEED_SAMPLE_MS = 700L
}
