package com.example.audio_app.ui

import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.audio_app.AudioUiState
import com.example.audio_app.BleLinkState
import com.example.audio_app.R
import com.example.audio_app.RecordingTimer
import kotlinx.coroutines.delay

@Composable
internal fun BeanHeading(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1).sp)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RecorderHome(state: AudioUiState, onVadDb: (Int) -> Unit, onRecord: () -> Unit, onPowerOff: () -> Unit, onConnections: () -> Unit) {
    val status = state.bleStatus
    val connected = state.bleState == BleLinkState.CONNECTED
    val recording = connected && status?.recording == true
    val enabled = connected && status != null && state.pendingCommand == null &&
        (recording || (status.sdMounted == true && status.recordSeg == 0))
    Column(verticalArrangement = Arrangement.spacedBy(22.dp)) {
        BeanHeading("把声音，留下来", "一颗小豆子，收好每一个值得记住的瞬间。")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), shape = RoundedCornerShape(28.dp)) {
            Row(Modifier.fillMaxWidth().padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("录音豆电量", color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelLarge)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(if (connected) status?.batteryPercent?.toString() ?: "—" else "—", fontSize = 52.sp, fontWeight = FontWeight.Light)
                        Text(" %", modifier = Modifier.padding(bottom = 8.dp), fontSize = 20.sp)
                    }
                    Text(if (!connected) "连接设备后查看" else if (status?.charging == true) "正在充电 · 陪你多录一会儿" else "${status?.batteryMv?.let { "%.2f V".format(it / 1000f) } ?: "电量更新中"} · 电量为估算值", style = MaterialTheme.typography.bodySmall)
                }
                Image(painterResource(R.drawable.bean_mark), contentDescription = "豆子与声波", modifier = Modifier.size(90.dp))
            }
        }
        Card(shape = RoundedCornerShape(30.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 26.dp, horizontal = 22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (recording) "正在记录你的声音" else "准备好，听见生活", style = MaterialTheme.typography.titleMedium)
                RecordingClock(if (recording) state.recordingStartedAtMs else null)
                Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .45f), shape = CircleShape) {
                    Box(Modifier.padding(12.dp), contentAlignment = Alignment.Center) {
                        val label = if (recording) "停止录音" else "开始录音"
                        val canControl = connected && status != null && state.pendingCommand == null
                        Box(
                            modifier = Modifier.size(98.dp).clip(CircleShape)
                                .background(if (!canControl) MaterialTheme.colorScheme.surfaceVariant else if (recording) Color(0xFFC4775B) else MaterialTheme.colorScheme.primary)
                                .combinedClickable(
                                    enabled = canControl,
                                    role = Role.Button,
                                    onClickLabel = label,
                                    onLongClickLabel = "关闭录音豆",
                                    onLongClick = onPowerOff,
                                    onClick = { if (enabled) onRecord() },
                                )
                                .semantics { contentDescription = "录音控制" },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (recording) Box(Modifier.size(24.dp).background(Color.White, RoundedCornerShape(6.dp)))
                            else Icon(painterResource(R.drawable.ic_record), contentDescription = null, modifier = Modifier.size(34.dp))
                        }
                    }
                }
                Text(when { state.pendingCommand == "REC_OFF" -> "正在停止…"; state.pendingCommand == "REC_ON" -> "正在开始…"; recording -> "点击停止录音"; !connected -> "先连接你的录音豆"; status?.recordSeg != 0 && status?.recordSeg != null -> "正在保存录音…"; status?.sdMounted != true -> "请插入并挂载 SD 卡"; else -> "轻点一下，开始录音" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (connected) Text("长按录音键关闭录音豆", style = MaterialTheme.typography.bodySmall)
                if (!connected) TextButton(onClick = onConnections) { Text("前往连接设备 →") }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HomeInfo("SD 卡", if (!connected) "等待连接" else if (status?.sdMounted == true) "已就绪" else "未就绪", Modifier.weight(1f))
            HomeInfo("录音状态", if (recording) "录音中" else if (connected) "待机" else "未连接", Modifier.weight(1f))
        }
        if (connected && status?.vadDb != null) {
            val saved = status.vadDb
            var selected by remember(saved) { mutableIntStateOf(saved) }
            Text("实时声级（估算）  " + (status.soundDb?.let { "$it dB SPL" } ?: "暂无读数"))
            Text("启动人声检测阈值  $selected dB SPL")
            Slider(value = selected.toFloat(), onValueChange = { selected = it.roundToInt() },
                valueRange = 30f..100f, steps = 69)
            Button(onClick = { onVadDb(selected) }, enabled = selected != saved && state.pendingCommand == null) {
                Text("保存阈值（当前 $saved dB SPL）")
            }
        }
        Text("声音会保存在录音豆的 SD 卡中", Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RecordingClock(startMs: Long?) {
    val elapsed by produceState(RecordingTimer.elapsedMs(startMs, SystemClock.elapsedRealtime()), startMs) {
        if (startMs == null) {
            value = 0L
            return@produceState
        }
        while (true) {
            value = RecordingTimer.elapsedMs(startMs, SystemClock.elapsedRealtime())
            delay(1_000 - value % 1_000)
        }
    }
    Text(
        RecordingTimer.format(if (startMs == null) 0 else elapsed),
        fontSize = 38.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = 3.sp,
    )
}

@Composable
private fun HomeInfo(label: String, value: String, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
internal fun BeanConnections(state: AudioUiState, onStartBle: () -> Unit, onStopBle: () -> Unit, onConnectWifi: () -> Unit, onDisconnectWifi: () -> Unit, onMode: (Boolean) -> Unit, onCredentials: () -> Unit, onFillAddress: (String) -> Unit) {
    val context = LocalContext.current
    val connected = state.bleState == BleLinkState.CONNECTED
    val busy = state.bleState == BleLinkState.CONNECTING || state.bleState == BleLinkState.SCANNING
    val ap = state.bleStatus?.apRunning == true
    val selectedAp = state.useAccessPoint
    val networkOn = state.bleStatus?.wifiState == com.example.audio_app.ble.WifiState.ON || state.bleStatus?.wifiState == com.example.audio_app.ble.WifiState.CONNECTING
    val active = if (selectedAp) ap else !ap && networkOn
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        BeanHeading("和豆子连上线", "蓝牙连接后，空闲时自动同步录音。")
        ConnectionPanel("01", "蓝牙连接", if (connected) state.bleDeviceName ?: "录音豆已连接" else if (busy) "正在寻找你的录音豆…" else "连接后查看电量、控制录音并自动同步文件") {
            Button(onClick = if (connected || busy) onStopBle else onStartBle, enabled = state.bleSupported, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text(if (connected) "断开蓝牙" else if (busy) "取消连接" else "连接录音豆")
            }
        }
        ConnectionPanel("02", "WiFi 连接", if (selectedAp) "手机直接连接豆子热点" else "手机和录音豆连接同一个路由器") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = selectedAp, onClick = { onMode(true) }, label = { Text("AP 直连") }, enabled = state.pendingCommand == null)
                FilterChip(selected = !selectedAp, onClick = { onMode(false) }, label = { Text("共用局域网") }, enabled = state.pendingCommand == null)
            }
            if (!selectedAp) OutlinedButton(onClick = onCredentials, enabled = connected && state.pendingCommand == null) { Text("设置路由器账号密码") }
            Button(onClick = if (active) onDisconnectWifi else onConnectWifi, enabled = connected && state.pendingCommand == null && state.bleStatus?.recording != true, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text(if (state.pendingCommand != null) "处理中…" else if (active) "断开 WiFi" else if (selectedAp) "开启直连热点" else "连接路由器")
            }
            OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("打开手机 WiFi 设置") }
            Text(if (selectedAp) "选择 OpenMic-xxxx（无密码），遇到“无互联网”请选择保持连接。" else "手机也需连接同一路由器，录音豆联网成功后会通过蓝牙上报地址。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 20.sp)
            val ip = state.bleStatus?.wifiIp?.takeIf { connected && it.isNotBlank() }
            Text(if (ip == null) "设备地址：尚未获得，请先连接 WiFi" else "${if (ap) "AP" else "局域网"}地址：http://$ip", style = MaterialTheme.typography.bodyMedium)
            if (ip != null) TextButton(onClick = { onFillAddress("http://$ip") }) { Text("一键填入地址") }
        }
    }
}

@Composable
private fun ConnectionPanel(step: String, title: String, detail: String, content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(26.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = CircleShape) { Text(step, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold) }
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
            }
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}
