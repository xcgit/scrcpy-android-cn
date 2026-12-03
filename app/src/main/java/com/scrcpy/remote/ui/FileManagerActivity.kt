package com.scrcpy.remote.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.scrcpy.remote.R
import com.scrcpy.remote.session.FileManagerViewModel
import com.scrcpy.remote.session.RemoteFiles
import com.scrcpy.remote.session.RemoteFilesState
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Standalone file manager: connects to a device over ADB and browses its files without ever
 * starting a mirroring session. Entered from a device card on the main screen.
 */
class FileManagerActivity : ComponentActivity() {

    private val viewModel: FileManagerViewModel by viewModels {
        ViewModelProvider.AndroidViewModelFactory.getInstance(application)
    }

    /** Path of the remote file whose destination is being chosen for download. */
    private var pendingRemoteDownload: String? = null

    /** Remote folder chosen for the next local file the user uploads. */
    private var pendingUploadDirectory: String? = null

    /**
     * Whether this app is exempt from battery optimisation.
     *
     * A foreground service keeps the process alive but does not escape Doze, which cuts the
     * network a few minutes after the screen goes off. This exemption is what makes a long
     * download survive a locked phone.
     */
    private val batteryExempt = MutableStateFlow(true)

    private val saveRemoteFile = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val path = pendingRemoteDownload
        pendingRemoteDownload = null
        if (uri == null || path == null) return@registerForActivityResult
        // Kept for as long as the task exists: a download that is resumed after the app restarts
        // still needs write access to the document the user picked days ago.
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.onFailure {
            // Not every provider offers a persistable grant; the download still works for as long
            // as this process lives, and says so if it cannot be reopened later.
        }
        // The URI goes down, not an opened stream: resuming after a dropped connection needs to
        // reopen the document in append mode, which a live stream cannot do.
        viewModel.downloadFile(path, uri)
    }

    private val pickFileToUpload = registerForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        val directory = pendingUploadDirectory
        pendingUploadDirectory = null
        if (uri != null && directory != null) viewModel.uploadFile(uri, directory)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        if (host.isNullOrBlank()) {
            finish()
            return
        }
        viewModel.connect(host, port)
        setContent {
            val exempt by batteryExempt.collectAsState()
            FileManagerScreen(
                viewModel = viewModel,
                onBack = ::finish,
                batteryExempt = exempt,
                onAskBatteryExemption = ::requestBatteryExemption,
                onDownload = { path ->
                    pendingRemoteDownload = path
                    saveRemoteFile.launch(path.substringAfterLast('/'))
                },
                onUpload = { directory ->
                    pendingUploadDirectory = directory
                    pickFileToUpload.launch(arrayOf("*/*"))
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // Checked again on return from the settings screen the notice sends the user to.
        batteryExempt.value = ignoresBatteryOptimisation()
    }

    private fun ignoresBatteryOptimisation(): Boolean = runCatching {
        getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
    }.getOrDefault(true)

    /** Asks for the one exemption that keeps the network alive while the screen is off. */
    private fun requestBatteryExemption() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(direct) }.onFailure {
            // Some builds drop the per-app dialog; the list is the next best thing.
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Leaves a running transfer alone: it keeps its connection until the last byte lands,
        // which is what makes downloading survive the screen going off.
        if (isFinishing) viewModel.detach()
    }

    companion object {
        internal const val EXTRA_HOST = "host"
        internal const val EXTRA_PORT = "port"
        internal const val DEFAULT_PORT = 5555

        fun newIntent(context: Context, host: String, port: Int): Intent =
            Intent(context, FileManagerActivity::class.java)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileManagerScreen(
    viewModel: FileManagerViewModel,
    onBack: () -> Unit,
    batteryExempt: Boolean,
    onAskBatteryExemption: () -> Unit,
    onDownload: (String) -> Unit,
    onUpload: (String) -> Unit,
) {
    val connection by viewModel.connection.collectAsState()
    val files by viewModel.files.collectAsState()
    val selection by viewModel.selection.collectAsState()
    val picker by viewModel.picker.collectAsState()
    val downloads by viewModel.downloads.collectAsState()
    var showDownloads by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<List<RemoteFiles.Entry>>(emptyList()) }
    var renaming by remember { mutableStateOf<RemoteFiles.Entry?>(null) }

    val selected = files.entries.filter { it.path in selection }
    val selecting = selection.isNotEmpty()
    val pendingDownloads = downloads.count { !it.finished }

    // Back leaves the selection first; closing the screen with items ticked would look like the
    // selection was forgotten rather than dismissed.
    BackHandler(enabled = selecting) { viewModel.clearSelection() }

    Scaffold(
        topBar = {
            if (selecting) {
                TopAppBar(
                    title = { Text(stringResource(R.string.remote_files_selected, selection.size)) },
                    navigationIcon = {
                        IconButton(onClick = { viewModel.clearSelection() }) {
                            Icon(Icons.Default.Close,
                                contentDescription = stringResource(R.string.remote_files_clear_selection))
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.selectAll() }) {
                            Icon(Icons.Default.SelectAll,
                                contentDescription = stringResource(R.string.remote_files_select_all))
                        }
                    },
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(stringResource(R.string.file_manager_title))
                            Text(
                                "${connection.host}:${connection.port}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.file_manager_back))
                        }
                    },
                    actions = {
                        // The count is on the icon because an interrupted download is exactly the
                        // thing a user would otherwise never look for.
                        BadgedBox(
                            badge = {
                                if (pendingDownloads > 0) {
                                    Badge { Text(pendingDownloads.toString()) }
                                }
                            },
                        ) {
                            IconButton(onClick = { showDownloads = true }) {
                                Icon(
                                    Icons.Default.Download,
                                    contentDescription = stringResource(R.string.download_manager_title),
                                )
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (selecting) {
                Surface(tonalElevation = 3.dp, shadowElevation = 8.dp) {
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        FileAction(
                            icon = Icons.Default.DriveFileMove,
                            label = stringResource(R.string.remote_files_move),
                            enabled = selected.isNotEmpty(),
                        ) { viewModel.openMovePicker() }
                        FileAction(
                            icon = Icons.Default.Edit,
                            label = stringResource(R.string.remote_files_rename),
                            enabled = selected.size == 1,
                        ) { renaming = selected.singleOrNull() }
                        FileAction(
                            icon = Icons.Default.Delete,
                            label = stringResource(R.string.remote_files_delete),
                            enabled = selected.isNotEmpty(),
                        ) { pendingDelete = selected }
                    }
                }
            }
        },
    ) { padding ->
        // Check connected first: a stale "connecting" flag must never hide a working session.
        when {
            connection.connected -> FileManagerContent(
                state = files,
                padding = padding,
                selecting = selecting,
                selection = selection,
                showBatteryNotice = !batteryExempt,
                onAskBatteryExemption = onAskBatteryExemption,
                onNavigate = { viewModel.loadFiles(it) },
                onRefresh = { viewModel.loadFiles(force = true) },
                onDownload = onDownload,
                onUpload = { onUpload(files.directory) },
                onToggle = { viewModel.toggleSelection(it) },
                onClearResult = { viewModel.clearResult() },
            )

            connection.connecting -> Column(
                Modifier.fillMaxSize().padding(padding).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                CircularProgressIndicator()
                Text(stringResource(R.string.file_manager_connecting))
                if (connection.message != null) {
                    Text(connection.message!!, color = MaterialTheme.colorScheme.primary)
                }
            }

            else -> Column(
                Modifier.fillMaxSize().padding(padding).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                Text(
                    connection.message ?: stringResource(R.string.file_manager_connect_failed,
                        connection.host, connection.port),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Button(onClick = onBack) { Text(stringResource(R.string.file_manager_back)) }
            }
        }
    }

    val toDelete = pendingDelete
    if (toDelete.isNotEmpty()) {
        val single = toDelete.size == 1 && !toDelete.first().isDirectory
        val hasFolder = toDelete.any { it.isDirectory }
        AlertDialog(
            onDismissRequest = { pendingDelete = emptyList() },
            title = {
                Text(
                    if (single) stringResource(R.string.remote_files_delete)
                    else stringResource(R.string.remote_files_delete_many_title, toDelete.size),
                )
            },
            text = {
                Column {
                    Text(
                        if (single) stringResource(R.string.remote_files_delete_confirm, toDelete.first().name)
                        else stringResource(R.string.remote_files_delete_many_confirm),
                    )
                    if (hasFolder) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.remote_files_delete_folder_warning),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val items = pendingDelete
                    pendingDelete = emptyList()
                    viewModel.deleteEntries(items)
                }) { Text(stringResource(R.string.remote_files_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = emptyList() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val renamingEntry = renaming
    if (renamingEntry != null) {
        var name by remember(renamingEntry.path) { mutableStateOf(renamingEntry.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.remote_files_rename_title)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        renaming = null
                        viewModel.renameEntry(renamingEntry, name)
                    },
                    enabled = RemoteFiles.isValidName(name) && name.trim() != renamingEntry.name,
                ) { Text(stringResource(R.string.remote_files_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { renaming = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val pickerState = picker
    if (pickerState != null) {
        MoveDestinationDialog(
            state = pickerState,
            onBrowse = { viewModel.browsePicker(it) },
            onConfirm = { viewModel.moveSelectionTo(pickerState.directory) },
            onDismiss = { viewModel.closeMovePicker() },
        )
    }

    if (showDownloads) {
        DownloadManagerDialog(
            tasks = downloads,
            onResume = { viewModel.resumeDownload(it) },
            onPause = { viewModel.pauseDownload(it) },
            onRestart = { viewModel.restartDownload(it) },
            onRemove = { viewModel.removeDownload(it) },
            onResumeAll = { viewModel.resumeAllDownloads() },
            onClearFinished = { viewModel.clearFinishedDownloads() },
            onDismiss = { showDownloads = false },
        )
    }
}

/** The folder chooser shown while moving the selection; only folders are listed. */
@Composable
private fun MoveDestinationDialog(
    state: FileManagerViewModel.PickerState,
    onBrowse: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remote_files_move_title)) },
        text = {
            Column {
                Text(
                    state.directory,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val parent = RemoteFiles.parent(state.directory)
                if (parent != null) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { onBrowse(parent) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(20.dp))
                        Text(stringResource(R.string.remote_files_picker_up))
                    }
                    HorizontalDivider()
                }
                when {
                    state.loading -> Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) { CircularProgressIndicator(Modifier.size(24.dp)) }

                    state.error != null -> Text(
                        state.error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )

                    state.entries.isEmpty() -> Text(
                        stringResource(R.string.remote_files_picker_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )

                    else -> LazyColumn(Modifier.heightIn(max = 260.dp)) {
                        items(state.entries, key = { it.path }) { dir ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { onBrowse(dir.path) }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(Icons.Default.Folder, null, Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary)
                                Text(dir.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.remote_files_move_here))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

/** One entry of the selection action bar: icon over a short label. */
@Composable
private fun RowScope.FileAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    Column(
        Modifier.weight(1f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp), tint = tint)
        Spacer(Modifier.height(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}

/**
 * " · 1.2 GB / 2.8 GB" when the size is known, or just the bytes moved when it is not.
 *
 * A multi-gigabyte download over wireless takes long enough that "downloading…" alone looks
 * indistinguishable from stalled.
 */
private fun progressSuffix(done: Long, total: Long): String = when {
    total > 0 -> " · ${RemoteFiles.formatSize(done)} / ${RemoteFiles.formatSize(total)}"
    done > 0 -> " · ${RemoteFiles.formatSize(done)}"
    else -> ""
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileManagerContent(
    state: RemoteFilesState,
    padding: PaddingValues,
    selecting: Boolean,
    selection: Set<String>,
    showBatteryNotice: Boolean,
    onAskBatteryExemption: () -> Unit,
    onNavigate: (String) -> Unit,
    onRefresh: () -> Unit,
    onDownload: (String) -> Unit,
    onUpload: () -> Unit,
    onToggle: (RemoteFiles.Entry) -> Unit,
    onClearResult: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(padding)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = { RemoteFiles.parent(state.directory)?.let(onNavigate) },
                enabled = RemoteFiles.parent(state.directory) != null,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.remote_files_parent))
            }
            IconButton(onClick = onRefresh, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.file_manager_refresh))
            }
            IconButton(onClick = onUpload, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.Upload, contentDescription = stringResource(R.string.remote_files_upload))
            }
            Text(
                state.directory,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        if (showBatteryNotice) {
            Text(
                stringResource(R.string.file_manager_battery_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.fillMaxWidth()
                    .clickable { onAskBatteryExemption() }
                    .background(MaterialTheme.colorScheme.tertiaryContainer)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }

        if (state.result != null) {
            Text(
                state.result!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth().clickable { onClearResult() }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (state.downloading != null || state.uploading != null || state.deleting != null) {
            Text(
                when {
                    state.uploading != null ->
                        stringResource(R.string.remote_files_uploading, state.uploading!!) +
                            progressSuffix(state.uploadedBytes, state.transferTotal)
                    state.downloading != null ->
                        stringResource(R.string.remote_files_downloading, state.downloading!!) +
                            progressSuffix(state.downloadedBytes, state.transferTotal)
                    else -> stringResource(R.string.remote_files_deleting, state.deleting!!)
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (state.error != null) {
            Text(
                state.error!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        when {
            state.loading && !state.loaded -> Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(stringResource(R.string.remote_files_loading))
            }

            state.entries.isEmpty() && state.loaded -> Text(
                stringResource(R.string.remote_files_empty),
                modifier = Modifier.padding(16.dp),
            )

            else -> LazyColumn(Modifier.fillMaxSize()) {
                itemsIndexed(state.entries, key = { i, e -> "$i-${e.path}" }) { _, entry ->
                    val selectable = RemoteFiles.canModify(entry.path)
                    Row(
                        Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    when {
                                        selecting -> onToggle(entry)
                                        entry.isDirectory -> onNavigate(entry.path)
                                        else -> onDownload(entry.path)
                                    }
                                },
                                // Only paths this app may change can be ticked; a checkbox that
                                // every action then refuses is worse than no checkbox at all.
                                onLongClick = { if (selectable) onToggle(entry) },
                            )
                            .padding(vertical = 10.dp, horizontal = 12.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (entry.isDirectory) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp).padding(top = 2.dp),
                            tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(Modifier.weight(1f)) {
                            // Let long names wrap instead of truncating them to one ellipsised line.
                            Text(entry.name, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            if (!entry.isDirectory) {
                                Text(
                                    RemoteFiles.formatSize(entry.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (selecting) {
                            Checkbox(
                                checked = entry.path in selection,
                                onCheckedChange = { onToggle(entry) },
                                enabled = selectable,
                            )
                        } else {
                            // No per-row delete icon on purpose: one stray tap next to a folder
                            // was enough to ask for it to be erased. Deleting now goes through
                            // long-press selection, where the confirmation names what it takes.
                            if (!entry.isDirectory) {
                                TextButton(onClick = { onDownload(entry.path) },
                                    modifier = Modifier.heightIn(min = 44.dp)) {
                                    Text(stringResource(R.string.remote_files_download))
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
