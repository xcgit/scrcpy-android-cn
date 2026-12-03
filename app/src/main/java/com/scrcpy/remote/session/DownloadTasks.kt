package com.scrcpy.remote.session

import android.content.Context
import android.net.Uri
import android.util.Log
import com.scrcpy.remote.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException

/**
 * One file being pulled from the device, remembered across screens, connections and restarts.
 *
 * The offset lives here rather than in the loop that copies the bytes: a multi-gigabyte download
 * outlives the screen that started it, the connection that carried it, and sometimes the process
 * itself. "How much did I already write" is the only thing that lets it continue afterwards
 * instead of starting again from zero.
 */
data class DownloadTask(
    val id: Long,
    val name: String,
    val remotePath: String,
    /** The local document, kept as a string so the task can be written to disk. */
    val uri: String,
    val host: String,
    val port: Int,
    val total: Long,
    val transferred: Long,
    val status: Status,
    /** Why it stopped, when the last attempt did not end well. */
    val message: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    enum class Status { QUEUED, RUNNING, PAUSED, DONE }

    val localUri: Uri get() = Uri.parse(uri)

    /** 0–100, or 0 when the device never said how big the file is. */
    val percent: Int
        get() = if (total <= 0) 0 else ((transferred * 100) / total).toInt().coerceIn(0, 100)

    val finished: Boolean get() = status == Status.DONE
}

/**
 * Keeps the task list on disk as JSON.
 *
 * SharedPreferences rather than a database: the list is a handful of rows, and the only query it
 * ever needs is "everything". A task saved while it was running comes back as paused, because a
 * process that has just started is by definition not transferring anything.
 */
object DownloadStore {

    private const val TAG = "DownloadStore"
    private const val PREFS = "download_tasks"
    private const val KEY = "tasks"

    fun load(context: Context): List<DownloadTask> {
        val raw = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val tasks = ArrayList<DownloadTask>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optLong("id", 0L)
            val remotePath = item.optString("remotePath")
            val uri = item.optString("uri")
            if (id == 0L || remotePath.isEmpty() || uri.isEmpty()) continue
            val stored = runCatching {
                DownloadTask.Status.valueOf(item.optString("status"))
            }.getOrDefault(DownloadTask.Status.PAUSED)
            tasks += DownloadTask(
                id = id,
                name = item.optString("name").ifEmpty { remotePath.substringAfterLast('/') },
                remotePath = remotePath,
                uri = uri,
                host = item.optString("host"),
                port = item.optInt("port", 5555),
                total = item.optLong("total", 0L),
                transferred = item.optLong("transferred", 0L),
                status = when (stored) {
                    DownloadTask.Status.RUNNING, DownloadTask.Status.QUEUED -> DownloadTask.Status.PAUSED
                    else -> stored
                },
                message = item.optString("message").takeIf { it.isNotEmpty() },
                updatedAt = item.optLong("updatedAt", System.currentTimeMillis()),
            )
        }
        return tasks
    }

    fun save(context: Context, tasks: List<DownloadTask>) {
        val array = JSONArray()
        tasks.forEach { task ->
            array.put(JSONObject().apply {
                put("id", task.id)
                put("name", task.name)
                put("remotePath", task.remotePath)
                put("uri", task.uri)
                put("host", task.host)
                put("port", task.port)
                put("total", task.total)
                put("transferred", task.transferred)
                put("status", task.status.name)
                put("message", task.message ?: "")
                put("updatedAt", task.updatedAt)
            })
        }
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, array.toString()).apply()
        }.onFailure { Log.w(TAG, "Saving download tasks failed", it) }
    }
}

/**
 * Turns a transfer failure into something the user can act on.
 *
 * "Could not download the file" is true of an expired wake lock, a full phone and a dropped
 * connection alike, so the cause is spelled out when the exception identifies it.
 */
internal fun transferFailureNotice(error: Throwable, fallback: Int): Int {
    val text = (error.message ?: "").lowercase()
    return when {
        "no space left" in text || "enospc" in text || "disk full" in text ->
            R.string.remote_files_transfer_no_space
        error is InterruptedIOException || "timed out" in text || "timeout" in text ->
            R.string.remote_files_transfer_interrupted
        "permission denied" in text || error is SecurityException ->
            R.string.remote_files_transfer_denied
        else -> fallback
    }
}
