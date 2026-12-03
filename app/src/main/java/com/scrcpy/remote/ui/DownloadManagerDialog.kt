package com.scrcpy.remote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import com.scrcpy.remote.session.DownloadTask
import com.scrcpy.remote.session.RemoteFiles

/**
 * Everything the device has been asked to send, including the transfers that stopped.
 *
 * The list is the point of the feature: a download that lost its connection used to vanish along
 * with it, so there was nothing to continue after reconnecting. Each row keeps its offset, its
 * destination document and the reason it stopped, and resumes from the byte it reached.
 */
@Composable
internal fun DownloadManagerDialog(
    tasks: List<DownloadTask>,
    onResume: (Long) -> Unit,
    onPause: (Long) -> Unit,
    onRestart: (Long) -> Unit,
    onRemove: (Long) -> Unit,
    onResumeAll: () -> Unit,
    onClearFinished: () -> Unit,
    onDismiss: () -> Unit,
) {
    var acting by remember { mutableStateOf<DownloadTask?>(null) }
    val unfinished = tasks.count { !it.finished }
    val finished = tasks.size - unfinished

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.download_manager_title)) },
        text = {
            Column {
                when {
                    tasks.isEmpty() -> Text(
                        stringResource(R.string.download_manager_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> {
                        Text(
                            stringResource(R.string.download_manager_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        LazyColumn(Modifier.heightIn(max = 380.dp)) {
                            items(tasks, key = { it.id }) { task ->
                                DownloadRow(
                                    task = task,
                                    onClick = { acting = task },
                                    onQuick = {
                                        if (task.status == DownloadTask.Status.PAUSED) {
                                            onResume(task.id)
                                        } else {
                                            onPause(task.id)
                                        }
                                    },
                                )
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.download_manager_close)) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                if (unfinished > 0) {
                    TextButton(onClick = onResumeAll) {
                        Text(stringResource(R.string.download_manager_resume_all))
                    }
                }
                if (finished > 0) {
                    TextButton(onClick = onClearFinished) {
                        Text(stringResource(R.string.download_manager_clear_finished))
                    }
                }
            }
        },
    )

    val chosen = acting
    if (chosen != null) {
        AlertDialog(
            onDismissRequest = { acting = null },
            title = { Text(chosen.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text(taskStatus(chosen), style = MaterialTheme.typography.bodyMedium)
                    if (chosen.message != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            chosen.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        chosen.remotePath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (!chosen.finished) {
                        TextButton(onClick = {
                            acting = null
                            onResume(chosen.id)
                        }) { Text(stringResource(R.string.download_manager_continue)) }
                    }
                    TextButton(onClick = {
                        acting = null
                        onRestart(chosen.id)
                    }) { Text(stringResource(R.string.download_manager_restart)) }
                }
            },
            dismissButton = {
                Column(horizontalAlignment = Alignment.Start) {
                    TextButton(onClick = {
                        acting = null
                        onRemove(chosen.id)
                    }) {
                        Text(
                            stringResource(R.string.download_manager_remove),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        stringResource(R.string.download_manager_remove_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
}

@Composable
private fun DownloadRow(
    task: DownloadTask,
    onClick: () -> Unit,
    onQuick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Icons.Default.InsertDriveFile,
            contentDescription = null,
            modifier = Modifier.size(22.dp).padding(top = 2.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f)) {
            Text(task.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                taskStatus(task),
                style = MaterialTheme.typography.bodySmall,
                color = if (task.status == DownloadTask.Status.PAUSED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (task.message != null && task.status == DownloadTask.Status.PAUSED) {
                Text(
                    task.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.status == DownloadTask.Status.RUNNING && task.total > 0) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { task.percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        when (task.status) {
            DownloadTask.Status.RUNNING, DownloadTask.Status.QUEUED -> IconButton(
                onClick = onQuick,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Default.Pause,
                    contentDescription = stringResource(R.string.download_manager_pause),
                    modifier = Modifier.size(20.dp),
                )
            }

            DownloadTask.Status.PAUSED -> IconButton(
                onClick = onQuick,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = stringResource(R.string.download_manager_continue),
                    modifier = Modifier.size(22.dp),
                )
            }

            DownloadTask.Status.DONE -> Icon(
                Icons.Default.Done,
                contentDescription = stringResource(R.string.download_status_done),
                modifier = Modifier.size(18.dp).padding(top = 2.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** "Downloading · 812 MB / 4.1 GB · 19%" — the numbers that answer "how much longer". */
@Composable
private fun taskStatus(task: DownloadTask): String {
    val label = stringResource(
        when (task.status) {
            DownloadTask.Status.QUEUED -> R.string.download_status_queued
            DownloadTask.Status.RUNNING -> R.string.download_status_running
            DownloadTask.Status.PAUSED -> R.string.download_status_paused
            DownloadTask.Status.DONE -> R.string.download_status_done
        },
    )
    if (task.total <= 0) {
        return if (task.transferred > 0) {
            "$label · ${RemoteFiles.formatSize(task.transferred)}"
        } else {
            label
        }
    }
    return when (task.status) {
        DownloadTask.Status.DONE -> "$label · ${RemoteFiles.formatSize(task.total)}"
        DownloadTask.Status.QUEUED -> "$label · ${RemoteFiles.formatSize(task.total)}"
        else -> "$label · ${RemoteFiles.formatSize(task.transferred)} / " +
            "${RemoteFiles.formatSize(task.total)} · ${task.percent}%"
    }
}
