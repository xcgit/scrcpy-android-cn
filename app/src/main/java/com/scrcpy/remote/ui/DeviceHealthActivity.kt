package com.scrcpy.remote.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.scrcpy.remote.R
import com.scrcpy.remote.session.DeviceHealth
import com.scrcpy.remote.session.DeviceHealthParser
import com.scrcpy.remote.session.DeviceHealthViewModel

/** ADB-only device information and battery tools. No mirroring session or video is started. */
class DeviceHealthActivity : ComponentActivity() {

    private val viewModel: DeviceHealthViewModel by viewModels {
        ViewModelProvider.AndroidViewModelFactory.getInstance(application)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        if (host.isNullOrBlank()) {
            finish()
            return
        }
        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
        viewModel.connect(host, port)
        setContent {
            DeviceHealthScreen(
                viewModel = viewModel,
                deviceName = deviceName,
                onBack = ::finish,
            )
        }
    }

    companion object {
        internal const val EXTRA_HOST = "host"
        internal const val EXTRA_PORT = "port"
        internal const val EXTRA_DEVICE_NAME = "deviceName"
        internal const val DEFAULT_PORT = 5555

        fun newIntent(context: Context, host: String, port: Int, deviceName: String? = null): Intent =
            Intent(context, DeviceHealthActivity::class.java)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)
                .putExtra(EXTRA_DEVICE_NAME, deviceName)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceHealthScreen(
    viewModel: DeviceHealthViewModel,
    deviceName: String?,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val scroll = rememberScrollState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.device_health_title))
                        if (!deviceName.isNullOrBlank()) Text(deviceName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.app_picker_back))
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.refresh() }) {
                        Icon(Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.device_health_refresh))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).navigationBarsPadding()
                .padding(horizontal = 16.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.device_help), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)

            if (state.connecting) {
                Row(Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(state.message ?: stringResource(R.string.app_picker_connecting))
                }
                return@Column
            }

            if (state.message != null) {
                Text(state.message!!, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }

            val health = state.health
            InfoGrid(health)
            UsageCard(
                icon = Icons.Default.Storage,
                label = stringResource(R.string.device_health_storage),
                used = health.storageUsedBytes,
                total = health.storageTotalBytes,
                percent = health.storageUsedPercent,
            )
            UsageCard(
                icon = Icons.Default.Memory,
                label = stringResource(R.string.device_health_memory),
                used = health.memoryUsedBytes,
                total = health.memoryTotalBytes,
                percent = health.memoryUsedPercent,
            )
            BatteryCard(
                health = health,
                busy = state.batteryBusy,
                onLevel = { level ->
                    viewModel.batteryCommand(
                        DeviceHealthParser.BatteryControl.setLevel(level),
                        R.string.device_health_battery_applied,
                        R.string.device_health_battery_failed,
                    )
                },
                onPlug = { source ->
                    viewModel.batteryCommand(
                        DeviceHealthParser.BatteryControl.setPlug(source),
                        R.string.device_health_battery_applied,
                        R.string.device_health_battery_failed,
                    )
                },
                onReset = {
                    viewModel.batteryCommand(
                        DeviceHealthParser.BatteryControl.RESET,
                        R.string.device_health_battery_reset_done,
                        R.string.device_health_battery_failed,
                    )
                },
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun InfoGrid(health: DeviceHealth) {
    val cells = listOf(
        stringResource(R.string.device_health_cpu_usage) to health.cpuUsagePercent?.let { "$it%" },
        stringResource(R.string.device_health_battery_level) to health.batteryLevel?.let { "$it%" },
        stringResource(R.string.device_health_android) to health.androidVersion,
        stringResource(R.string.device_health_serial) to health.serial,
        stringResource(R.string.device_health_manufacturer) to health.manufacturer,
        stringResource(R.string.device_health_cpu_model) to (health.cpuModel ?: health.hardware),
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        cells.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { (label, value) ->
                    Card(Modifier.weight(1f)) {
                        Column(Modifier.fillMaxWidth().heightIn(min = 84.dp).padding(12.dp)) {
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            Text(value ?: "—", style = MaterialTheme.typography.titleMedium,
                                color = if (value == null) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    used: Long?,
    total: Long?,
    percent: Int?,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (percent != null) Text("$percent%", style = MaterialTheme.typography.titleSmall)
            }
            if (used != null && total != null) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.device_health_used_of, formatBytes(used), formatBytes(total)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (percent ?: 0) / 100f },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                )
            } else {
                Spacer(Modifier.height(4.dp))
                Text("—", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun BatteryCard(
    health: DeviceHealth,
    busy: Boolean,
    onLevel: (Int) -> Unit,
    onPlug: (String) -> Unit,
    onReset: () -> Unit,
) {
    var levelInput by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.BatteryChargingFull, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.device_health_battery_tools),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            }
            val parts = mutableListOf<String>()
            health.batteryTemperatureC?.let { parts += stringResource(R.string.device_health_temp, it) }
            health.batteryVoltageMv?.let { parts += stringResource(R.string.device_health_voltage, it) }
            health.batteryHealth?.let { parts += stringResource(R.string.device_health_health, it) }
            health.chargeSource?.let { parts += it }
            if (parts.isNotEmpty()) Text(parts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)

            Text(stringResource(R.string.device_health_battery_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)

            OutlinedTextField(
                value = levelInput,
                onValueChange = { levelInput = it.filter { c -> c.isDigit() }.take(3) },
                label = { Text(stringResource(R.string.device_health_battery_hint)) },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    levelInput.toIntOrNull()?.let(onLevel)
                }, enabled = !busy && levelInput.toIntOrNull() != null,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.device_health_battery_apply))
                }
                OutlinedButton(onClick = onReset, enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.device_health_battery_reset))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("ac" to R.string.device_health_plug_ac,
                    "usb" to R.string.device_health_plug_usb,
                    "wireless" to R.string.device_health_plug_wireless).forEach { (source, label) ->
                    OutlinedButton(onClick = { onPlug(source) }, enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                        Text(stringResource(label))
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.0f MB".format(bytes / (1024.0 * 1024))
    else -> "%.0f KB".format(bytes / 1024.0)
}
