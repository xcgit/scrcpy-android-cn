package com.scrcpy.remote.session

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scrcpy.remote.R
import com.scrcpy.remote.adb.AdbDeviceConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Reads device health over ADB only: no mirroring session and no video stream.
 *
 * The connection is held by the ViewModel so a rotation does not reconnect and re-trigger the
 * device's authorisation prompt. Each reading is independent: one unsupported `dumpsys` command
 * leaves the rest of the panel usable.
 */
class DeviceHealthViewModel(app: Application) : AndroidViewModel(app) {

    data class State(
        val connecting: Boolean = true,
        /** A message for the user: authorisation prompt, load failure, or the last action result. */
        val message: String? = null,
        val health: DeviceHealth = DeviceHealth(),
        /** True while a battery control command is in flight. */
        val batteryBusy: Boolean = false,
        val refreshedAt: Long = 0L,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private var job: Job? = null
    private var generation = 0
    @Volatile private var connection: AdbDeviceConnection? = null
    @Volatile private var released = false

    fun connect(host: String, port: Int) {
        job?.cancel()
        val token = ++generation
        _state.value = State()
        job = viewModelScope.launch(Dispatchers.IO) {
            var opened: AdbDeviceConnection? = null
            try {
                opened = AdbDeviceConnection.create(getApplication())
                val active = opened
                active.setUserAuthorisationListener {
                    if (token == generation) {
                        _state.value = _state.value.copy(
                            message = getApplication<Application>().getString(R.string.app_picker_authorize),
                        )
                    }
                }
                if (!active.connect(host, port)) {
                    throw IOException("The device did not finish the ADB handshake")
                }
                if (token != generation || released) {
                    active.disconnect()
                    return@launch
                }
                connection = active
                refresh(active, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Reading device health on $host:$port failed", e)
                runCatching { opened?.disconnect() }
                connection = null
                if (token == generation) {
                    _state.value = State(
                        connecting = false,
                        message = getApplication<Application>().getString(R.string.app_picker_failed),
                    )
                }
            }
        }
    }

    fun refresh() {
        val active = connection ?: return
        val token = generation
        job?.cancel()
        job = viewModelScope.launch(Dispatchers.IO) {
            refresh(active, token)
        }
    }

    /** Applies a battery change, then reloads so the card shows what the device now reports. */
    fun batteryCommand(command: String, successRes: Int, failureRes: Int) {
        val active = connection ?: return
        val token = generation
        job?.cancel()
        job = viewModelScope.launch(Dispatchers.IO) {
            _state.value = _state.value.copy(batteryBusy = true, message = null)
            val result = runCatching { active.runShellCommand(command) }
            if (token != generation) return@launch
            val ok = result.isSuccess && !looksLikeFailure(result.getOrDefault(""))
            if (!ok) Log.w(TAG, "Battery command failed: $command", result.exceptionOrNull())
            _state.value = _state.value.copy(
                batteryBusy = false,
                message = getApplication<Application>().getString(
                    if (ok) successRes else failureRes,
                ),
            )
            refresh(active, token, keepMessage = true)
        }
    }

    private fun refresh(active: AdbDeviceConnection, token: Int, keepMessage: Boolean = false) {
        // Each command is isolated. A ROM that rejects `top` or `dumpsys battery` must not blank
        // the whole panel.
        val props = read(DeviceHealthCommands.PROPS)
        val cpuInfo = read(DeviceHealthCommands.CPUINFO)
        val cpuUsage = read(DeviceHealthCommands.CPU_USAGE)
        val battery = read(DeviceHealthCommands.BATTERY)
        val storage = read(DeviceHealthCommands.STORAGE)
        val memory = read(DeviceHealthCommands.MEMORY)
        if (token != generation || released) return

        val (storedUsed, storedTotal) = DeviceHealthParser.storage(storage)
        val (memUsed, memTotal) = DeviceHealthParser.memory(memory)
        val combined = DeviceHealthParser.props(props).copy(
            cpuModel = DeviceHealthParser.cpuModel(cpuInfo),
            cpuUsagePercent = DeviceHealthParser.cpuUsage(cpuUsage),
            storageUsedBytes = storedUsed,
            storageTotalBytes = storedTotal,
            memoryUsedBytes = memUsed,
            memoryTotalBytes = memTotal,
        ).mergeBattery(DeviceHealthParser.battery(battery))
        val previous = _state.value
        _state.value = State(
            connecting = false,
            health = combined,
            message = if (keepMessage) previous.message else previous.message?.takeIf {
                it == getApplication<Application>().getString(R.string.app_picker_authorize)
            },
            batteryBusy = if (keepMessage) false else previous.batteryBusy,
            refreshedAt = System.currentTimeMillis(),
        )
    }

    private fun read(command: String): String = try {
        connection?.runShellCommand(command).orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.w(TAG, "Device health command failed: $command", e)
        ""
    }

    private fun looksLikeFailure(output: String): Boolean {
        val lower = output.trim().lowercase()
        return lower.startsWith("error:") || lower.contains("permission denied") ||
            lower.contains("operation not permitted")
    }

    override fun onCleared() {
        released = true
        job?.cancel()
        runCatching { connection?.disconnect() }
        connection = null
        super.onCleared()
    }

    private companion object {
        const val TAG = "DeviceHealth"
    }
}

/** Battery fields are read by a separate command; keep the rest of the panel when it fails. */
private fun DeviceHealth.mergeBattery(other: DeviceHealth): DeviceHealth = copy(
    batteryLevel = other.batteryLevel ?: batteryLevel,
    batteryTemperatureC = other.batteryTemperatureC ?: batteryTemperatureC,
    batteryVoltageMv = other.batteryVoltageMv ?: batteryVoltageMv,
    batteryHealth = other.batteryHealth ?: batteryHealth,
    charging = other.charging ?: charging,
    chargeSource = other.chargeSource ?: chargeSource,
)
