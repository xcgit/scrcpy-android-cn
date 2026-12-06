package com.scrcpy.remote.session

/**
 * What the device tells us about itself over plain ADB shell commands.
 *
 * Every field is nullable: a shell command on one ROM can be empty, rejected or formatted
 * differently, and one missing reading must never hide all the others. The parsers are pure so
 * they can be tested against captured output from real devices.
 */
data class DeviceHealth(
    val androidVersion: String? = null,
    val sdk: Int? = null,
    val serial: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val hardware: String? = null,
    val cpuModel: String? = null,
    val cpuUsagePercent: Int? = null,
    val batteryLevel: Int? = null,
    val batteryTemperatureC: Float? = null,
    val batteryVoltageMv: Int? = null,
    val batteryHealth: String? = null,
    val charging: Boolean? = null,
    val chargeSource: String? = null,
    val storageUsedBytes: Long? = null,
    val storageTotalBytes: Long? = null,
    val memoryUsedBytes: Long? = null,
    val memoryTotalBytes: Long? = null,
) {
    val storageUsedPercent: Int? get() = percent(storageUsedBytes, storageTotalBytes)
    val memoryUsedPercent: Int? get() = percent(memoryUsedBytes, memoryTotalBytes)

    private fun percent(used: Long?, total: Long?): Int? = if (used != null && total != null && total > 0)
        ((used * 100L) / total).coerceIn(0, 100).toInt() else null
}

/** Commands used to read [DeviceHealth]; kept in one place so the ViewModel cannot drift. */
internal object DeviceHealthCommands {
    const val PROPS = "getprop ro.build.version.release; getprop ro.build.version.sdk; " +
        "getprop ro.serialno; getprop ro.product.manufacturer; getprop ro.product.model; " +
        "getprop ro.hardware"
    const val CPUINFO = "cat /proc/cpuinfo"
    const val CPU_USAGE = "top -n 1"
    const val BATTERY = "dumpsys battery"
    const val STORAGE = "df -k /sdcard"
    const val MEMORY = "cat /proc/meminfo"
}

object DeviceHealthParser {
    /** `getprop` emits one value per line, in the order [DeviceHealthCommands.PROPS] asks. */
    fun props(output: String): DeviceHealth {
        val values = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        fun at(index: Int): String? = values.getOrNull(index)?.takeIf { it.isNotEmpty() && it != "null" }
        return DeviceHealth(
            androidVersion = at(0),
            sdk = at(1)?.toIntOrNull(),
            serial = at(2),
            manufacturer = at(3),
            model = at(4),
            hardware = at(5),
        )
    }

    /**
     * Hardware from `/proc/cpuinfo`; Android uses "Hardware", other kernels use "model name".
     * Multiple cores repeat the line, so the first non-empty value wins.
     */
    fun cpuModel(output: String): String? = output.lineSequence()
        .map { it.trim() }
        .firstNotNullOfOrNull { line ->
            val key = line.substringBefore(':').trim()
            if (key.equals("Hardware", true) || key.equals("model name", true)) {
                line.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }
            } else null
        }

    /** `top -n 1` prints a CPU summary such as "55%cpu, 43%idle" on Android's toybox. */
    fun cpuUsage(output: String): Int? {
        val summary = output.lineSequence().firstOrNull { it.contains("cpu", true) && it.contains("%") }
            ?: return null
        val match = Regex("""(\d+(?:\.\d+)?)\s*%\s*(?:cpu|usr|user)""", RegexOption.IGNORE_CASE)
            .find(summary) ?: return null
        return match.groupValues[1].toFloatOrNull()?.toInt()?.coerceIn(0, 100)
    }

    /** `dumpsys battery` values: level, scale, temperature (tenths of °C), voltage (mV), health, plugged, status. */
    fun battery(output: String): DeviceHealth {
        val fields = HashMap<String, String>()
        output.lineSequence().map { it.trim() }.forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (value.isNotEmpty()) fields.putIfAbsent(key, value)
            }
        }
        val scale = fields["scale"]?.toIntOrNull()?.takeIf { it > 0 } ?: 100
        val level = fields["level"]?.toIntOrNull()?.let { (it * 100 / scale).coerceIn(0, 100) }
        val temperature = fields["temperature"]?.toFloatOrNull()?.let { it / 10f }
        // Some ROMs emit `plugged: 1`; Android's dumpsys actually uses `AC powered: true` etc.
        // Accept both so the charge source survives across devices.
        val plugged = fields["plugged"]?.toIntOrNull()?.let { PLUG[it] }
            ?: listOf("AC powered" to "AC", "USB powered" to "USB", "Wireless powered" to "Wireless")
                .firstOrNull { fields[it.first]?.equals("true", true) == true }?.second
        val health = fields["health"]?.toIntOrNull()?.let { HEALTH[it] } ?: fields["health"]
        return DeviceHealth(
            batteryLevel = level,
            batteryTemperatureC = temperature,
            batteryVoltageMv = fields["voltage"]?.toIntOrNull(),
            batteryHealth = health,
            charging = fields["status"]?.toIntOrNull()?.let { it == 2 || it == 5 }
                ?: plugged?.let { it != "Not charging" },
            chargeSource = plugged,
        )
    }

    /**
     * `df -k /sdcard`: the last line is "filesystem size used avail ... /sdcard".
     * Sizes are KB with `-k`, but toybox on some ROMs prints `368G` style suffixes, so parse both.
     */
    fun storage(output: String): Pair<Long?, Long?> {
        val line = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.lastOrNull()
            ?: return null to null
        val columns = line.split(Regex("\\s+"))
        if (columns.size < 4) return null to null
        val used = parseSize(columns[2])
        val available = parseSize(columns[3])
        val total = if (used != null && available != null) used + available else parseSize(columns[1])
        return if (used != null && total != null) used to total else null to null
    }

    private fun parseSize(value: String): Long? {
        val match = Regex("""^(\d+(?:\.\d+)?)([KMGTP]?)B?$""", RegexOption.IGNORE_CASE)
            .matchEntire(value.trim()) ?: return null
        val number = match.groupValues[1].toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].uppercase()) {
            "K" -> 1024L
            "M" -> 1024L * 1024
            "G" -> 1024L * 1024 * 1024
            "T" -> 1024L * 1024 * 1024 * 1024
            "P" -> 1024L * 1024 * 1024 * 1024 * 1024
            else -> if ("." in match.groupValues[1]) 1L else 1024L // bare `df -k` numbers are KB
        }
        return (number * multiplier).toLong()
    }

    /** `/proc/meminfo`: MemTotal and MemAvailable are in kB. */
    fun memory(output: String): Pair<Long?, Long?> {
        val fields = HashMap<String, Long>()
        output.lineSequence().forEach { line ->
            val parts = line.split(Regex("\\s+"), limit = 3)
            if (parts.size >= 2) parts[0].trimEnd(':').let { key ->
                parts[1].toLongOrNull()?.let { fields.putIfAbsent(key, it) }
            }
        }
        val total = fields["MemTotal"]
        val available = fields["MemAvailable"] ?: run {
            val free = fields["MemFree"] ?: return null to null
            free + (fields["Buffers"] ?: 0) + (fields["Cached"] ?: 0)
        }
        return if (total != null && total > 0 && available <= total) {
            (total - available) * 1024 to total * 1024
        } else null to null
    }

    private val HEALTH = mapOf(1 to "Unknown", 2 to "Good", 3 to "Overheat", 4 to "Dead",
        5 to "Over voltage", 6 to "Unspecified failure", 7 to "Cold")
    private val PLUG = mapOf(0 to "Not charging", 1 to "AC", 2 to "USB", 3 to "Wireless")

    /** Commands that change the reported battery state; separate so a read-only screen cannot call them. */
    object BatteryControl {
        fun setLevel(percent: Int): String = "dumpsys battery set level ${percent.coerceIn(0, 100)}"
        fun setPlug(source: String): String = when (source) {
            "ac" -> "dumpsys battery set plug 1"
            "usb" -> "dumpsys battery set plug 2"
            "wireless" -> "dumpsys battery set plug 3"
            else -> "dumpsys battery unplug"
        }
        const val RESET = "dumpsys battery reset"
    }
}
