package com.scrcpy.remote.session

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scrcpy.remote.R
import com.scrcpy.remote.adb.AdbDeviceConnection
import com.scrcpy.remote.scrcpy.DeviceApp
import com.scrcpy.remote.scrcpy.ScrcpySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Connects over ADB only, to list the apps a device will let us open.
 *
 * There is no mirroring session and no video here. The connection belongs to this ViewModel rather
 * than the screen, so a rotation does not reconnect and ask for ADB permission a second time.
 */
class AppPickerViewModel(app: Application) : AndroidViewModel(app) {

    data class State(
        val connecting: Boolean = true,
        /** A message for the user, such as "authorise on the device" or a load failure. */
        val message: String? = null,
        /**
         * Apps the device reported. [DeviceApp.name] is the label the device itself uses, so it
         * is already localised; [DeviceApp.packageName] is kept as the identifier to launch.
         */
        val apps: List<DeviceApp> = emptyList(),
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
                val apps = readApps(active)
                if (token == generation) {
                    _state.value = State(
                        connecting = false,
                        apps = apps,
                        message = if (apps.isEmpty()) {
                            getApplication<Application>().getString(R.string.app_picker_empty)
                        } else null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Listing apps on $host:$port failed", e)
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

    /**
     * The device's own labels come from the scrcpy server's one-shot list mode. It needs no
     * mirroring session, but it does deploy the server jar. Package names alone are a fallback,
     * so a device that refuses the jar still gets a usable list rather than an error.
     */
    private fun readApps(active: AdbDeviceConnection): List<DeviceApp> = try {
        ScrcpySession.listAppsOnDevice(getApplication(), active).filterNot(DeviceApp::system)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.w(TAG, "Could not read app labels; falling back to package names", e)
        RemoteAppPicker.parse(active.runShellCommand(RemoteAppPicker.LIST_COMMAND))
            .map { DeviceApp(it, it, false) }
    }

    override fun onCleared() {
        released = true
        job?.cancel()
        runCatching { connection?.disconnect() }
        connection = null
        super.onCleared()
    }

    private companion object {
        const val TAG = "AppPicker"
    }
}
