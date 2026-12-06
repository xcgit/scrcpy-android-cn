package com.scrcpy.remote

import com.scrcpy.remote.session.DeviceHealthParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceHealthTest {

    @Test fun readsPropsInOrderAndSkipsMissingValues() {
        val health = DeviceHealthParser.props("14\n34\nR3CR90J15FA\nQTI\nSM-F926U\nqcom\n")
        assertEquals("14", health.androidVersion)
        assertEquals(34, health.sdk)
        assertEquals("R3CR90J15FA", health.serial)
        assertEquals("QTI", health.manufacturer)
        assertEquals("SM-F926U", health.model)
        assertEquals("qcom", health.hardware)
    }

    @Test fun emptyPropsLeaveEveryFieldNull() {
        val health = DeviceHealthParser.props("")
        assertNull(health.androidVersion)
        assertNull(health.sdk)
        assertNull(health.serial)
    }

    @Test fun propPlaceholderIsTreatedAsMissing() {
        val health = DeviceHealthParser.props("14\nnull\n\nQTI\n")
        assertEquals("14", health.androidVersion)
        assertNull(health.sdk)
        // The empty line is filtered out, so manufacturer shifts into the serial slot.
        assertEquals("QTI", health.serial)
        assertNull(health.manufacturer)
    }

    @Test fun cpuModelReadsHardwareLineFromProcCpuinfo() {
        val info = """
            processor   : 0
            Hardware    : SM8350
            Revision    : 0000
            processor   : 1
            Hardware    : SM8350
        """.trimIndent()
        assertEquals("SM8350", DeviceHealthParser.cpuModel(info))
    }

    @Test fun cpuModelFallsBackToModelName() {
        val info = "model name\t: ARMv8-A\nprocessor : 0\n"
        assertEquals("ARMv8-A", DeviceHealthParser.cpuModel(info))
    }

    @Test fun cpuUsageReadsToyboxTopSummary() {
        val output = """
            User 2%, System 3%, IOW 0%, IRQ 0%
            Tasks: 612 total, 3 running
            55%cpu, 43%idle
             12%com.scrcpy.remote: 4%user + 8%kernel
        """.trimIndent()
        assertEquals(55, DeviceHealthParser.cpuUsage(output))
    }

    @Test fun cpuUsageIgnoresLinesWithoutACpuSummary() {
        assertNull(DeviceHealthParser.cpuUsage("Tasks: 612 total\n 12%com.example: 4%user\n"))
    }

    @Test fun batteryReadsLevelTemperatureVoltageAndChargeState() {
        val output = """
            AC powered: true
            USB powered: false
            Wireless powered: false
            status: 2
            health: 2
            level: 80
            scale: 100
            voltage: 4160
            temperature: 190
        """.trimIndent()
        val health = DeviceHealthParser.battery(output)
        assertEquals(80, health.batteryLevel)
        assertEquals(19f, health.batteryTemperatureC)
        assertEquals(4160, health.batteryVoltageMv)
        assertEquals("Good", health.batteryHealth)
        assertEquals(true, health.charging)
        assertEquals("AC", health.chargeSource)
    }

    @Test fun batteryScalesLevelWhenScaleIsNotHundred() {
        val health = DeviceHealthParser.battery("level: 5\nscale: 10\nstatus: 3\n")
        assertEquals(50, health.batteryLevel)
        assertEquals(false, health.charging)
    }

    @Test fun batteryToleratesEmptyAndUnknownHealth() {
        val health = DeviceHealthParser.battery("health: 99\nlevel: not-a-number\n")
        assertNull(health.batteryLevel)
        assertEquals("99", health.batteryHealth)
        assertNull(health.charging)
    }

    @Test fun storageReadsUsedAndAvailableFromDf() {
        val output = """
            Filesystem               Size Used Avail Use% Mounted on
            /dev/block/dm-4        461G 368G  93G  79% /sdcard
        """.trimIndent()
        val (used, total) = DeviceHealthParser.storage(output)
        assertEquals(368L * 1024 * 1024 * 1024, used)
        assertEquals(461L * 1024 * 1024 * 1024, total)
    }

    @Test fun storageReturnsNullsForUnexpectedOutput() {
        val (used, total) = DeviceHealthParser.storage("df: /sdcard: No such file or directory\n")
        assertNull(used)
        assertNull(total)
    }

    @Test fun memoryReadsMeminfoAndDerivesUsed() {
        val output = """
            MemTotal:       11534336 kB
            MemFree:         1048576 kB
            MemAvailable:    3170892 kB
            Buffers:           65536 kB
            Cached:          2097152 kB
        """.trimIndent()
        val (used, total) = DeviceHealthParser.memory(output)
        assertEquals(11534336L * 1024, total)
        assertEquals((11534336L - 3170892L) * 1024, used)
    }

    @Test fun memoryFallsBackToFreePlusBuffersAndCached() {
        val output = """
            MemTotal:       11534336 kB
            MemFree:         1048576 kB
            Buffers:           65536 kB
            Cached:          2097152 kB
        """.trimIndent()
        val (used, total) = DeviceHealthParser.memory(output)
        val available = 1048576L + 65536L + 2097152L
        assertEquals((11534336L - available) * 1024, used)
        assertEquals(11534336L * 1024, total)
    }

    @Test fun memoryReturnsNullsWhenTotalIsMissing() {
        val (used, total) = DeviceHealthParser.memory("MemFree: 1024 kB\n")
        assertNull(used)
        assertNull(total)
    }

    @Test fun usagePercentagesAreClamped() {
        val health = com.scrcpy.remote.session.DeviceHealth(
            storageUsedBytes = 200, storageTotalBytes = 100,
            memoryUsedBytes = 50, memoryTotalBytes = 100,
        )
        assertEquals(100, health.storageUsedPercent)
        assertEquals(50, health.memoryUsedPercent)
    }

    @Test fun batteryCommandsCoverAllControls() {
        val control = DeviceHealthParser.BatteryControl
        assertEquals("dumpsys battery set level 0", control.setLevel(-5))
        assertEquals("dumpsys battery set level 100", control.setLevel(150))
        assertEquals("dumpsys battery set plug 1", control.setPlug("ac"))
        assertEquals("dumpsys battery set plug 2", control.setPlug("usb"))
        assertEquals("dumpsys battery set plug 3", control.setPlug("wireless"))
        assertTrue(control.setPlug("unknown").contains("unplug"))
        assertEquals("dumpsys battery reset", control.RESET)
    }
}
