package com.scrcpy.remote.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.scrcpy.remote.R
import com.scrcpy.remote.scrcpy.DeviceApp
import com.scrcpy.remote.session.AppPickerViewModel
import com.scrcpy.remote.session.RemoteAppPicker

/**
 * Picks one app to open in its own window on the remote device.
 *
 * ADB only: the device's own app names are read with the scrcpy server's one-shot list mode,
 * which opens no video stream and exits on its own. Choosing an app starts the ordinary mirror
 * with a one-session override that gives the app its own virtual display.
 */
class AppPickerActivity : ComponentActivity() {

    private val viewModel: AppPickerViewModel by viewModels {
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
        val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
        viewModel.connect(host, port)
        setContent {
            AppPickerScreen(
                viewModel = viewModel,
                host = host,
                port = port,
                deviceName = deviceName,
                onBack = ::finish,
                onOpen = { packageName ->
                    startActivity(MirrorActivity.newIntent(
                        this, host, port, deviceId, singleApp = packageName,
                    ))
                },
            )
        }
    }

    companion object {
        internal const val EXTRA_HOST = "host"
        internal const val EXTRA_PORT = "port"
        internal const val EXTRA_DEVICE_ID = "deviceId"
        internal const val EXTRA_DEVICE_NAME = "deviceName"
        internal const val DEFAULT_PORT = 5555

        fun newIntent(
            context: Context,
            host: String,
            port: Int,
            deviceId: String? = null,
            deviceName: String? = null,
        ): Intent = Intent(context, AppPickerActivity::class.java)
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)
            .putExtra(EXTRA_DEVICE_ID, deviceId)
            .putExtra(EXTRA_DEVICE_NAME, deviceName)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppPickerScreen(
    viewModel: AppPickerViewModel,
    host: String,
    port: Int,
    deviceName: String?,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var favorites by remember { mutableStateOf(RemoteAppPicker.favorites(context, host, port)) }

    // Favourites first, then alphabetical by the name the device uses. Both the name and the
    // package are searched, so a Chinese label and an English package both find the same app.
    val shown = visibleApps(state.apps, query)
        .sortedWith(compareByDescending<DeviceApp> { it.packageName in favorites }
            .thenBy { it.name })

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_picker_title))
                        if (!deviceName.isNullOrBlank()) {
                            Text(deviceName, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.app_picker_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).navigationBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            Text(
                stringResource(R.string.app_picker_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            when {
                state.connecting -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(state.message ?: stringResource(R.string.app_picker_connecting))
                }

                state.apps.isEmpty() -> Column(
                    Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(state.message ?: stringResource(R.string.app_picker_empty))
                    Button(onClick = { viewModel.connect(host, port) }) {
                        Text(stringResource(R.string.retry))
                    }
                }

                else -> {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(R.string.app_picker_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (state.message != null) {
                        Text(state.message!!, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp))
                    }
                    LazyColumn(
                        Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(shown, key = { it.packageName }) { app ->
                            AppRow(
                                app = app,
                                favorite = app.packageName in favorites,
                                onFavoriteChange = { favorite ->
                                    RemoteAppPicker.setFavorite(context, host, port, app.packageName, favorite)
                                    favorites = RemoteAppPicker.favorites(context, host, port)
                                },
                                onOpen = { onOpen(app.packageName) },
                            )
                        }
                    }
                    if (shown.isEmpty()) {
                        Text(stringResource(R.string.app_picker_no_match),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRow(
    app: DeviceApp,
    favorite: Boolean,
    onFavoriteChange: (Boolean) -> Unit,
    onOpen: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onOpen)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            Text(app.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(4.dp))
        IconToggleButton(
            checked = favorite,
            onCheckedChange = onFavoriteChange,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                if (favorite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = stringResource(
                    if (favorite) R.string.app_picker_unfavorite else R.string.app_picker_favorite,
                    app.name,
                ),
            )
        }
        IconButton(onClick = onOpen, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.PlayArrow,
                contentDescription = stringResource(R.string.app_picker_open, app.name))
        }
    }
}
