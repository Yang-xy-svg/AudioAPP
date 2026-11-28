package com.example.audio_app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Icon
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.example.audio_app.R
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.audio_app.AudioAppViewModel
import com.example.audio_app.AudioUiState
import com.example.audio_app.BleLinkState
import com.example.audio_app.ble.MicState
import com.example.audio_app.ble.OpenMicBleStatus
import com.example.audio_app.ble.WifiState
import com.example.audio_app.data.DownloadState
import com.example.audio_app.data.OpenMicProtocol
import com.example.audio_app.data.Recording
import com.example.audio_app.data.formatByteCount
import com.example.audio_app.ui.theme.AudioAPPTheme
import androidx.core.content.ContextCompat

@Composable
fun AudioAppScreen(viewModel: AudioAppViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val blePermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }
    val hasBlePermissions = blePermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            viewModel.startBle()
        } else {
            viewModel.blePermissionDenied()
        }
    }
    var exportSourcePath by rememberSaveable { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { target ->
        val sourcePath = exportSourcePath
        exportSourcePath = null
        if (sourcePath != null && target != null) viewModel.exportRecording(sourcePath, target)
    }
    AudioAppContent(
        state = state,
        onAddressChange = viewModel::updateAddress,
        onConnect = { viewModel.connect() },
        onQuerySdCard = viewModel::querySdCard,
        onDiscover = viewModel::discoverDevice,
        onStartBle = {
            if (hasBlePermissions) viewModel.startBle() else permissionLauncher.launch(blePermissions)
        },
        onStopBle = viewModel::stopBle,
        onStartRecording = viewModel::startRecording,
        onPowerOff = viewModel::powerOff,
        onStopRecording = viewModel::stopRecording,
        onDownload = viewModel::download,
        onDownloadAndPlay = viewModel::downloadAndPlay,
        onPrioritizeBleDownload = viewModel::prioritizeBleDownload,
        onTogglePlayback = viewModel::togglePlayback,
        onSeek = viewModel::seekPlayback,
        onSendWifiCredentials = viewModel::sendWifiCredentials,
        onConnectWifi = { viewModel.setWifiEnabled(true) },
        onDisconnectWifi = { viewModel.setWifiEnabled(false) },
        onDeleteCached = viewModel::deleteCached,
        onExport = { recording ->
            viewModel.recordingExportPath(recording)?.let { path ->
                exportSourcePath = path
                exportLauncher.launch(recording.name)
            }
        },
        onDismissFeedback = viewModel::clearFeedback,
        onNetworkMode = viewModel::selectNetworkMode,
        onTransferMode = viewModel::selectTransfer,
        onDownloadAllWifi = viewModel::downloadAllWifi,
        onToggleDownloadPause = viewModel::toggleDownloadPause,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioAppContent(
    state: AudioUiState,
    onAddressChange: (String) -> Unit,
    onConnect: () -> Unit,
    onQuerySdCard: () -> Unit,
    onDiscover: () -> Unit,
    onStartBle: () -> Unit,
    onStopBle: () -> Unit,
    onStartRecording: () -> Unit,
    onPowerOff: () -> Unit,
    onStopRecording: () -> Unit,
    onDownload: (Recording) -> Unit,
    onDownloadAndPlay: (Recording) -> Unit,
    onTogglePlayback: (Recording) -> Unit,
    onSeek: (Recording, Float) -> Unit,
    onSendWifiCredentials: (String, String) -> Unit,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onDeleteCached: (Recording) -> Unit,
    onDismissFeedback: () -> Unit,
    onNetworkMode: (Boolean) -> Unit = {},
    onTransferMode: (Boolean) -> Unit = {},
    onDownloadAllWifi: () -> Unit = {},
    onToggleDownloadPause: () -> Unit = {},
    onExport: (Recording) -> Unit = {},
    onPrioritizeBleDownload: (Recording) -> Unit = {},
) {
    val context = LocalContext.current
    var deleteTarget by remember { mutableStateOf<Recording?>(null) }
    var wifiDialogOpen by remember { mutableStateOf(false) }

    var page by rememberSaveable { mutableStateOf(0) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val pageLabels = listOf("录音", "文件", "连接")
    val pageIcons = listOf(R.drawable.ic_record, R.drawable.ic_files, R.drawable.ic_connect)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Image(painterResource(R.drawable.bean_mark), null, Modifier.size(32.dp))
                        Text("录音豆", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                },
                actions = {
                    Text(if (state.bleState == BleLinkState.CONNECTED) "● 设备在线" else "○ 设备未连接", modifier = Modifier.padding(end = 20.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                pageLabels.forEachIndexed { index, label ->
                    NavigationBarItem(selected = page == index, onClick = { page = index }, icon = { Icon(painterResource(pageIcons[index]), null, Modifier.size(24.dp)) }, label = { Text(label) })
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            when (page) {
                0 -> item {
                    RecorderHome(state, onPowerOff = onPowerOff, onRecord = { if (state.bleStatus?.recording == true) onStopRecording() else onStartRecording() }, onConnections = { page = 2 })
                }
                1 -> {
                    val canPrioritizeBle = !state.wifiTransfer && !state.usingCachedLibrary &&
                        state.bleState == BleLinkState.CONNECTED && state.bleFilesLoaded
                    item { BeanHeading("声音收藏夹", "录下的每一刻，都在这里。") }
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("传输方式", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                    TextButton(onClick = onToggleDownloadPause) {
                                        Text(if (state.downloadsPaused) "继续下载" else "暂停下载")
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    androidx.compose.material3.FilterChip(selected = !state.wifiTransfer, onClick = { onTransferMode(false) }, label = { Text("蓝牙自动同步") })
                                    androidx.compose.material3.FilterChip(selected = state.wifiTransfer, onClick = { onTransferMode(true) }, label = { Text("WiFi 高速传输") })
                                }
                                Text(if (state.wifiTransfer) "蓝牙文件同步已暂停，录音控制仍可使用。WiFi 接通后可下载单个文件或全部未保存录音。" else "空闲时自动同步，适合短录音。长录音可切换 WiFi 加快传输。", style = MaterialTheme.typography.bodySmall)
                                if (state.wifiTransfer) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        androidx.compose.material3.FilterChip(selected = state.useAccessPoint, onClick = { onNetworkMode(true) }, label = { Text("AP 直连") }, enabled = state.transfers.isEmpty() && state.pendingCommand == null)
                                        androidx.compose.material3.FilterChip(selected = !state.useAccessPoint, onClick = { onNetworkMode(false) }, label = { Text("共用局域网") }, enabled = state.transfers.isEmpty() && state.pendingCommand == null)
                                    }
                                    FilledTonalButton(onClick = onQuerySdCard, enabled = !state.isLoading && state.bleStatus?.recording != true, modifier = Modifier.fillMaxWidth()) { Text("连接 WiFi 并刷新列表") }
                                    OutlinedButton(onClick = { page = 2 }, modifier = Modifier.fillMaxWidth()) { Text("打开连接页设置网络") }
                                    OutlinedButton(onClick = { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) }, modifier = Modifier.fillMaxWidth()) { Text("打开手机 WiFi 设置") }
                                    Text(if (state.useAccessPoint) "连接 OpenMic 热点后，选择保持连接（无需互联网）。" else "手机和录音豆需连接同一路由器；账号密码可在连接页设置。", style = MaterialTheme.typography.bodySmall)
                                    Button(onClick = onDownloadAllWifi, enabled = state.connectedAddress != null && !state.isLoading && state.bleStatus?.recording != true && state.recordings.any { it.name !in state.cachedNames }, modifier = Modifier.fillMaxWidth()) { Text("下载全部未保存录音") }
                                }
                            }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (state.usingCachedLibrary) "手机已保存 · ${state.recordings.size} 条" else "SD 卡录音 · ${state.recordings.size} 条", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            FilledTonalButton(onClick = onQuerySdCard, enabled = !state.isLoading && state.bleStatus?.recording != true) { Text(if (state.isLoading) "查询中…" else "刷新列表") }
                        }
                    }
                    if (state.isLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    item { Text(if (state.downloadsPaused) "下载已暂停" else if (state.wifiTransfer) if (state.connectedAddress != null) "WiFi 高速传输 · ${state.connectedAddress}" else "WiFi 尚未连接 · 蓝牙文件同步已暂停" else state.bleSyncMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                    if (state.recordings.isEmpty() && !state.isLoading) item { EmptyRecordingsCard(state.usingCachedLibrary, state.connectedAddress != null || state.bleFilesLoaded) }
                    items(state.recordings, key = { it.name }) { recording ->
                        RecordingCard(
                            recording = recording,
                            cached = state.cachedNames.contains(recording.name),
                            transfer = state.transfers[recording.name],
                            downloadsPaused = state.downloadsPaused,
                            canPrioritizeBle = canPrioritizeBle,
                            prioritized = state.priorityBleName == recording.name,
                            playingName = state.playingName,
                            isPlaying = state.isPlaying,
                            playbackPositionMs = state.playbackPositionMs,
                            playbackDurationMs = state.playbackDurationMs,
                            onDownload = { onDownload(recording) },
                            onDownloadAndPlay = { onDownloadAndPlay(recording) },
                            onPrioritizeBleDownload = { onPrioritizeBleDownload(recording) },
                            onTogglePlayback = { onTogglePlayback(recording) },
                            onSeek = { onSeek(recording, it) },
                            onDelete = { deleteTarget = recording },
                            onExport = { onExport(recording) },
                        )
                    }
                    item { Text("停止录音后自动通过蓝牙同步，可离线播放；删除手机副本不会影响 SD 卡。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                2 -> {
                    item { BeanConnections(state, onStartBle, onStopBle, onConnectWifi, onDisconnectWifi, onNetworkMode, { wifiDialogOpen = true }, { address -> onAddressChange(address); advanced = true }) }
                    item { TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起手动连接" else "手动地址与设备发现") } }
                    if (advanced) item { ConnectionCard(state, onAddressChange, onConnect, onDiscover) }
                }
            }
            if (state.error != null) item { FeedbackBanner(state.error, true, onDismissFeedback) }
            else if (state.notice != null) item { FeedbackBanner(state.notice, false, onDismissFeedback) }
            item { Spacer(Modifier.height(8.dp)) }
        }
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除本机录音？") },
            text = { Text("只会删除手机中已下载的副本，录音卡 SD 卡上的文件不会被删除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteCached(target)
                        deleteTarget = null
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("取消")
                }
            },
        )
    }

    if (wifiDialogOpen) {
        WifiSetupDialog(
            onDismiss = { wifiDialogOpen = false },
            onConfirm = { ssid, password ->
                wifiDialogOpen = false
                onSendWifiCredentials(ssid, password)
            },
        )
    }
}

/** Asks for a network and hands it to the device over BLE.
 *
 *  The password field is masked but not otherwise validated: an empty one is
 *  allowed because open networks exist, and only the device can say whether the
 *  credentials are right. */
@Composable
private fun WifiSetupDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置录音卡的 WiFi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "通过蓝牙保存网络名称和密码，不会重启录音卡。保存后点击“连接 WiFi”联网；如已连接，请先断开再连接。密码留空表示开放网络。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("WiFi 名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = if (passwordVisible) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        androidx.compose.ui.text.input.PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        TextButton(onClick = { passwordVisible = !passwordVisible }) {
                            Text(if (passwordVisible) "隐藏" else "显示")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(ssid, password) },
                enabled = ssid.isNotBlank(),
            ) {
                Text("发送")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun ConnectionCard(
    state: AudioUiState,
    onAddressChange: (String) -> Unit,
    onConnect: () -> Unit,
    onDiscover: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "连接录音卡",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "输入录音卡的 IP 地址或主机名，手机和录音卡需要连接同一个 Wi-Fi。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = state.address,
                onValueChange = onAddressChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("录音卡地址") },
                placeholder = { Text("例如 192.168.1.50 或 mic.local") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        focusManager.clearFocus()
                        onConnect()
                    },
                ),
                shape = RoundedCornerShape(14.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        onConnect()
                    },
                    modifier = Modifier.weight(1f),
                    enabled = state.address.isNotBlank() && !state.isLoading,
                ) {
                    Text(if (state.isLoading) "连接中…" else "连接")
                }
                OutlinedButton(
                    onClick = onDiscover,
                    modifier = Modifier.weight(1f),
                    enabled = !state.isLoading,
                ) {
                    Text(if (state.isDiscovering) "停止查找" else "自动发现")
                }
            }

            if (state.connectedAddress != null) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "●",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = state.connectedAddress,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BleStandbyCard(
    state: AudioUiState,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onOpenWifiDialog: () -> Unit,
    onStartBle: () -> Unit,
    onStopBle: () -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
) {
    val context = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.35f),
        ),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "蓝牙待机连接",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = bleStateText(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.bleState == BleLinkState.SCANNING ||
                    state.bleState == BleLinkState.CONNECTING
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            if (state.bleState == BleLinkState.CONNECTED) {
                state.bleStatus?.let { status ->
                    Text(
                        text = listOfNotNull(
                            state.bleDeviceName?.let { "设备：$it" },
                            "录音：${if (status.recording) "进行中" else "待机"}",
                            status.sdPresent?.let {
                                "SD 卡：${if (it) if (status.sdMounted == true) "已挂载" else "未挂载" else "未插入"}"
                            },
                            "Wi-Fi：${wifiStateText(status)}",
                        ).joinToString("  ·  "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // Recording progress. The firmware reports it once a second
                    // while a file is open, so this ticks on its own without a
                    // timer on the phone; between a size-limit rollover and the
                    // next file the segment reads zero and this line disappears.
                    if (status.recording && status.recordSeg > 0) {
                        Text(
                            text = recordProgressLine(status),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    // Battery: percentage, voltage and charge state together.
                    // The percentage alone would be misleading, because a linear
                    // map of a lithium cell's voltage reads high mid-range and
                    // higher still while charging.
                    Text(
                        text = batteryLine(status),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = when {
                            status.charging -> MaterialTheme.colorScheme.primary
                            (status.batteryPercent ?: 100) < 15 -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )

                    // Boot-time microphone self test. This is the check that
                    // explains a silent recording, so it is worth showing even
                    // though it only reflects the state at power on.
                    val micWarn = status.micLeft == MicState.FAIL || status.micRight == MicState.FAIL
                    Text(
                        text = "麦克风自检（开机时）：左 ${micStateText(status.micLeft)}" +
                            "  ·  右 ${micStateText(status.micRight)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (micWarn) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )

                    val busy = state.pendingCommand != null
                    val recording = status.recording
                    // Both "on" and "connecting" count as on: the radio is up
                    // and the user's next move there is to turn it off.
                    val wifiOn = status.apRunning
                    Button(
                        onClick = if (status.recording) onStopRecording else onStartRecording,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy && (status.recording || status.sdMounted == true),
                        colors = if (status.recording) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                    ) {
                        Text(
                            when {
                                busy && state.pendingCommand == "REC_ON" -> "正在开始录音…"
                                busy && state.pendingCommand == "REC_OFF" -> "正在停止录音…"
                                status.recording -> "停止录音"
                                else -> "开始录音"
                            },
                        )
                    }
                    if (!busy && !status.recording && status.sdMounted != true) {
                        Text(
                            text = "SD 卡未挂载，无法开始录音",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (status.recording) {
                        Text(
                            text = "录音期间不能查询或下载文件，停止并保存完成后自动刷新。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // The radio is off by default, so a device that has never
                    // been told which network to join needs a way in. The
                    // credentials travel over BLE for exactly that reason.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) },
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                        ) {
                            Text("手机 WiFi 设置")
                        }
                        /* The radio state is the device's to report, so the
                         * button follows what it last said rather than what was
                         * asked for: a press starts a request, and the label
                         * flips only once the recorder agrees. */
                        OutlinedButton(
                            onClick = {
                                if (wifiOn) onDisconnectWifi() else onConnectWifi()
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !busy && !recording,
                        ) {
                            Text(
                                when {
                                    busy && state.pendingCommand == "AP_ON" -> "正在开启…"
                                    busy && state.pendingCommand == "AP_OFF" -> "正在关闭…"
                                    wifiOn -> "关闭热点"
                                    else -> "开启直连热点"
                                },
                            )
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.bleState == BleLinkState.CONNECTED ||
                    state.bleState == BleLinkState.SCANNING ||
                    state.bleState == BleLinkState.CONNECTING
                ) {
                    OutlinedButton(onClick = onStopBle, modifier = Modifier.weight(1f)) {
                        Text("断开蓝牙")
                    }
                } else {
                    Button(
                        onClick = onStartBle,
                        modifier = Modifier.weight(1f),
                        enabled = state.bleSupported,
                    ) {
                        Text("蓝牙待机连接")
                    }
                }
            }
        }
    }
}

@Composable
private fun bleStateText(state: AudioUiState): String {
    if (!state.bleSupported) return "当前手机不支持蓝牙"
    return when (state.bleState) {
        BleLinkState.IDLE -> "空闲时通过蓝牙自动同步录音"
        BleLinkState.SCANNING -> "正在查找录音卡的蓝牙广播…"
        BleLinkState.CONNECTING -> "正在建立连接…"
        BleLinkState.CONNECTED -> "蓝牙已连接，录音状态实时可见"
        BleLinkState.DISCONNECTED -> "连接已断开，可重新连接"
    }
}

private fun micStateText(state: MicState): String = when (state) {
    MicState.OK -> "正常"
    MicState.FAIL -> "异常"
    MicState.UNTESTED -> "检测中"
    MicState.UNKNOWN -> "未知"
}

/** "电池：78%  ·  3.88 V  ·  ⚡ 充电中"
 *
 *  Voltage is shown next to the percentage on purpose: the percentage comes from
 *  a straight line between 3.1 V and 4.1 V, and a lithium cell is not linear, so
 *  the number is optimistic in the middle of the range. The raw voltage lets the
 *  reader see through that. */
private fun batteryLine(status: OpenMicBleStatus): String {
    val percent = status.batteryPercent
    val mv = status.batteryMv
    val state = when {
        status.charging -> "⚡ 充电中"
        status.usbPower -> "已接电源"
        else -> null
    }
    if (mv == null) {
        // No reading happens while the device is charging on some boards, and
        // before the first ADC sample. Say which rather than showing nothing.
        return state?.let { "电池：$it" } ?: "电池：—"
    }
    return buildString {
        append("电池：")
        if (percent != null) append("$percent%")
        append("  ·  ")
        append("%.2f".format(mv / 1000.0))
        append(" V")
        if (state != null) {
            append("  ·  ")
            append(state)
        }
    }
}

/** Position slider for the recording that is currently loaded.
 *
 *  Keeps its own value while the user drags: position updates arrive four times
 *  a second, and letting them through mid-drag would fight the thumb. The seek
 *  is issued only when the drag ends, so scrubbing a long file does not queue
 *  dozens of seeks. */
@Composable
private fun PlaybackScrubber(
    positionMs: Int,
    durationMs: Int,
    onSeek: (Float) -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    val reportedFraction = if (durationMs > 0) {
        (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val fraction = if (dragging) dragFraction else reportedFraction
    val shownPosition = if (dragging) (durationMs * dragFraction).toInt() else positionMs

    Column(modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = fraction,
            onValueChange = {
                dragging = true
                dragFraction = it
            },
            onValueChangeFinished = {
                dragging = false
                onSeek(dragFraction)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatPlaybackTime(shownPosition),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatPlaybackTime(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "1:05" or "1:02:03" for a duration in milliseconds. */
private fun formatPlaybackTime(milliseconds: Int): String {
    val totalSeconds = milliseconds.coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/** "已关闭" and "连接中" both have no address, so the state has to come from the
 *  device rather than from an empty IP. Firmware without the field falls back to
 *  whatever an empty address implies. */
private fun wifiStateText(status: OpenMicBleStatus): String = when (status.wifiState) {
    WifiState.OFF -> "已关闭"
    WifiState.CONNECTING -> "连接中"
    WifiState.ON -> status.wifiIp ?: "已连接"
    WifiState.UNKNOWN -> status.wifiIp ?: "状态未知"
}

/** "已录 00:12:34 · 第 24 段 · 5.7 MB · 0024-20261029T143000.WAV"
 *
 *  The size is the data written, which is what the card reports; the file also
 *  carries a 44 byte header, so the on-card length is slightly larger. */
private fun recordProgressLine(status: OpenMicBleStatus): String = listOfNotNull(
    "已录 ${formatPlaybackTime(status.recordSeconds * 1000)}",
    "第 ${status.recordSeg} 段",
    if (status.recordBytes > 0) formatByteCount(status.recordBytes) else null,
    status.recordFile,
).joinToString("  ·  ")

@Composable
private fun RecordingCard(
    recording: Recording,
    cached: Boolean,
    transfer: DownloadState?,
    downloadsPaused: Boolean,
    canPrioritizeBle: Boolean,
    prioritized: Boolean,
    playingName: String?,
    isPlaying: Boolean,
    playbackPositionMs: Int,
    playbackDurationMs: Int,
    onDownload: () -> Unit,
    onDownloadAndPlay: () -> Unit,
    onPrioritizeBleDownload: () -> Unit,
    onTogglePlayback: () -> Unit,
    onSeek: (Float) -> Unit,
    onDelete: () -> Unit,
    onExport: () -> Unit,
) {
    val isCurrent = playingName == recording.name
    val isDownloading = transfer != null
    val notePrefs = LocalContext.current.getSharedPreferences("recording_notes", android.content.Context.MODE_PRIVATE)
    var note by remember(recording.name) { mutableStateOf(notePrefs.getString(recording.name, "").orEmpty()) }
    var editingNote by remember(recording.name) { mutableStateOf(false) }
    var draftNote by remember(recording.name) { mutableStateOf("") }
    if (editingNote) AlertDialog(
        onDismissRequest = { editingNote = false },
        title = { Text("录音备注") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("备注保存在这台手机，清空后保存即可删除。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(value = draftNote, onValueChange = { draftNote = it.take(500) }, minLines = 3, label = { Text("写下这段录音的内容…") }, supportingText = { Text("${draftNote.length}/500") })
        } },
        confirmButton = { TextButton(onClick = {
            note = draftNote.trim()
            notePrefs.edit().putString(recording.name, note).apply()
            editingNote = false
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = { editingNote = false }) { Text("取消") } },
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrent) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = OpenMicProtocol.displayName(recording.name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OpenMicProtocol.sequenceLabel(recording.name)?.let {
                            MetaText(it)
                        }
                        recording.sizeLabel?.takeIf { it.isNotBlank() }?.let {
                            MetaText(it)
                        }
                        if (cached) {
                            MetaText("已保存到手机")
                        }
                    }
                }
                if (isCurrent) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        shape = RoundedCornerShape(50),
                    ) {
                        Text(
                            text = if (isPlaying) "播放中" else "已暂停",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { draftNote = note; editingNote = true }) { Text(if (note.isBlank()) "＋ 添加备注" else "编辑备注") }
            if (transfer != null) {
                val fraction = if (transfer.total > 0) {
                    (transfer.received.toFloat() / transfer.total).coerceIn(0f, 1f)
                } else {
                    null
                }
                if (fraction == null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val progressText = if (transfer.total > 0) {
                    "${formatByteCount(transfer.received)} / ${formatByteCount(transfer.total)}"
                } else {
                    "已接收 ${formatByteCount(transfer.received)}"
                }
                val speedText = transfer.bytesPerSecond.takeIf { it > 0 }?.let { "${formatByteCount(it)}/s" }
                    ?: "测速中"
                Text(
                    text = if (downloadsPaused) "$progressText · 已暂停" else "$progressText · $speedText",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (isCurrent && playbackDurationMs > 0) {
                PlaybackScrubber(
                    positionMs = playbackPositionMs,
                    durationMs = playbackDurationMs,
                    onSeek = onSeek,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (cached) {
                    FilledTonalButton(
                        onClick = onTogglePlayback,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            when {
                                isCurrent && isPlaying -> "暂停"
                                isCurrent -> "继续播放"
                                else -> "播放"
                            },
                        )
                    }
                    TextButton(onClick = onExport, enabled = !isDownloading) {
                        Text("导出 WAV")
                    }
                    TextButton(
                        onClick = onDelete,
                        enabled = !isDownloading,
                    ) {
                        Text("删除")
                    }
                } else {
                    Button(
                        onClick = onDownloadAndPlay,
                        modifier = Modifier.weight(1f),
                        enabled = !isDownloading,
                    ) {
                        Text(if (isDownloading && downloadsPaused) "下载已暂停" else if (isDownloading) "下载中…" else "下载并播放")
                    }
                    if (canPrioritizeBle) {
                        TextButton(
                            onClick = onPrioritizeBleDownload,
                            enabled = !isDownloading && !prioritized,
                        ) {
                            Text(if (prioritized) "已优先" else "优先下载")
                        }
                    } else {
                        TextButton(onClick = onDownload, enabled = !isDownloading) {
                            Text("仅下载")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetaText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FeedbackBanner(
    text: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val container = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val content = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onDismiss) {
                Text("关闭", color = content)
            }
        }
    }
}

@Composable
private fun ConnectionHelpCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        ),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text(
                text = "连接提示",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "• App 通过 http://设备地址/files 查询 SD 卡录音文件。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "• 录音卡默认会在录音期间关闭 Wi-Fi，停止录音后再连接。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "• 下载时不要拔出 SD 卡；下载的是 WAV 原文件。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun EmptyRecordingsCard(usingCachedLibrary: Boolean, queried: Boolean = true) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 30.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (usingCachedLibrary) "还没有下载过录音" else if (!queried) "你的声音，等你收藏" else "SD 卡上没有 WAV 录音",
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = if (!queried) "到连接页连接豆子热点，再点“刷新列表”。" else "回到录音页开始记录，停止后刷新列表。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun AudioAppPreview() {
    val sample = listOf(
        Recording("0002-20261021T203015.WAV", "2.4 MB"),
        Recording("0001-20261020T091422.WAV", "11.8 MB"),
    )
    AudioAPPTheme(dynamicColor = false) {
        AudioAppContent(
            state = AudioUiState(
                address = "http://mic.local",
                connectedAddress = "http://mic.local",
                recordings = sample,
                cachedNames = setOf(sample.first().name),
                playingName = sample.first().name,
                isPlaying = true,
                notice = "已连接，找到 2 条录音",
            ),
            onAddressChange = {},
            onConnect = {},
            onQuerySdCard = {},
            onDiscover = {},
            onStartBle = {},
            onStopBle = {},
            onStartRecording = {},
            onPowerOff = {},
            onStopRecording = {},
            onDownload = {},
            onDownloadAndPlay = {},
            onTogglePlayback = {},
            onSeek = { _, _ -> },
            onSendWifiCredentials = { _, _ -> },
            onConnectWifi = {},
            onDisconnectWifi = {},
            onDeleteCached = {},
            onDismissFeedback = {},
        )
    }
}
