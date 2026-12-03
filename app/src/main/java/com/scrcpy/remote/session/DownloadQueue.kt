package com.scrcpy.remote.session

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.scrcpy.remote.R
import com.scrcpy.remote.adb.AdbDeviceConnection
import com.scrcpy.remote.adb.AdbStreamChannel
import com.scrcpy.remote.adb.AdbSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.OutputStream

/**
 * The downloads the user has asked for, queued and remembered.
 *
 * Two things used to be lost when a connection dropped: the task itself, and the knowledge of how
 * much of it had landed. Both are kept here, outside every screen, so reopening the file manager —
 * or reconnecting after the phone spent the night asleep — offers the transfer again instead of a
 * list that has forgotten it ever existed. One transfer runs at a time: the sync channel it uses
 * is a single stream on one connection, and a device's storage is the bottleneck anyway.
 */
object DownloadQueue {

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /** Guards task list, queue and token together; the worker runs on IO while taps arrive on main. */
    private val guard = Any()

    private val queue = ArrayDeque<Long>()

    /** Ids that must ignore the bytes already on disk, because the user asked to start over. */
    private val freshStarts = HashSet<Long>()

    private var context: Context? = null
    private var worker: Job? = null
    private var activeId: Long? = null

    @Volatile private var token = 0

    /** Loads the stored tasks once, so the screen has something to show before anything runs. */
    fun ensureLoaded(context: Context) {
        synchronized(guard) {
            if (this.context != null) return
            val app = context.applicationContext
            this.context = app
            _tasks.value = DownloadStore.load(app).sortedBy { it.updatedAt }
        }
    }

    /**
     * Adds [remotePath] to the queue, writing it to the document at [uri].
     *
     * The size is passed in because the browser already read it; when it is unknown the task still
     * works, it just cannot show a percentage.
     */
    fun enqueue(
        context: Context,
        host: String,
        port: Int,
        remotePath: String,
        uri: Uri,
        total: Long,
    ): Long {
        ensureLoaded(context)
        val id = synchronized(guard) {
            var candidate = System.currentTimeMillis()
            while (_tasks.value.any { it.id == candidate }) candidate++
            candidate
        }
        val task = DownloadTask(
            id = id,
            name = remotePath.substringAfterLast('/'),
            remotePath = remotePath,
            uri = uri.toString(),
            host = host,
            port = port,
            total = total,
            transferred = 0,
            status = DownloadTask.Status.QUEUED,
        )
        synchronized(guard) {
            _tasks.value = _tasks.value + task
            queue.addLast(id)
            persist()
        }
        startWorker()
        return id
    }

    /** Puts a paused task back in the queue. A finished one is left alone. */
    fun resume(context: Context, id: Long) {
        ensureLoaded(context)
        synchronized(guard) {
            val task = _tasks.value.firstOrNull { it.id == id } ?: return
            if (task.status == DownloadTask.Status.DONE) return
            // Already in flight; queuing it again would download the same file twice.
            if (activeId == id) return
            if (!queue.contains(id)) queue.addLast(id)
            _tasks.value = _tasks.value.map {
                if (it.id == id) it.copy(status = DownloadTask.Status.QUEUED, message = null) else it
            }
            persist()
        }
        startWorker()
    }

    fun resumeAll(context: Context) {
        ensureLoaded(context)
        synchronized(guard) {
            val pending = _tasks.value.filter { !it.finished && it.id != activeId }
            if (pending.isEmpty()) return
            pending.forEach { if (!queue.contains(it.id)) queue.addLast(it.id) }
            _tasks.value = _tasks.value.map {
                if (it.finished) it else it.copy(status = DownloadTask.Status.QUEUED)
            }
            persist()
        }
        startWorker()
    }

    /**
     * Starts a task over from byte zero.
     *
     * Used when what landed cannot be trusted — a failed hash comparison, or a file the user
     * replaced by hand. The document is truncated by the first write, so the offset is reset here
     * rather than patched later.
     */
    fun restart(context: Context, id: Long) {
        ensureLoaded(context)
        synchronized(guard) {
            if (_tasks.value.none { it.id == id }) return
            // A restart of the task that is currently running has to stop it first, or two loops
            // would write to the same document at once.
            if (activeId == id) token++
            freshStarts.add(id)
            _tasks.value = _tasks.value.map {
                if (it.id == id) {
                    it.copy(status = DownloadTask.Status.QUEUED, transferred = 0, message = null)
                } else it
            }
            if (!queue.contains(id)) queue.addLast(id)
            persist()
        }
        startWorker()
    }

    /**
     * Picks up what this device left unfinished, once a connection is up again.
     *
     * A task that stopped because the link dropped is a continuation the user already asked for,
     * and losing it on reconnect is exactly what made the old resume feel broken. One they paused
     * by hand carries no message, so it stays paused: the difference is deliberate.
     */
    fun resumeInterrupted(context: Context, host: String, port: Int) {
        ensureLoaded(context)
        synchronized(guard) {
            val candidates = _tasks.value.filter {
                !it.finished && it.status == DownloadTask.Status.PAUSED &&
                    it.message != null && it.host == host && it.port == port && it.id != activeId
            }
            if (candidates.isEmpty()) return
            val ids = candidates.mapTo(HashSet()) { it.id }
            candidates.forEach { if (!queue.contains(it.id)) queue.addLast(it.id) }
            _tasks.value = _tasks.value.map {
                if (it.id in ids) it.copy(status = DownloadTask.Status.QUEUED) else it
            }
            persist()
        }
        startWorker()
    }

    /** Stops a task where it is; the bytes written so far are the resume point. */
    fun pause(context: Context, id: Long) {
        ensureLoaded(context)
        synchronized(guard) {
            queue.remove(id)
            if (activeId == id) token++
            _tasks.value = _tasks.value.map {
                if (it.id == id && !it.finished) {
                    it.copy(status = DownloadTask.Status.PAUSED, updatedAt = System.currentTimeMillis())
                } else it
            }
            persist()
        }
    }

    /** Stops everything; used when the connection is being closed on purpose. */
    fun pauseAll(context: Context) {
        ensureLoaded(context)
        synchronized(guard) {
            queue.clear()
            if (activeId != null) token++
            _tasks.value = _tasks.value.map {
                if (it.finished) it
                else it.copy(status = DownloadTask.Status.PAUSED, updatedAt = System.currentTimeMillis())
            }
            persist()
        }
    }

    /**
     * Forgets a task. The partly downloaded document is left on disk: deleting a file the user
     * chose from the system picker is not this list's decision to make.
     */
    fun remove(context: Context, id: Long) {
        ensureLoaded(context)
        synchronized(guard) {
            queue.remove(id)
            if (activeId == id) token++
            _tasks.value = _tasks.value.filterNot { it.id == id }
            persist()
        }
    }

    fun clearFinished(context: Context) {
        ensureLoaded(context)
        synchronized(guard) {
            _tasks.value = _tasks.value.filterNot { it.finished }
            persist()
        }
    }

    private fun persist() {
        val app = context ?: return
        DownloadStore.save(app, _tasks.value)
    }

    /** Rewrites one task in place; a task that has been removed in the meantime is left alone. */
    private fun applyTask(id: Long, persist: Boolean = true, change: (DownloadTask) -> DownloadTask) {
        synchronized(guard) {
            val current = _tasks.value
            val index = current.indexOfFirst { it.id == id }
            if (index < 0) return
            val updated = change(current[index])
            _tasks.value = current.toMutableList().also { it[index] = updated }
            if (persist) this.persist()
        }
    }

    /**
     * Runs queued tasks one after another.
     *
     * The foreground service is started once for the whole batch and stopped when the queue
     * empties: it can only be started while the app is in front, so restarting it between two
     * files would fail exactly when the user has put the phone down.
     */
    private fun startWorker() {
        synchronized(guard) {
            if (worker?.isActive == true) return
            val app = context ?: return
            worker = FileManagerSession.scope.launch {
                var serviceUp = false
                while (true) {
                    val next = synchronized(guard) { queue.removeFirstOrNull() } ?: break
                    if (!serviceUp) {
                        FileTransferService.start(app)
                        serviceUp = true
                    }
                    runTask(app, next)
                }
                // Only tear down what this queue owns: an upload started from the file manager
                // shares the session state and the notification.
                val state = FileManagerSession.transfer.value
                if (!state.running || state.kind == FileManagerSession.TransferKind.DOWNLOAD) {
                    FileManagerSession.finishTransfer()
                    if (serviceUp) FileTransferService.stop(app)
                }
            }
        }
    }

    /** One task, with the retry ladder that turns a brief dropout into a pause rather than a loss. */
    private suspend fun runTask(context: Context, id: Long) {
        val stored = synchronized(guard) { _tasks.value.firstOrNull { it.id == id } } ?: return
        if (stored.finished) return
        val active = FileManagerSession.connection
        if (active == null) {
            applyTask(id) {
                it.copy(
                    status = DownloadTask.Status.PAUSED,
                    message = context.getString(R.string.download_queue_no_connection),
                )
            }
            return
        }

        var done = stored.transferred
        // The document decides how much has really landed: the saved offset can lag behind by the
        // last progress window, and resuming from a stale offset would duplicate bytes.
        val onDisk = documentSize(context, stored.localUri) ?: 0L
        val startOver = synchronized(guard) { freshStarts.remove(id) } == true
        when {
            startOver -> done = 0
            stored.transferred > 0 && stored.total > 0 && onDisk >= stored.total -> {
                // Already complete: an interrupted final write, or a task paused at 100%.
                applyTask(id) {
                    it.copy(status = DownloadTask.Status.DONE, transferred = onDisk, message = null)
                }
                return
            }
            stored.transferred > 0 && onDisk > 0 -> done = onDisk
        }

        val mine = synchronized(guard) {
            activeId = id
            ++token
        }
        applyTask(id) {
            it.copy(status = DownloadTask.Status.RUNNING, transferred = done, message = null)
        }
        FileManagerSession.beginTransfer(
            FileManagerSession.TransferKind.DOWNLOAD, stored.name, stored.total, done)
        FileTransferService.update(FileManagerSession.transfer.value)

        var attempt = 0
        var resumed = done > 0
        var lastNotify = 0L
        var lastSave = 0L

        fun report(bytes: Long) {
            if (bytes == done) return
            done = bytes
            FileManagerSession.updateProgress(bytes)
            val now = System.currentTimeMillis()
            // The progress callback fires every 64 KiB. Pushing each one into the task list would
            // recompose the whole screen a hundred times a second for a number nobody can read
            // that fast; the same window as the notification is plenty.
            if (now - lastNotify < NOTIFY_INTERVAL_MS) return
            lastNotify = now
            val save = now - lastSave >= SAVE_INTERVAL_MS
            if (save) lastSave = now
            applyTask(id, persist = save) { it.copy(transferred = bytes) }
            FileTransferService.update(FileManagerSession.transfer.value)
        }

        val pulled = runCatching {
            while (true) {
                try {
                    val startedAt = pullOnce(
                        active = active,
                        context = context,
                        uri = stored.localUri,
                        remotePath = stored.remotePath,
                        offset = done,
                        isCancelled = { token != mine },
                        onProgress = { bytes -> report(bytes) },
                    )
                    if (startedAt > 0) resumed = true
                    break
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    // Paused or removed by the user: not a failure, and not to be retried.
                    if (token != mine) throw error
                    attempt++
                    if (attempt > MAX_RESUME_ATTEMPTS) throw error
                    // The broken stream was closed, which flushed whatever the provider had
                    // buffered. Reading the size back is what keeps the retry from either
                    // skipping bytes or deciding the document does not match and starting over.
                    val flushed = documentSize(context, stored.localUri) ?: 0L
                    if (flushed > done && (stored.total <= 0 || flushed < stored.total)) {
                        done = flushed
                        FileManagerSession.updateProgress(done)
                    }
                    FileManagerSession.markRetrying(true)
                    FileTransferService.update(FileManagerSession.transfer.value)
                    delay(resumeBackoffMs(attempt))
                    FileManagerSession.markRetrying(false)
                }
            }
        }
        FileManagerSession.markRetrying(false)

        if (token != mine) {
            // Paused: the record already says so, and the bytes on disk are the resume point.
            applyTask(id) {
                if (it.finished) it else it.copy(transferred = done, status = DownloadTask.Status.PAUSED)
            }
            synchronized(guard) { if (activeId == id) activeId = null }
            return
        }
        synchronized(guard) { if (activeId == id) activeId = null }

        // A resume can land on the wrong byte without changing the file's length, so a transfer
        // that had to pick up mid-file is checked against the device's own digest.
        val verified = if (pulled.isSuccess && resumed && stored.total > 0) {
            verifyDownload(active, context, stored.localUri, stored.remotePath)
        } else {
            null
        }
        val messageId: Int = pulled.fold(
            onSuccess = {
                when (verified) {
                    true -> R.string.remote_files_saved_verified
                    false -> R.string.remote_files_verify_failed
                    null -> R.string.remote_files_saved
                }
            },
            onFailure = { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Downloading a remote file failed", error)
                transferFailureNotice(error, R.string.remote_files_download_failed)
            },
        )
        val message = context.getString(messageId, stored.name)
        val ok = pulled.isSuccess && verified != false
        applyTask(id) {
            it.copy(
                status = if (ok) DownloadTask.Status.DONE else DownloadTask.Status.PAUSED,
                transferred = if (ok) maxOf(done, it.total) else done,
                message = message,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    /**
     * One attempt at the transfer, continuing from [offset].
     *
     * Returns the offset it actually started at: a provider that will not append forces a fresh
     * start, and the caller has to know so the progress is not counted twice.
     */
    private suspend fun pullOnce(
        active: AdbDeviceConnection,
        context: Context,
        uri: Uri,
        remotePath: String,
        offset: Long,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): Long {
        val destination = openDestination(context, uri, offset)
            ?: throw IOException("Could not open the destination file for writing")
        if (destination.offset != offset) onProgress(0L)
        try {
            FileManagerSession.syncLock.withLock {
                if (destination.offset == 0L) {
                    AdbSync.pull(
                        openChannel = { AdbStreamChannel(active.openSync()) },
                        remotePath = remotePath,
                        sink = destination.stream,
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                } else {
                    val command = "tail -c +${destination.offset + 1} " +
                        "'${RemoteFiles.shellQuote(remotePath)}' 2>/dev/null"
                    AdbSync.pullFrom(
                        openStream = { active.openShell(command).openInputStream() },
                        offset = destination.offset,
                        sink = destination.stream,
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                }
            }
        } finally {
            // Closing belongs to the transfer, not to tidying up: a document provider holds the
            // bytes in a buffer until the stream is closed, so leaving it open truncates a large
            // download on disk — which the user sees as "the download failed".
            destination.stream.close()
        }
        return destination.offset
    }

    private class Destination(val stream: OutputStream, val offset: Long)

    /**
     * Opens the destination for a resume when the document really holds [offset] bytes, and for a
     * fresh write otherwise.
     *
     * Append mode is not universal: a provider that ignores it would start writing at zero, so the
     * size is read back before the first byte is written past it.
     */
    private fun openDestination(context: Context, uri: Uri, offset: Long): Destination? {
        if (offset > 0) {
            val resumed = runCatching { context.contentResolver.openOutputStream(uri, "wa") }.getOrNull()
            if (resumed != null) {
                if (documentSize(context, uri) == offset) return Destination(resumed, offset)
                runCatching { resumed.close() }
            }
        }
        val fresh = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: runCatching { context.contentResolver.openOutputStream(uri) }.getOrNull()
            ?: return null
        return Destination(fresh, 0L)
    }

    /** The size a document provider reports, or null when it does not say. */
    private fun documentSize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index)
            }
    }.getOrNull()

    /** Compares the saved file with the device's own digest. Null means it could not be checked. */
    private fun verifyDownload(
        active: AdbDeviceConnection,
        context: Context,
        uri: Uri,
        remotePath: String,
    ): Boolean? {
        val remote = runCatching {
            active.runShellCommand(
                "sha256sum '${RemoteFiles.shellQuote(remotePath)}' 2>/dev/null | cut -d' ' -f1",
                timeoutMs = VERIFY_TIMEOUT_MS,
            ).trim().lowercase()
        }.getOrNull()?.takeIf { it.length == 64 } ?: return null
        val local = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(VERIFY_CHUNK)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }.getOrNull() ?: return null
        return local == remote
    }

    /** Waits 2s, 4s, 8s, 16s then 30s between attempts; long enough to outlast a brief dropout. */
    private fun resumeBackoffMs(attempt: Int): Long =
        minOf(MAX_BACKOFF_MS, 2_000L * (1L shl (attempt - 1).coerceAtMost(4)))

    private const val TAG = "DownloadQueue"

    /** How many times a dropped download is resumed before it is parked as paused. */
    private const val MAX_RESUME_ATTEMPTS = 6

    private const val MAX_BACKOFF_MS = 30_000L

    /** Notification refreshes are throttled; the progress callback fires every 64 KiB. */
    private const val NOTIFY_INTERVAL_MS = 300L

    /** How often the resume offset is written to disk. */
    private const val SAVE_INTERVAL_MS = 2_000L

    /** Hashing a multi-gigabyte file on the device takes far longer than a shell query. */
    private const val VERIFY_TIMEOUT_MS = 300_000L

    private const val VERIFY_CHUNK = 64 * 1024
}
