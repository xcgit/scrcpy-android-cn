package com.scrcpy.remote.session

/**
 * Remote file browsing support.
 *
 * Directory listings come from a shell `ls` because the ADB sync protocol has no portable
 * directory-listing response on older adbd versions. Downloading a file itself uses the sync
 * RECV channel ([com.scrcpy.remote.adb.AdbSync.pull]), which needs no shell utilities on the
 * device.
 */
object RemoteFiles {

    /** Where browsing starts; shared storage is readable without root. */
    const val DEFAULT_DIRECTORY = "/sdcard"

    /** Directories offered as one-tap shortcuts. */
    val SHORTCUTS = listOf(
        "/sdcard" to "内部存储",
        "/sdcard/Download" to "下载",
        "/sdcard/DCIM" to "相机",
        "/sdcard/Pictures" to "图片",
        "/sdcard/Movies" to "视频",
        "/sdcard/Music" to "音乐",
        "/sdcard/Documents" to "文档",
    )

    data class Entry(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
    )

    /**
     * Shell command that prints one `<type>|<bytes>|<name>` line per entry.
     *
     * `ls` was used before, but neither `ls -1p` nor `ls -l` gives a size that can be read
     * without parsing locale-dependent date columns — the first has no size at all, which is
     * why every file showed "0 B". `stat` prints exactly the three fields needed, in a fixed
     * order, with `|` as the separator so names containing spaces need no special handling.
     *
     * `cd` runs first so `%n` prints the bare child name instead of an absolute path, and the
     * glob supplies the entries; a failed `cd` (missing or unreadable directory) yields nothing
     * and the caller shows an empty listing rather than a shell error.
     *
     * Some devices' toybox ignores `--color=never`, and ADB's shell transport strips the ESC
     * byte from the resulting SGR sequences, leaving `[1;34m` / `[0m` in the text. The parser
     * below still defends against that.
     */
    fun listCommand(directory: String): String =
        "cd '${shellQuote(directory)}' 2>/dev/null || exit 0; " +
            "LC_ALL=C stat -c '%F|%s|%n' -- * .[!.]* 2>/dev/null"

    /** Complete SGR escape sequences, e.g. ESC[1;34m, as still emitted by some shells. */
    private val ANSI_ESCAPE = Regex("\\u001b\\[[0-9;?]*[ -/]*[@-~]")

    /** SGR sequences whose ESC byte was stripped by the ADB shell transport. */
    private val ANSI_RESIDUE = Regex("\\[[0-9;?]*m")

    /**
     * Parses [listCommand] output (`<type>|<bytes>|<name>`) into entries.
     *
     * Lines that do not have that shape are ignored, but if none of them do — an old adbd whose
     * toybox lacks `stat` — the output is treated as the older `ls -1p` form, where a trailing
     * `/` marks a directory and sizes are simply unknown.
     */
    fun parseListing(directory: String, output: String): List<Entry> {
        val lines = output.lineSequence()
            .map { it.trimEnd('\r') }
            .map { ANSI_ESCAPE.replace(it, "") }
            .map { ANSI_RESIDUE.replace(it, "") }
            .filter { it.isNotEmpty() }
            .toList()

        val parsed = lines.mapNotNull { parseStatLine(directory, it) }
        if (parsed.isNotEmpty()) {
            return parsed.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        }

        // Fallback: names only, as produced by `ls -1p`.
        return lines
            .filter { it != "." && it != ".." }
            .map { raw ->
                val isDir = raw.endsWith("/")
                val name = if (isDir) raw.dropLast(1) else raw
                Entry(
                    name = name,
                    path = join(directory, name),
                    isDirectory = isDir,
                    size = if (isDir) 0L else -1L,
                )
            }
            .filter { it.name.isNotEmpty() }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
    }

    /** One `<type>|<bytes>|<name>` line, or null when the line is not in that form. */
    private fun parseStatLine(directory: String, line: String): Entry? {
        val firstBar = line.indexOf('|')
        if (firstBar <= 0) return null
        val secondBar = line.indexOf('|', firstBar + 1)
        if (secondBar <= firstBar) return null
        val type = line.substring(0, firstBar)
        val bytes = line.substring(firstBar + 1, secondBar).toLongOrNull() ?: return null
        val name = line.substring(secondBar + 1)
        if (name.isEmpty() || name == "." || name == "..") return null
        val isDirectory = type.startsWith("directory")
        return Entry(
            name = name,
            path = join(directory, name),
            // Directory sizes are the filesystem's own block count, meaningless to show.
            isDirectory = isDirectory,
            size = if (isDirectory) 0L else bytes,
        )
    }

    /** Command used to learn a single file's size before downloading it. */
    fun statCommand(path: String): String =
        "stat -c %s '${shellQuote(path)}' 2>/dev/null || echo -1"

    /** Quotes a path for a single-quoted shell argument. */
    fun shellQuote(value: String): String = value.replace("'", "'\\''")

    /** Joins a directory and a child without doubling the separator. */
    fun join(directory: String, child: String): String =
        if (directory.endsWith("/")) "$directory$child" else "$directory/$child"

    /** Parent path, or null when already at a browsing root. */
    fun parent(directory: String): String? {
        val trimmed = directory.trimEnd('/')
        val index = trimmed.lastIndexOf('/')
        if (index <= 0) return null
        return trimmed.substring(0, index).ifEmpty { "/" }
    }

    /**
     * Whether a path may be changed from this app — renamed, moved or deleted.
     *
     * Changes are limited to shared storage. System partitions, the app-data tree and the
     * browsing roots themselves are off limits: an ADB shell is powerful enough that a typo
     * there would do damage no undo could repair.
     */
    fun canModify(path: String): Boolean {
        val normalized = path.trim()
        if (!normalized.startsWith("/sdcard/")) return false
        if (normalized.length <= "/sdcard/".length) return false
        if (normalized.contains("/Android/")) return false
        if (normalized.contains("/../") || normalized.endsWith("/..")) return false
        return true
    }

    /** Kept for callers that only talk about deleting. */
    fun canDelete(path: String): Boolean = canModify(path)

    /** Whether [name] can be used as one path segment. */
    fun isValidName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return false
        if (trimmed == "." || trimmed == "..") return false
        return !trimmed.contains('/') && !trimmed.contains('\u0000')
    }

    /**
     * Removes a file, or a folder with everything inside it.
     *
     * `rm -rf` on a path that came from a directory listing is a loaded gun, so the script
     * resolves the path first and refuses anything that does not land in shared storage. That
     * still holds when what was selected is a symlink pointing somewhere else.
     */
    fun deleteCommand(path: String): String {
        val quoted = shellQuote(path)
        return "if [ ! -e '$quoted' ]; then echo MISSING; exit 0; fi; " +
            "r=\$(readlink -f '$quoted' 2>/dev/null); [ -z \"\$r\" ] && r='$quoted'; " +
            "case \"\$r\" in /sdcard/*|/storage/emulated/0/*) " +
            "rm -rf '$quoted' >/dev/null 2>&1; " +
            "if [ -e '$quoted' ]; then echo FAILED; else echo OK; fi ;; " +
            "*) echo FORBIDDEN ;; esac"
    }

    /** Whether [output] is the confirmation from [deleteCommand]. */
    fun deleteSucceeded(output: String): Boolean = lastOutcome(output) == "OK"

    /** The last non-empty line of a command's output, which is where the outcome is printed. */
    fun lastOutcome(output: String): String =
        output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: ""

    /**
     * One script that moves [path] to [destination], never overwriting.
     *
     * `mv` replaces an existing file on the same filesystem without a word, which is a data
     * loss nobody asked for. Checking first turns that into a visible refusal.
     */
    fun relocateCommand(path: String, destination: String): String {
        val src = shellQuote(path)
        val dest = shellQuote(destination)
        return "if [ ! -e '$src' ]; then echo MISSING; " +
            "elif [ -e '$dest' ]; then echo EXISTS; " +
            "elif mv '$src' '$dest' 2>/dev/null; then echo OK; else echo FAILED; fi"
    }

    /**
     * Moves several entries into [targetDirectory] in one shell round trip, reporting per index.
     *
     * A name already taken in the target is reported as `EXISTS` rather than overwritten, for the
     * same reason [relocateCommand] checks first.
     */
    fun batchMoveCommand(paths: List<String>, targetDirectory: String): String =
        paths.mapIndexed { index, path ->
            val src = shellQuote(path)
            val dest = shellQuote(join(targetDirectory, path.substringAfterLast('/')))
            "if [ ! -e '$src' ]; then echo '$index|MISSING'; " +
                "elif [ -e '$dest' ]; then echo '$index|EXISTS'; " +
                "elif mv '$src' '$dest' 2>/dev/null; then echo '$index|OK'; " +
                "else echo '$index|FAILED'; fi"
        }.joinToString("; ")

    /** Deletes several paths in one round trip, with the same guard as [deleteCommand]. */
    fun batchDeleteCommand(paths: List<String>): String =
        paths.mapIndexed { index, path ->
            val quoted = shellQuote(path)
            "if [ ! -e '$quoted' ]; then echo '$index|MISSING'; else " +
                "r=\$(readlink -f '$quoted' 2>/dev/null); [ -z \"\$r\" ] && r='$quoted'; " +
                "case \"\$r\" in /sdcard/*|/storage/emulated/0/*) " +
                "rm -rf '$quoted' >/dev/null 2>&1; " +
                "if [ -e '$quoted' ]; then echo '$index|FAILED'; else echo '$index|OK'; fi ;; " +
                "*) echo '$index|FORBIDDEN' ;; esac; fi"
        }.joinToString("; ")

    /** Parses the `<index>|<outcome>` lines [batchMoveCommand] and [batchDeleteCommand] print. */
    fun parseBatchOutcomes(output: String): Map<Int, String> =
        output.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            val bar = trimmed.indexOf('|')
            if (bar <= 0) return@mapNotNull null
            val index = trimmed.substring(0, bar).toIntOrNull() ?: return@mapNotNull null
            index to trimmed.substring(bar + 1)
        }.toMap()

    /** Human-readable size for display. */
    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "—"
        val units = listOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0 || value >= 100) "${value.toLong()} ${units[unit]}"
        else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }

    /** What every filesystem these devices use will accept as one path segment. */
    private const val MAX_NAME_LENGTH = 255
}
