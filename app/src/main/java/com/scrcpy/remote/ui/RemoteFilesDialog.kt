package com.scrcpy.remote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scrcpy.remote.R
import com.scrcpy.remote.session.RemoteFiles
import com.scrcpy.remote.session.RemoteFilesState

/**
 * Browses a directory on the remote device and downloads chosen files to this phone.
 *
 * Download destinations are picked by the caller through the Storage Access Framework, so this
 * dialog only asks for a [onDownload] callback that supplies the output stream.
 */
@Composable
internal fun RemoteFilesDialog(
    state: RemoteFilesState,
    onNavigate: (String) -> Unit,
    onRefresh: () -> Unit,
    onDownload: (RemoteFiles.Entry) -> Unit,
    onUpload: () -> Unit,
    onDelete: (RemoteFiles.Entry) -> Unit,
    onDismiss: () -> Unit,
) {
    var pendingDelete by remember { mutableStateOf<RemoteFiles.Entry?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(R.string.remote_files_title))
                Text(
                    state.directory,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = { RemoteFiles.parent(state.directory)?.let(onNavigate) },
                        enabled = RemoteFiles.parent(state.directory) != null,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.remote_files_parent),
                        )
                    }
                    IconButton(onClick = onRefresh, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.remote_files_download))
                    }
                    IconButton(onClick = onUpload, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Default.Upload, contentDescription = stringResource(R.string.remote_files_upload))
                    }
                }

                if (state.result != null) {
                    Text(
                        state.result,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (state.downloading != null) {
                    Text(
                        stringResource(R.string.remote_files_downloading, state.downloading),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (state.uploading != null) {
                    Text(
                        stringResource(R.string.remote_files_uploading, state.uploading),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (state.deleting != null) {
                    Text(
                        stringResource(R.string.remote_files_deleting, state.deleting),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (state.error != null) {
                    Text(
                        state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }

                when {
                    state.loading && !state.loaded -> Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.remote_files_loading))
                    }

                    state.entries.isEmpty() && state.loaded -> Text(
                        stringResource(R.string.remote_files_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )

                    else -> LazyColumn(Modifier.heightIn(max = 340.dp)) {
                        itemsIndexed(state.entries, key = { index, entry -> "$index-${entry.path}" }) { _, entry ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (entry.isDirectory) onNavigate(entry.path)
                                        else onDownload(entry)
                                    }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    if (entry.isDirectory) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp).padding(top = 2.dp),
                                    tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Column(Modifier.weight(1f)) {
                                    // Long names wrap onto up to three lines rather than truncating.
                                    Text(entry.name, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    if (!entry.isDirectory) {
                                        Text(
                                            RemoteFiles.formatSize(entry.size),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (!entry.isDirectory) {
                                    TextButton(onClick = { onDownload(entry) }) {
                                        Text(stringResource(R.string.remote_files_download))
                                    }
                                    if (RemoteFiles.canDelete(entry.path)) {
                                        IconButton(
                                            onClick = { pendingDelete = entry },
                                            modifier = Modifier.size(40.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = stringResource(R.string.remote_files_delete),
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.remote_files_done))
            }
        },
    )
    val toDelete = pendingDelete
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.remote_files_delete)) },
            text = { Text(stringResource(R.string.remote_files_delete_confirm, toDelete.name)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDelete(toDelete)
                }) { Text(stringResource(R.string.remote_files_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
