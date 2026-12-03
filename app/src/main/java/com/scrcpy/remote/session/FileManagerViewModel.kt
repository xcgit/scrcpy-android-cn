package com.scrcpy.remote.session

import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scrcpy.remote.R
import com.scrcpy.remote.adb.AdbDeviceConnection
import com.scrcpy.remote.adb.AdbStreamChannel
import com.scrcpy.remote.adb.AdbSync
import com.scrcpy.remote.scrcpy.RemoteFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException

/**
 * A file manager session that talks to a device over ADB only.
 *
 * Unlike [MirrorViewModel], this never deploys the scrcpy server or opens video, audio or control
 * sockets. It only needs the ADB connection: shell commands list and delete files, and the sync
 * service transfers them. Keeping it separate means browsing files does not hold the screen on,
 * does not start a video stream, and can be left open while the user decides whether to mirror.
 */
class FileManagerViewModel(app: Application) : AndroidViewModel(app) {

    /** Connection lifecycle, independent of the (reusable) file-list state. */
    data class ConnectionState(
        val connecting: Boolean = true,
        val connected: Boolean = false,
        val message: String? = null,
        val host: String = "",
        val port: Int = 5555,
    )

    private val _connection = MutableStateFlow(ConnectionState())
    val connection = _connection.asStateFlow()

    private val _files = MutableStateFlow(RemoteFilesState())
    val files = _files.asStateFlow()

    /**
     * One ADB connection at a time; one sync transaction at a time on that connection.
     *
     * The connection lives in [FileManagerSession], not here, so closing this screen no longer
     * takes down a download that is still running.
     */
    private val adb: AdbDeviceConnection? get() = FileManagerSession.connection
    private var connectJob: Job? = null
    private val syncLock get() = FileManagerSession.syncLock

    /**
     * The download list, shared with the process so a task survives this screen.
     *
     * Downloads are queued in [DownloadQueue] rather than launched here: the queue outlives the
     * ViewModel, which is what makes "continue after reconnecting" possible at all.
     */
    val downloads = DownloadQueue.tasks

    init {
        DownloadQueue.ensureLoaded(app)
        // A transfer that started before this screen opened is still running; adopt it so the
        // list shows the same progress the notification does instead of looking idle.
        viewModelScope.launch {
            FileManagerSession.transfer.collect { transfer ->
                val downloading = transfer.kind == FileManagerSession.TransferKind.DOWNLOAD
                _files.value = _files.value.copy(
                    downloading = transfer.name.takeIf { transfer.running && downloading },
                    downloadedBytes = if (downloading) transfer.transferred else 0,
                    uploading = transfer.name.takeIf { transfer.running && !downloading },
                    uploadedBytes = if (transfer.running && !downloading) transfer.transferred else 0,
                    transferTotal = if (transfer.running) transfer.total else 0,
                )
            }
        }
    }

    /** Loads the device list once the handshake has completed. */
    fun connect(host: String, port: Int) {
        // Reuse a live connection. Leaving this screen while a download runs keeps the socket
        // open on purpose, so reconnecting would open a second one to the same device.
        if (FileManagerSession.connectionFor(host, port) != null) {
            FileManagerSession.attachExisting(host, port)
            _connection.value = ConnectionState(
                connecting = false, connected = true, host = host, port = port,
            )
            DownloadQueue.resumeInterrupted(getApplication(), host, port)
            loadFiles(RemoteFiles.DEFAULT_DIRECTORY)
            return
        }
        connectJob?.cancel()
        _connection.value = ConnectionState(connecting = true, host = host, port = port)
        val token = ++connectionGeneration
        connectJob = FileManagerSession.scope.launch {
            // Created inside try so a key/identity failure is reported instead of leaving the
            // screen spinning forever with no error.
            var connection: AdbDeviceConnection? = null
            try {
                connection = AdbDeviceConnection.create(getApplication())
                val active = connection!!
                active.setUserAuthorisationListener {
                    if (token == connectionGeneration) {
                        _connection.value = _connection.value.copy(
                            message = getApplication<Application>().getString(R.string.file_manager_authorize),
                        )
                    }
                }
                if (!active.connect(host, port)) {
                    throw IOException("The device did not finish the ADB handshake")
                }
                if (token != connectionGeneration) {
                    active.disconnect()
                    return@launch
                }
                // The screen may have closed while the handshake was still running; nobody would
                // ever disconnect this connection then.
                if (released) {
                    active.disconnect()
                    return@launch
                }
                FileManagerSession.attach(active, host, port)
                // connecting defaults to true; leaving it set would keep the screen stuck on
                // "connecting" even though the handshake succeeded and the listing can load.
                _connection.value = ConnectionState(
                    connecting = false, connected = true, host = host, port = port,
                )
                // Reconnected: continue whatever this device left half-downloaded.
                DownloadQueue.resumeInterrupted(getApplication(), host, port)
                loadFiles(RemoteFiles.DEFAULT_DIRECTORY)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                runCatching { connection?.disconnect() }
                if (token == connectionGeneration) {
                    _connection.value = ConnectionState(
                        connecting = false,
                        message = getApplication<Application>().getString(
                            R.string.file_manager_connect_failed, host, port),
                    )
                }
            }
        }
    }

    private var connectionGeneration = 0

    /** Set once the screen is gone, so a late handshake does not attach a connection to nothing. */
    @Volatile private var released = false

    /** Clears a stale result message shown under the file list. */
    fun clearResult() {
        _files.value = _files.value.copy(result = null)
    }

    /**
     * Paths the user has ticked. Empty means the list browses normally: tapping a folder opens
     * it and tapping a file downloads it, instead of ticking things.
     */
    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection = _selection.asStateFlow()

    /** The folder browser shown while choosing where a move should land. */
    data class PickerState(
        val directory: String = RemoteFiles.DEFAULT_DIRECTORY,
        val entries: List<RemoteFiles.Entry> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
    )

    private val _picker = MutableStateFlow<PickerState?>(null)
    val picker = _picker.asStateFlow()

    fun toggleSelection(entry: RemoteFiles.Entry) {
        val current = _selection.value
        _selection.value = if (entry.path in current) current - entry.path else current + entry.path
    }

    fun clearSelection() {
        _selection.value = emptySet()
    }

    /** Ticks everything that may be changed; system-owned paths stay out of reach. */
    fun selectAll() {
        _selection.value = _files.value.entries
            .filter { RemoteFiles.canModify(it.path) }
            .map { it.path }
            .toSet()
    }

    /**
     * Renames one entry inside its own folder, refusing names that are not one path segment and
     * refusing to replace an existing sibling.
     */
    fun renameEntry(entry: RemoteFiles.Entry, newName: String) {
        val active = adb
        val context = getApplication<Application>()
        if (active == null) {
            _files.value = _files.value.copy(result = context.getString(R.string.file_manager_not_connected))
            return
        }
        val trimmed = newName.trim()
        if (!RemoteFiles.isValidName(trimmed)) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_name_invalid))
            return
        }
        if (!RemoteFiles.canModify(entry.path)) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_forbidden_selection))
            return
        }
        if (trimmed == entry.name) {
            clearSelection()
            return
        }
        val parent = RemoteFiles.parent(entry.path) ?: RemoteFiles.DEFAULT_DIRECTORY
        val destination = RemoteFiles.join(parent, trimmed)
        // A rename is not a transfer: sharing the transfer counter would have it cancel a
        // download that happens to be running at the same time.
        val token = ++operationGeneration
        _files.value = _files.value.copy(result = null)
        FileManagerSession.scope.launch {
            val output = runCatching {
                active.runShellCommand(RemoteFiles.relocateCommand(entry.path, destination))
            }
            if (token != operationGeneration) return@launch
            val outcome = output.map { RemoteFiles.lastOutcome(it) }.getOrNull()
            val message = when (outcome) {
                "OK" -> context.getString(R.string.remote_files_rename_done, trimmed)
                "EXISTS" -> context.getString(R.string.remote_files_rename_failed)
                else -> {
                    output.exceptionOrNull()?.let {
                        if (it is CancellationException) throw it
                        android.util.Log.w(TAG, "Renaming a remote file failed", it)
                    }
                    context.getString(R.string.remote_files_rename_failed)
                }
            }
            clearSelection()
            // The name on screen is the old one, so the listing has to be read again; passing the
            // message into the reload keeps it from being cleared as the list refreshes.
            loadFiles(notice = message)
        }
    }

    /** Opens the folder browser at the folder currently on screen. */
    fun openMovePicker() {
        val start = _files.value.directory
        _picker.value = PickerState(directory = start)
        browsePicker(start)
    }

    fun closeMovePicker() {
        _picker.value = null
    }

    /** Lists only the subfolders of [directory] for the move destination chooser. */
    fun browsePicker(directory: String) {
        val active = adb ?: return
        val current = _picker.value ?: return
        _picker.value = current.copy(directory = directory, loading = true, error = null)
        FileManagerSession.scope.launch {
            val context = getApplication<Application>()
            val entries = runCatching {
                active.runShellCommand(RemoteFiles.listCommand(directory))
            }.map { RemoteFiles.parseListing(directory, it).filter { entry -> entry.isDirectory } }
                .getOrNull()
            // Ignore a late answer for a folder the user has already left.
            if (_picker.value?.directory != directory) return@launch
            _picker.value = PickerState(
                directory = directory,
                entries = entries ?: emptyList(),
                loading = false,
                error = if (entries == null) context.getString(R.string.remote_files_list_failed) else null,
            )
        }
    }

    /** Moves the ticked entries into [targetDirectory]. */
    fun moveSelectionTo(targetDirectory: String) {
        _picker.value = null
        moveEntries(_selection.value.toList(), targetDirectory)
    }

    /**
     * Moves [paths] into [targetDirectory] in one round trip.
     *
     * Nothing is overwritten: a name already present in the target is reported instead, because a
     * silent replace is exactly the kind of loss this screen should not risk.
     */
    fun moveEntries(paths: List<String>, targetDirectory: String) {
        val active = adb
        val context = getApplication<Application>()
        if (active == null) {
            _files.value = _files.value.copy(result = context.getString(R.string.file_manager_not_connected))
            return
        }
        val allowed = paths.filter { RemoteFiles.canModify(it) }
        if (allowed.isEmpty() || !RemoteFiles.canModify(targetDirectory)) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_forbidden_selection))
            return
        }
        // Moving a folder into itself would have `mv` walk a tree it is rewriting.
        if (allowed.any { targetDirectory == it || targetDirectory.startsWith("$it/") }) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_move_failed))
            return
        }
        val token = ++operationGeneration
        _files.value = _files.value.copy(result = null)
        FileManagerSession.scope.launch {
            val outputs = runCatching {
                active.runShellCommand(RemoteFiles.batchMoveCommand(allowed, targetDirectory))
            }.map { RemoteFiles.parseBatchOutcomes(it) }
            if (token != operationGeneration) return@launch
            val outcomes = outputs.getOrElse { emptyMap() }
            outputs.exceptionOrNull()?.let {
                if (it is CancellationException) throw it
                android.util.Log.w(TAG, "Moving remote files failed", it)
            }
            val ok = allowed.indices.count { outcomes[it] == "OK" }
            val exists = allowed.indices.count { outcomes[it] == "EXISTS" }
            val message = when {
                ok == allowed.size -> context.getString(R.string.remote_files_move_done, ok)
                exists > 0 && ok == 0 -> context.getString(R.string.remote_files_move_exists, exists)
                ok > 0 -> context.getString(
                    R.string.remote_files_move_partial, ok, allowed.size - ok)
                else -> context.getString(R.string.remote_files_move_failed)
            }
            clearSelection()
            loadFiles(notice = message)
        }
    }

    /**
     * Deletes [entries], folders included.
     *
     * A folder goes with everything inside it, which is why the screen asks first and says so;
     * the shell script additionally refuses anything that resolves outside shared storage.
     */
    fun deleteEntries(entries: List<RemoteFiles.Entry>) {
        val active = adb
        val context = getApplication<Application>()
        if (active == null) {
            _files.value = _files.value.copy(result = context.getString(R.string.file_manager_not_connected))
            return
        }
        val allowed = entries.map { it.path }.filter { RemoteFiles.canModify(it) }
        if (allowed.isEmpty()) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_forbidden_selection))
            return
        }
        val token = ++operationGeneration
        _files.value = _files.value.copy(result = null)
        FileManagerSession.scope.launch {
            val outputs = runCatching {
                active.runShellCommand(RemoteFiles.batchDeleteCommand(allowed))
            }.map { RemoteFiles.parseBatchOutcomes(it) }
            if (token != operationGeneration) return@launch
            val outcomes = outputs.getOrElse { emptyMap() }
            outputs.exceptionOrNull()?.let {
                if (it is CancellationException) throw it
                android.util.Log.w(TAG, "Deleting remote files failed", it)
            }
            val ok = allowed.indices.count { outcomes[it] == "OK" }
            val message = if (ok == allowed.size) {
                context.getString(R.string.remote_files_deleted_many, ok)
            } else {
                context.getString(R.string.remote_files_delete_partial, ok, allowed.size - ok)
            }
            clearSelection()
            loadFiles(notice = message)
        }
    }

    /**
     * Lists one remote directory with a shell command; no scrcpy server involved.
     *
     * [notice] is a message to show once the new listing is in, so an operation that ends by
     * refreshing the folder can still say what it did — the refresh clears the result otherwise.
     */
    fun loadFiles(
        directory: String = _files.value.directory,
        force: Boolean = false,
        notice: String? = null,
    ) {
        val active = adb
        if (active == null) {
            _files.value = _files.value.copy(
                error = getApplication<Application>().getString(R.string.file_manager_not_connected),
                loading = false,
            )
            return
        }
        if (_files.value.loading && !force) return
        // Ticks belong to the folder they were made in; carrying them into another one would act
        // on paths the user can no longer see.
        if (directory != _files.value.directory) _selection.value = emptySet()
        val token = ++fileGeneration
        _files.value = _files.value.copy(
            directory = directory, loading = true, error = null, result = null,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val output = active.runShellCommand(RemoteFiles.listCommand(directory))
                if (token != fileGeneration) return@launch
                RemoteFiles.parseListing(directory, output)
            }
            if (token != fileGeneration) return@launch
            _files.value = result.fold(
                onSuccess = { entries ->
                    // Drop ticks on entries that are no longer there.
                    val present = entries.mapTo(HashSet()) { it.path }
                    _selection.value = _selection.value.intersect(present)
                    _files.value.copy(
                        entries = entries, loaded = true, loading = false, error = null,
                        result = notice,
                    )
                },
                onFailure = { error ->
                    android.util.Log.w(TAG, "Listing remote files failed", error)
                    _files.value.copy(
                        loading = false,
                        error = getApplication<Application>().getString(R.string.remote_files_list_failed),
                    )
                },
            )
        }
    }

    private var fileGeneration = 0

    /**
     * Queues [remotePath] for download into the document at [uri].
     *
     * The task is written down before the first byte moves, which is the whole point: a dropped
     * connection used to take the transfer with it, leaving nothing to continue from. The queue
     * owns the loop, the retries and the resume offset; this screen only starts it.
     */
    fun downloadFile(remotePath: String, uri: Uri) {
        val context = getApplication<Application>()
        val total = _files.value.entries.firstOrNull { it.path == remotePath }?.size ?: 0L
        val connection = _connection.value
        _files.value = _files.value.copy(result = null)
        DownloadQueue.enqueue(
            context = context,
            host = connection.host,
            port = connection.port,
            remotePath = remotePath,
            uri = uri,
            total = total,
        )
    }

    /** Puts one parked download back in the queue, continuing from its saved offset. */
    fun resumeDownload(id: Long) {
        DownloadQueue.resume(getApplication(), id)
    }

    /** Starts a download over from the beginning, for a file that cannot be trusted. */
    fun restartDownload(id: Long) {
        DownloadQueue.restart(getApplication(), id)
    }

    fun pauseDownload(id: Long) {
        DownloadQueue.pause(getApplication(), id)
    }

    fun removeDownload(id: Long) {
        DownloadQueue.remove(getApplication(), id)
    }

    fun resumeAllDownloads() {
        DownloadQueue.resumeAll(getApplication())
    }

    fun clearFinishedDownloads() {
        DownloadQueue.clearFinished(getApplication())
    }

    /** Shows a line of text under the file list; used by the download list for its refusals. */
    fun showNotice(message: String) {
        _files.value = _files.value.copy(result = message)
    }

    /**
     * Uploads a local document into [directory]. The exact byte count is required by the sync
     * protocol, so a provider that cannot give one is refused rather than risking a truncated file.
     */
    fun uploadFile(uri: Uri, directory: String) {
        val active = adb
        if (active == null) {
            _files.value = _files.value.copy(result =
                getApplication<Application>().getString(R.string.file_manager_not_connected))
            return
        }
        val context = getApplication<Application>()
        val signal = CancellationSignal()
        val token = ++transferGeneration
        val described = runCatching { FileTransfers.describe(context.contentResolver, uri, signal) }.getOrNull()
        if (described == null) {
            _files.value = _files.value.copy(result =
                context.getString(R.string.remote_files_upload_unreadable))
            return
        }
        if (described.size > FileTransfers.MAX_BYTES) {
            _files.value = _files.value.copy(result = context.getString(
                R.string.remote_files_upload_too_large,
                FileTransfers.formatSize(FileTransfers.MAX_BYTES)))
            return
        }
        val name = described.name
        _files.value = _files.value.copy(uploading = name, uploadedBytes = 0, result = null)
        FileManagerSession.beginTransfer(
            FileManagerSession.TransferKind.UPLOAD, name, described.size)
        FileTransferService.start(context)
        FileTransferService.update(FileManagerSession.transfer.value)
        val opened = mutableListOf<Closeable>()
        FileManagerSession.scope.launch {
            var lastPushAt = 0L
            val result = runCatching {
                syncLock.withLock {
                    FileTransfers.withSource(
                        context.contentResolver, uri, signal,
                        opened::add, { opened.remove(it) },
                    ) { input ->
                        val remotePath = RemoteFileName.freePathIn(directory, name) { candidate ->
                            AdbSync.exists({ AdbStreamChannel(active.openSync()) }, candidate)
                        }
                        AdbSync.push(
                            openChannel = { AdbStreamChannel(active.openSync()) },
                            source = input,
                            size = described.size,
                            remotePath = remotePath,
                            onProgress = { bytes ->
                                if (token == transferGeneration) {
                                    _files.value = _files.value.copy(uploadedBytes = bytes)
                                }
                                FileManagerSession.updateProgress(bytes)
                                val now = System.currentTimeMillis()
                                if (now - lastPushAt >= PROGRESS_NOTIFY_MS) {
                                    lastPushAt = now
                                    FileTransferService.update(FileManagerSession.transfer.value)
                                }
                            },
                            isCancelled = { token != transferGeneration },
                        )
                    }
                }
            }
            if (FileManagerSession.transfer.value.name == name) {
                FileManagerSession.finishTransfer()
                FileTransferService.stop(context)
            }
            if (token != transferGeneration) return@launch
            val message = result.fold(
                onSuccess = {
                    // No scrcpy controller here, so there is nobody to ask the device to index
                    // the new file. It is present regardless; the user can refresh the listing.
                    context.getString(R.string.remote_files_uploaded_not_indexed, name, directory)
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    android.util.Log.w(TAG, "Uploading remote file failed", error)
                    context.getString(
                        transferFailureNotice(error, R.string.remote_files_upload_failed))
                },
            )
            _files.value = _files.value.copy(uploading = null, uploadedBytes = 0, result = message)
        }
    }

    private var transferGeneration = 0

    /**
     * Counts delete/rename/move requests, kept apart from [transferGeneration].
     *
     * Sharing one counter meant renaming a file while a download ran would bump it and cancel
     * the download — a silent interruption with nothing on screen to explain it.
     */
    private var operationGeneration = 0

    /**
     * The screen is going away.
     *
     * A transfer in flight deliberately keeps the ADB connection open until it finishes, so
     * leaving the file manager — or locking the phone — no longer cancels a download. Only an
     * idle session is closed here.
     */
    fun detach() {
        released = true
        FileManagerSession.detach()
    }

    /** Abandons in-flight transfers and closes the ADB connection. */
    fun disconnect() {
        released = true
        connectionGeneration++
        fileGeneration++
        transferGeneration++
        operationGeneration++
        connectJob?.cancel()
        connectJob = null
        // Downloads are parked, not dropped: closing the socket under them would only produce
        // six retries against a connection that is never coming back.
        DownloadQueue.pauseAll(getApplication())
        FileTransferService.stop(getApplication())
        FileManagerSession.close()
        _connection.value = ConnectionState(connecting = false)
    }

    override fun onCleared() {
        // Not disconnect(): a running transfer must survive the screen that started it.
        detach()
        super.onCleared()
    }

    private companion object {
        const val TAG = "FileManagerViewModel"

        /** Notification refreshes are throttled; the progress callback fires every 64 KiB. */
        const val PROGRESS_NOTIFY_MS = 300L
    }
}
