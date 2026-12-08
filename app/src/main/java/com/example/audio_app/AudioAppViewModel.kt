package com.example.audio_app

import android.app.Application
import android.bluetooth.BluetoothManager
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio_app.data.DownloadProgress
import com.example.audio_app.data.DownloadState
import com.example.audio_app.data.OpenMicProtocol
import com.example.audio_app.data.OpenMicRepository
import com.example.audio_app.data.Recording
import com.example.audio_app.ble.OpenMicBleClient
import com.example.audio_app.ble.OpenMicBleListener
import com.example.audio_app.ble.OpenMicBleStatus
import com.example.audio_app.ble.WifiState
import com.example.audio_app.ble.BleDownloadQueue
import com.example.audio_app.ble.BleRemoteFile
import com.example.audio_app.ble.RecorderBusyException
import com.example.audio_app.data.formatByteCount
import com.example.audio_app.discovery.DeviceDiscovery
import com.example.audio_app.playback.AudioPlaybackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

data class AudioUiState(
    val useAccessPoint: Boolean = true,
    val wifiTransfer: Boolean = false,
    val downloadsPaused: Boolean = false,
    val bleSyncMessage: String = "连接蓝牙后，空闲时自动同步录音到手机",
    val bleFilesLoaded: Boolean = false,
    val priorityBleName: String? = null,
    val address: String = "",
    val connectedAddress: String? = null,
    val recordings: List<Recording> = emptyList(),
    val cachedNames: Set<String> = emptySet(),
    val transfers: Map<String, DownloadState> = emptyMap(),
    val isLoading: Boolean = false,
    val isDiscovering: Boolean = false,
    val usingCachedLibrary: Boolean = false,
    val playingName: String? = null,
    val isPlaying: Boolean = false,
    /** Playback position and length of the file named by playingName, in
     *  milliseconds. Zero length means the file is not prepared yet. */
    val playbackPositionMs: Int = 0,
    val playbackDurationMs: Int = 0,
    val error: String? = null,
    val notice: String? = null,
    val bleSupported: Boolean = true,
    val bleState: BleLinkState = BleLinkState.IDLE,
    val bleDeviceName: String? = null,
    val bleStatus: OpenMicBleStatus? = null,
    val recordingStartedAtMs: Long? = null,
    /** Command sent to the device and not yet confirmed by a write
     *  acknowledgement; the buttons are disabled while this is set. */
    val pendingCommand: String? = null,
)

internal object RecordingTimer {
    fun updateStart(
        previousStartMs: Long?,
        recording: Boolean,
        reportedSeconds: Int,
        nowMs: Long,
    ): Long? {
        if (!recording) return null
        val reportedStartMs = nowMs - reportedSeconds.coerceAtLeast(0) * 1_000L
        // The device reports whole seconds for one segment. Preserve the session
        // estimate when a delayed sample or segment rollover reports fewer seconds.
        return minOf(previousStartMs ?: reportedStartMs, reportedStartMs)
    }

    fun elapsedMs(startMs: Long?, nowMs: Long): Long =
        startMs?.let { (nowMs - it).coerceAtLeast(0) } ?: 0

    fun format(elapsedMs: Long): String {
        val seconds = elapsedMs / 1_000
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
}

enum class BleLinkState {
    IDLE,
    SCANNING,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
}

class AudioAppViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = OpenMicRepository(application)
    private val preferences = application.getSharedPreferences(PREFERENCES_NAME, 0)
    private val discovery = DeviceDiscovery(application)
    private val downloadJobs = mutableMapOf<String, Job>()
    private var discoveryProbeInProgress = false
    private var discoveryJob: Job? = null
    private var autoQueryOnWifi = false
    private var apWaitJob: Job? = null
    private var bleSyncJob: Job? = null
    private var bleRescanJob: Job? = null
    private var wifiQueryJob: Job? = null
    @Volatile private var wifiDrainJob: Job? = null
    private var bleRecorderAddress: String? = null
    private val manualBleRequests = mutableSetOf<String>()
    private var playAfterBle: String? = null
    private var bleEnabled = false
    private val pendingDiscoveryCandidates = ArrayDeque<String>()
    private val probedDiscoveryCandidates = mutableSetOf<String>()
    private var bleDevice: String? = null
    private val bleHardwareSupported =
        application.getSystemService(BluetoothManager::class.java)?.adapter != null
    private lateinit var bleClient: OpenMicBleClient

    private val playback = AudioPlaybackController(
        context = application,
        onStateChanged = { name, playing ->
            _state.update { it.copy(playingName = name, isPlaying = playing) }
        },
        onProgress = { name, position, duration ->
            _state.update {
                if (name != null && name == it.playingName) {
                    it.copy(playbackPositionMs = position, playbackDurationMs = duration)
                } else {
                    // Progress for a file that is no longer loaded: drop it
                    // rather than leaving a stale slider behind.
                    it.copy(playbackPositionMs = 0, playbackDurationMs = 0)
                }
            }
        },
        onError = { message ->
            _state.update { it.copy(error = message) }
        },
    )

    private val initialAddress = preferences.getString(KEY_ADDRESS, "").orEmpty()
    private val _state = MutableStateFlow(
        AudioUiState(
            address = initialAddress,
            recordings = repository.cachedRecordings(),
            cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { it.name },
            usingCachedLibrary = initialAddress.isBlank(),
            bleSupported = bleHardwareSupported,
        ),
    )
    val state: StateFlow<AudioUiState> = _state.asStateFlow()

    init {
        bleClient = OpenMicBleClient(
            context = application,
            listener = object : OpenMicBleListener {
            override fun onBleScanResult(name: String?, address: String) {
                if (!bleEnabled) return
                bleDevice = name ?: address
                _state.update {
                    it.copy(
                        bleState = BleLinkState.CONNECTING,
                        bleDeviceName = bleDevice,
                        error = null,
                        notice = "正在通过蓝牙连接录音卡…",
                    )
                }
                bleClient.connect(address)
            }

            override fun onBleConnected() {
                if (!bleEnabled) return
                _state.update {
                    it.copy(
                        bleState = BleLinkState.CONNECTED,
                        error = null,
                        notice = "蓝牙待机连接已建立",
                    )
                }
                // Set the device clock on every connection: recording file names
                // are built from it, and the device has no other reliable time
                // source when it is away from WiFi.
                bleClient.sendTime()
                bleClient.deviceAddress?.let { address ->
                    if (address != bleRecorderAddress) {
                        clearBleDownloadRequests()
                        bleRecorderAddress = address
                    }
                    repository.selectBleDevice(address)
                }
                _state.update { it.copy(bleFilesLoaded = false, recordings = repository.cachedRecordings(), cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { file -> file.name }) }
                startBleSync()
            }

            override fun onBleDisconnected() {
                if (!bleEnabled) return
                bleSyncJob?.cancel()
                bleRescanJob?.cancel()
                _state.update {
                    it.copy(
                        bleState = BleLinkState.DISCONNECTED,
                        bleStatus = null,
                        recordingStartedAtMs = null,
                        bleSyncMessage = "蓝牙已断开，重连后继续同步",
                        // A command whose write was still in flight will never be
                        // acknowledged now, and every command button is disabled
                        // while one is pending. Clearing it here is what stops the
                        // controls staying grey after the link comes back.
                        pendingCommand = null,
                        error = null,
                        notice = "蓝牙连接已断开，正在重新查找…",
                    )
                }
                if (bleEnabled) {
                    bleRescanJob = viewModelScope.launch {
                        delay(BLE_RESCAN_DELAY_MS)
                        if (bleEnabled && _state.value.bleState == BleLinkState.DISCONNECTED) {
                            _state.update { it.copy(bleState = BleLinkState.SCANNING) }
                            bleClient.startScan()
                        }
                    }
                }
            }

            override fun onBleStatus(status: OpenMicBleStatus) {
                if (!bleEnabled || _state.value.bleState != BleLinkState.CONNECTED) return
                val wasIdle = _state.value.bleStatus?.let {
                    it.sdMounted == true && !it.recording && it.recordSeg == 0
                } == true
                val becameIdle = !wasIdle && status.sdMounted == true && !status.recording && status.recordSeg == 0
                val now = SystemClock.elapsedRealtime()
                _state.update {
                    it.copy(
                        bleStatus = status,
                        recordingStartedAtMs = RecordingTimer.updateStart(
                            it.recordingStartedAtMs, status.recording, status.recordSeconds, now,
                        ),
                    )
                }
                if (becameIdle && !_state.value.wifiTransfer) {
                    bleRefreshRequested = true
                    if (bleSyncJob?.isActive != true) startBleSync()
                }
                if (autoQueryOnWifi && status.apRunning == _state.value.useAccessPoint && !status.wifiIp.isNullOrBlank() && !status.recording && status.recordSeg == 0) {
                    autoQueryOnWifi = false
                    if (status.apRunning) waitForApNetwork() else connect("http://${status.wifiIp}")
                }
            }

            override fun onBleError(message: String) {
                _state.update {
                    it.copy(
                        bleState = BleLinkState.DISCONNECTED,
                        recordingStartedAtMs = null,
                        error = message,
                        notice = null,
                    )
                }
            }

            override fun onBleNotice(message: String) {
                // Shown without touching bleState: the link is still up, and
                // marking it disconnected would stop the app from using it.
                _state.update { it.copy(error = message, notice = null) }
            }

            override fun onBleCommandResult(command: String, success: Boolean, reason: String?) {
                // The clock sync travels over the command channel to work around
                // Android caching the GATT table, but it is not something the
                // user asked for: reporting it would put "waiting for the
                // recorder to confirm" on screen every time the app connects.
                if (command.startsWith("TIME:")) return
                if (command == "POWER_OFF" && success) {
                    if (_state.value.pendingCommand == command) finishPowerOff()
                    return
                }
                // Deliberately not routed through onBleError: a refused command
                // does not mean the link dropped, and marking it disconnected
                // here would tear down a working connection.
                _state.update {
                    if (success) {
                        it.copy(
                            pendingCommand = null,
                            error = null,
                            notice = if (command.startsWith("WIFI_SET:")) {
                                "WiFi 设置已发送；需要联网时请点击“连接 WiFi”。"
                            } else {
                                "指令已发送，等待录音卡确认…"
                            },
                        )
                    } else {
                        it.copy(
                            pendingCommand = null,
                            error = reason ?: "指令发送失败",
                            notice = null,
                        )
                    }
                }
            }
            },
        )
    }

    fun toggleDownloadPause() {
        _state.update { it.copy(downloadsPaused = !it.downloadsPaused) }
        bleRefreshRequested = true
    }

    fun selectTransfer(wifi: Boolean) {
        if (_state.value.wifiTransfer == wifi) return
        _state.update { it.copy(wifiTransfer = wifi, error = null, notice = if (wifi)
            "蓝牙文件同步已暂停，请连接 WiFi 后下载；蓝牙仍可控制录音" else "正在切回蓝牙自动同步") }
        autoQueryOnWifi = false
        apWaitJob?.cancel()
        clearBleDownloadRequests()
        if (!wifi) {
            val pendingDownloads = downloadJobs.values.toList()
            pendingDownloads.forEach { it.cancel() }
            wifiDrainJob?.cancel()
            wifiDrainJob = viewModelScope.launch { pendingDownloads.forEach { it.join() } }
            bleRefreshRequested = true
            if (_state.value.bleState == BleLinkState.CONNECTED && bleSyncJob?.isActive != true) startBleSync()
        }
    }

    private fun clearBleDownloadRequests() {
        manualBleRequests.clear()
        playAfterBle = null
        _state.update { it.copy(priorityBleName = null) }
    }

    fun downloadAllWifi() {
        if (!_state.value.wifiTransfer || _state.value.connectedAddress == null) {
            _state.update { it.copy(error = "请先连接 WiFi 并刷新文件列表") }
            return
        }
        _state.value.recordings
            .filterNot { repository.isCached(it.name) }
            .sortedWith(compareBy(OpenMicProtocol.newestRecordingFirst) { it.name })
            .forEach { downloadFile(it, false) }
    }

    fun updateAddress(value: String) {
        _state.update { it.copy(address = value, error = null, notice = null) }
    }

    fun connect(input: String = _state.value.address) {
        val baseUrl = runCatching { OpenMicProtocol.normalizeBaseUrl(input) }
            .getOrElse { error ->
                _state.update { it.copy(error = error.message ?: "地址格式不正确") }
                return
            }
        selectTransfer(true)
        preferences.edit().putString(KEY_ADDRESS, baseUrl).apply()
        _state.update {
            it.copy(
                address = baseUrl,
                isLoading = true,
                error = null,
                notice = null,
            )
        }
        wifiQueryJob?.cancel()
        wifiQueryJob = viewModelScope.launch {
            loadRecordings(baseUrl)
        }
    }

    fun querySdCard() {
        // Recording turns WiFi off on the device, so an HTTP attempt now would
        // only sit there until the connect timeout expires. Say so instead.
        if (_state.value.bleStatus?.recording == true || (_state.value.bleStatus?.recordSeg ?: 0) != 0) {
            _state.update {
                it.copy(
                    error = null,
                    notice = "正在录音或保存录音文件，请等待停止并保存完成后查询。",
                )
            }
            return
        }
        if (!_state.value.wifiTransfer && _state.value.bleState == BleLinkState.CONNECTED && bleClient.supportsFileTransfer) {
            if (bleSyncJob?.isActive != true) startBleSync()
            bleRefreshRequested = true
            _state.update { it.copy(notice = "正在通过蓝牙刷新并同步录音", error = null) }
            return
        }
        if (_state.value.bleState == BleLinkState.CONNECTED) {
            if (!_state.value.useAccessPoint) {
                val status = _state.value.bleStatus
                if (status?.apRunning == false && !status.wifiIp.isNullOrBlank()) connect("http://${status.wifiIp}")
                else setWifiEnabled(true)
                return
            }
            if (_state.value.bleStatus?.apRunning == true) {
                autoQueryOnWifi = false
                waitForApNetwork()
                return
            }
            autoQueryOnWifi = true
            // Distinguish "radio off" from "radio up but no address yet": only
            // the first one needs a WIFI_ON. Asking again while the device is
            // already connecting would restart the association.
            if (_state.value.pendingCommand == "AP_ON") {
                _state.update {
                    it.copy(
                        error = null,
                        notice = "录音卡正在连接 Wi-Fi，稍后自动查询…",
                    )
                }
                return
            }
            bleClient.requestAccessPointOn()
            _state.update {
                it.copy(
                    error = null,
                    notice = "正在开启录音卡热点，请在手机 WiFi 设置中连接 OpenMic 热点…",
                )
            }
            return
        }
        val address = _state.value.connectedAddress ?: _state.value.address
        connect(address)
    }

    /** Ask the device to start recording over BLE.
     *
     *  Same effect as a short button press; the device stops WiFi while
     *  recording, so the WiFi side of this app is unavailable until recording
     *  stops. The button state is never set optimistically - it follows the
     *  recording flag the device reports back. */
    fun setVadDb(db: Int) {
        if (db !in 30..100 || _state.value.bleStatus?.vadDb == null || _state.value.pendingCommand != null) return
        _state.update { it.copy(pendingCommand = "VAD_DB:$db", error = null) }
        bleClient.setVadDb(db)
    }

    fun startRecording() {
        if (_state.value.bleState != BleLinkState.CONNECTED) {
            _state.update { it.copy(error = "请先连接录音卡的蓝牙", notice = null) }
            return
        }
        if (_state.value.bleStatus?.recording == true) return
        if (_state.value.pendingCommand != null) return
        _state.update { it.copy(pendingCommand = "REC_ON", error = null, notice = null) }
        bleClient.requestRecordOn()
    }

    /** Hand the device a network to join.
     *
     *  The credentials go over BLE so this works on a device that is not on any
     *  network yet, which is the whole reason the radio can default to off. */
    fun sendWifiCredentials(ssid: String, password: String) {
        if (_state.value.bleState != BleLinkState.CONNECTED) {
            _state.update { it.copy(error = "请先连接录音卡的蓝牙", notice = null) }
            return
        }
        if (ssid.isBlank()) {
            _state.update { it.copy(error = "WiFi 名称不能为空", notice = null) }
            return
        }
        if (ssid.toByteArray(Charsets.UTF_8).size > 32) {
            _state.update { it.copy(error = "WiFi 名称超过 32 字节（中文通常占 3 字节）", notice = null) }
            return
        }
        if (',' in ssid || '\u0000' in ssid || '\u0000' in password) {
            _state.update { it.copy(error = "WiFi 名称不能含英文逗号，名称和密码不能含空字符", notice = null) }
            return
        }
        if (password.toByteArray(Charsets.UTF_8).size > 63) {
            _state.update { it.copy(error = "WiFi 密码超过 63 字节", notice = null) }
            return
        }
        if (_state.value.pendingCommand != null) return
        _state.update { it.copy(pendingCommand = "WIFI_SET", error = null, notice = null) }
        bleClient.sendWifiCredentials(ssid, password)
    }

    /** Turn the recorder's radio on or off over BLE.
     *
     *  The radio is off by default, so this is the only way to bring it up on a
     *  device that has nowhere to join yet. Nothing is assumed here about the
     *  outcome: the label and the address come from the status the device
     *  reports back, never from the request that was sent. */
    fun setWifiEnabled(enabled: Boolean) {
        if (_state.value.bleState != BleLinkState.CONNECTED) {
            _state.update { it.copy(error = "请先连接录音卡的蓝牙", notice = null) }
            return
        }
        // Recording closes the radio by design; asking for it back now would be
        // undone by the recorder's own rule the moment it starts.
        if (enabled && _state.value.bleStatus?.recording == true) {
            _state.update {
                it.copy(error = null, notice = "录音期间 WiFi 已关闭，请先停止录音再打开。")
            }
            return
        }
        if (_state.value.pendingCommand != null) return
        val ap = _state.value.useAccessPoint
        _state.update {
            it.copy(
                pendingCommand = if (ap) { if (enabled) "AP_ON" else "AP_OFF" } else { if (enabled) "WIFI_ON" else "WIFI_OFF" },
                error = null,
                notice = if (enabled) {
                    if (ap) "正在开启录音卡热点，请连接 OpenMic 热点…" else "正在连接路由器，获得地址后自动查询…"
                } else {
                    "正在断开 WiFi…"
                },
            )
        }
        if (enabled) {
            autoQueryOnWifi = true
            if (ap) bleClient.requestAccessPointOn() else bleClient.requestWifiOn()
        } else {
            autoQueryOnWifi = false
            apWaitJob?.cancel()
            if (ap) bleClient.requestAccessPointOff() else bleClient.requestWifiOff()
        }
    }

    private fun waitForApNetwork() {
        if (apWaitJob?.isActive == true) return
        apWaitJob = viewModelScope.launch {
            _state.update { it.copy(notice = "请在手机 WiFi 设置中连接 OpenMic 热点，选择保持连接；连接后自动查询", error = null) }
            repeat(60) {
                val status = _state.value.bleStatus
                if (status?.recording == true || status?.apRunning != true) return@launch
                if (repository.isApNetworkConnected()) {
                    connect("http://192.168.4.1")
                    return@launch
                }
                delay(1000)
            }
            _state.update { it.copy(notice = "尚未连接录音卡热点。连接后请再点查询 SD 卡") }
        }
    }

    fun selectNetworkMode(ap: Boolean) {
        autoQueryOnWifi = false
        apWaitJob?.cancel()
        _state.update { it.copy(useAccessPoint = ap, connectedAddress = null, notice = "模式已选择，请点击连接按钮应用", error = null) }
    }

    fun powerOff() {
        val state = _state.value
        if (state.bleState != BleLinkState.CONNECTED || state.pendingCommand != null) return
        _state.update { it.copy(pendingCommand = "POWER_OFF", error = null, notice = null) }
        bleClient.requestPowerOff()
    }

    fun stopRecording() {
        if (_state.value.bleState != BleLinkState.CONNECTED) {
            _state.update { it.copy(error = "请先连接录音卡的蓝牙", notice = null) }
            return
        }
        if (_state.value.bleStatus?.recording == false) return
        if (_state.value.pendingCommand != null) return
        _state.update { it.copy(pendingCommand = "REC_OFF", error = null, notice = null) }
        bleClient.requestRecordOff()
    }

    fun startBle() {
        if (!bleClient.isSupported) {
            _state.update {
                it.copy(
                    bleSupported = false,
                    error = "当前手机不支持蓝牙",
                )
            }
            return
        }
        bleRescanJob?.cancel()
        bleEnabled = true
        autoQueryOnWifi = false
        _state.update {
            it.copy(
                bleState = BleLinkState.SCANNING,
                error = null,
                notice = "正在查找录音卡的蓝牙广播…",
            )
        }
        bleClient.startScan()
    }

    fun stopBle() {
        closeBleSession()
        _state.update {
            it.copy(
                bleState = BleLinkState.IDLE,
                bleDeviceName = null,
                bleStatus = null,
                recordingStartedAtMs = null,
                pendingCommand = null,
                notice = "蓝牙待机连接已停止",
            )
        }
    }

    private fun finishPowerOff() {
        closeBleSession()
        wifiQueryJob?.cancel()
        downloadJobs.values.toList().forEach { it.cancel() }
        discovery.stop()
        discoveryJob?.cancel()
        discoveryProbeInProgress = false
        pendingDiscoveryCandidates.clear()
        val cached = repository.cachedRecordings()
        _state.update {
            it.copy(
                bleState = BleLinkState.DISCONNECTED,
                bleDeviceName = null,
                bleStatus = null,
                recordingStartedAtMs = null,
                pendingCommand = null,
                bleFilesLoaded = false,
                bleSyncMessage = "录音豆离线，重新连接后继续同步",
                connectedAddress = null,
                isLoading = false,
                isDiscovering = false,
                usingCachedLibrary = true,
                recordings = cached,
                cachedNames = cached.mapTo(mutableSetOf()) { recording -> recording.name },
                transfers = emptyMap(),
                error = null,
                notice = "录音豆正在关机",
            )
        }
    }

    private fun closeBleSession() {
        bleEnabled = false
        autoQueryOnWifi = false
        bleRescanJob?.cancel()
        bleSyncJob?.cancel()
        apWaitJob?.cancel()
        clearBleDownloadRequests()
        bleClient.disconnect()
    }

    fun blePermissionDenied() {
        _state.update {
            it.copy(error = "需要蓝牙权限才能使用待机连接")
        }
    }

    fun discoverDevice() {
        if (_state.value.isDiscovering) {
            discovery.stop()
            discoveryJob?.cancel()
            discoveryJob = null
            discoveryProbeInProgress = false
            pendingDiscoveryCandidates.clear()
            _state.update {
                it.copy(isDiscovering = false, notice = "已停止查找")
            }
            return
        }
        discoveryProbeInProgress = false
        pendingDiscoveryCandidates.clear()
        probedDiscoveryCandidates.clear()
        _state.update {
            it.copy(
                isDiscovering = true,
                isLoading = false,
                error = null,
                notice = "正在局域网中查找 HTTP 设备…",
            )
        }
        discovery.start(
            onCandidate = { candidate ->
                probeDiscoveredDevice(candidate)
            },
            onFinished = {
                if (_state.value.isDiscovering) {
                    discoveryJob?.cancel()
                    discoveryJob = null
                    discoveryProbeInProgress = false
                    pendingDiscoveryCandidates.clear()
                    _state.update {
                        it.copy(
                            isDiscovering = false,
                            notice = "没有自动发现录音卡，请手动输入它的 IP 或 .local 地址",
                        )
                    }
                }
            },
        )
    }

    fun download(recording: Recording) {
        downloadFile(recording, playWhenDone = false)
    }

    fun downloadAndPlay(recording: Recording) {
        if (repository.isCached(recording.name)) {
            togglePlayback(recording)
        } else {
            downloadFile(recording, playWhenDone = true)
        }
    }

    fun togglePlayback(recording: Recording) {
        if (!repository.isCached(recording.name)) {
            downloadAndPlay(recording)
            return
        }
        if (_state.value.playingName == recording.name) {
            playback.toggle()
        } else {
            playback.play(repository.fileFor(recording.name), recording.name)
        }
    }

    /** Move the playback position of one recording to a fraction of its length.
     *
     *  Ignored unless that recording is the one loaded in the player: the slider
     *  only appears on that card, but a stale drag can still arrive while a
     *  different file starts. */
    fun seekPlayback(recording: Recording, fraction: Float) {
        if (_state.value.playingName != recording.name) return
        playback.seekTo(fraction)
    }

    fun recordingExportPath(recording: Recording): String? {
        if (repository.isCached(recording.name)) return repository.fileFor(recording.name).absolutePath
        _state.update { it.copy(error = "找不到手机中的录音，请先下载", notice = null) }
        return null
    }

    fun exportRecording(sourcePath: String, target: Uri) {
        viewModelScope.launch {
            try {
                repository.exportRecording(sourcePath, target)
                _state.update { it.copy(notice = "WAV 文件已导出到所选位置", error = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: "无法导出录音", notice = null) }
            }
        }
    }

    fun deleteCached(recording: Recording) {
        playback.pauseIfPlaying(recording.name)
        if (repository.deleteCached(recording.name)) {
            val cached = repository.cachedRecordings()
            _state.update {
                it.copy(
                    cachedNames = cached.mapTo(mutableSetOf()) { item -> item.name },
                    recordings = if (it.connectedAddress != null ||
                        (it.bleState == BleLinkState.CONNECTED && it.bleFilesLoaded)) it.recordings else cached,
                    error = null,
                    notice = "已删除本机保存的录音，录音卡上的原文件没有删除",
                )
            }
        } else {
            _state.update { it.copy(error = "无法删除本地录音") }
        }
    }

    fun isCached(name: String): Boolean = repository.isCached(name)

    fun clearFeedback() {
        _state.update { it.copy(error = null, notice = null) }
    }

    override fun onCleared() {
        discovery.stop()
        discoveryJob?.cancel()
        closeBleSession()
        playback.release()
        super.onCleared()
    }

    private suspend fun loadRecordings(baseUrl: String) {
        try {
            val recordings = repository.fetchRecordings(baseUrl)
            val cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { it.name }
            _state.update {
                it.copy(
                    address = baseUrl,
                    connectedAddress = baseUrl,
                    recordings = recordings,
                    cachedNames = cachedNames,
                    isLoading = false,
                    isDiscovering = false,
                    usingCachedLibrary = false,
                    error = null,
                    notice = if (recordings.isEmpty()) {
                        "SD 卡查询完成，当前没有 WAV 录音"
                    } else {
                        "SD 卡查询完成，找到 ${recordings.size} 条录音"
                    },
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val cached = repository.cachedRecordings()
            _state.update {
                it.copy(
                    address = baseUrl,
                    connectedAddress = null,
                    recordings = cached,
                    cachedNames = cached.mapTo(mutableSetOf()) { item -> item.name },
                    isLoading = false,
                    isDiscovering = false,
                    usingCachedLibrary = true,
                    error = readableNetworkError(error),
                    notice = if (cached.isEmpty()) null else "显示本机已保存的录音",
                )
            }
        }
    }

    private fun probeDiscoveredDevice(candidate: String) {
        if (!_state.value.isDiscovering || !probedDiscoveryCandidates.add(candidate)) return
        pendingDiscoveryCandidates.addLast(candidate)
        probeNextDiscoveredDevice()
    }

    private fun probeNextDiscoveredDevice() {
        if (discoveryProbeInProgress || !_state.value.isDiscovering) return
        val candidate = pendingDiscoveryCandidates.removeFirstOrNull() ?: return
        discoveryProbeInProgress = true
        discoveryJob = viewModelScope.launch {
            try {
                val recordings = runCatching {
                    repository.fetchRecordings(candidate)
                }.getOrNull()
                if (recordings != null && _state.value.isDiscovering) {
                    selectTransfer(true)
                    discovery.stop()
                    val cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { it.name }
                    preferences.edit().putString(KEY_ADDRESS, candidate).apply()
                    _state.update {
                        it.copy(
                            address = candidate,
                            connectedAddress = candidate,
                            recordings = recordings,
                            cachedNames = cachedNames,
                            isLoading = false,
                            isDiscovering = false,
                            usingCachedLibrary = false,
                            error = null,
                            notice = "已自动连接录音卡",
                        )
                    }
                }
            } finally {
                discoveryProbeInProgress = false
                discoveryJob = null
            }
            if (_state.value.isDiscovering) {
                probeNextDiscoveredDevice()
            }
        }
    }

    private fun downloadFile(recording: Recording, playWhenDone: Boolean) {
        if (_state.value.wifiTransfer && (_state.value.bleStatus?.recording == true || (_state.value.bleStatus?.recordSeg ?: 0) != 0)) {
            _state.update { it.copy(error = "请先停止录音并等待保存完成") }
            return
        }
        if (!_state.value.wifiTransfer && _state.value.bleState == BleLinkState.CONNECTED && bleClient.supportsFileTransfer) {
            manualBleRequests.add(recording.name)
            if (playWhenDone) playAfterBle = recording.name
            bleRefreshRequested = true
            _state.update { it.copy(
                priorityBleName = if (playWhenDone) recording.name else it.priorityBleName,
                notice = if (playWhenDone) "已优先安排，下载完成后播放" else "已加入蓝牙同步队列",
                error = null,
            ) }
            if (bleSyncJob?.isActive != true) startBleSync()
            return
        }
        if (downloadJobs.containsKey(recording.name)) return
        val baseUrl = _state.value.connectedAddress
        if (baseUrl == null) {
            _state.update {
                it.copy(error = "请先连接录音卡，再下载新录音")
            }
            return
        }

        _state.update {
            it.copy(
                transfers = it.transfers + (recording.name to DownloadState(0, -1)),
                error = null,
                notice = "正在下载 ${OpenMicProtocol.displayName(recording.name)}",
            )
        }
        val progress = DownloadProgress()
        downloadJobs[recording.name] = viewModelScope.launch {
            try {
                repository.download(baseUrl, recording, isPaused = { _state.value.downloadsPaused }, canContinue = {
                    _state.value.let {
                        it.wifiTransfer && it.connectedAddress == baseUrl &&
                            it.bleStatus?.recording != true && (it.bleStatus?.recordSeg ?: 0) == 0
                    }
                }) { received, total ->
                    progress.sample(received, total, SystemClock.elapsedRealtime())?.let { sample ->
                        _state.update { it.copy(transfers = it.transfers + (recording.name to sample)) }
                    }
                }
                val cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { it.name }
                _state.update {
                    it.copy(
                        cachedNames = cachedNames,
                        transfers = it.transfers - recording.name,
                        notice = "已保存到手机",
                        error = null,
                    )
                }
                if (playWhenDone) {
                    playback.play(repository.fileFor(recording.name), recording.name)
                }
            } catch (error: CancellationException) {
                _state.update { it.copy(transfers = it.transfers - recording.name) }
                throw error
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        transfers = it.transfers - recording.name,
                        error = readableNetworkError(error),
                    )
                }
            } finally {
                downloadJobs.remove(recording.name)
            }
        }
    }

    @Volatile private var bleRefreshRequested = false

    private fun bleIdle(): Boolean = _state.value.let {
        !it.wifiTransfer && wifiDrainJob?.isActive != true && it.bleState == BleLinkState.CONNECTED && it.bleStatus?.recording == false &&
            it.bleStatus?.recordSeg == 0 && it.pendingCommand == null
    }

    private fun startBleSync() {
        bleSyncJob?.cancel()
        bleSyncJob = viewModelScope.launch {
            delay(3200) // Allow discovery, clock sync and status subscription to complete.
            if (!bleClient.supportsFileTransfer) {
                _state.update { it.copy(bleSyncMessage = "当前固件不支持蓝牙文件同步，请更新固件；仍可使用 WiFi") }
                return@launch
            }
            while (_state.value.bleState == BleLinkState.CONNECTED) {
                if (_state.value.wifiTransfer) {
                    delay(500)
                    continue
                }
                if (!bleIdle()) {
                    _state.update { it.copy(bleSyncMessage = "录音或保存中 · 空闲后自动继续同步") }
                    delay(1000)
                    continue
                }
                try {
                    bleRefreshRequested = false
                    _state.update { it.copy(bleSyncMessage = "正在通过蓝牙读取 SD 卡…") }
                    val files = repository.fetchBleRecordings(bleClient, ::bleIdle)
                    if (!bleIdle()) throw RecorderBusyException()
                    val names = files.mapTo(mutableSetOf()) { it.name }
                    manualBleRequests.retainAll(names)
                    val queue = BleDownloadQueue(files)
                    _state.update { it.copy(
                        recordings = files.map { file -> Recording(file.name, formatByteCount(file.size)) },
                        cachedNames = repository.cachedRecordings().mapTo(mutableSetOf()) { file -> file.name },
                        usingCachedLibrary = false,
                        bleFilesLoaded = true,
                        priorityBleName = it.priorityBleName?.takeIf(manualBleRequests::contains),
                    ) }
                    val failed = mutableSetOf<String>()
                    var lastError: String? = null
                    fun nextFile() = if (_state.value.downloadsPaused) null else queue.next(_state.value.priorityBleName) {
                        it.name !in failed && (it.name in manualBleRequests || repository.needsBleDownload(it))
                    }
                    val first = nextFile()
                    if (first != null) bleClient.withFastFileConnection {
                        var file: BleRemoteFile? = first
                        while (file != null) {
                            if (!bleIdle()) throw RecorderBusyException()
                            try {
                                syncBleFile(file, queue)
                            } catch (_: BleDownloadPreempted) {
                                // Keep the partial file and immediately select the priority item.
                            } catch (error: RecorderBusyException) {
                                throw error
                            } catch (error: IOException) {
                                if (!bleIdle()) throw error
                                val name = file.name
                                failed.add(name)

                                _state.update { it.copy(priorityBleName = it.priorityBleName?.takeUnless { p -> p == name }) }
                                lastError = "$name · ${error.message}"
                            }
                            file = nextFile()
                        }
                    }
                    if (!_state.value.downloadsPaused) _state.update { it.copy(bleSyncMessage = lastError?.let { message -> "部分文件稍后重试 · $message" } ?: "蓝牙同步完成 · 录音已保存到手机") }
                    // Wake promptly after a recording or a manual refresh; idle polling
                    // also picks up files written before this phone connected.
                    var waited = 0
                    while (waited < 30 && bleIdle() && !bleRefreshRequested && (manualBleRequests.all { it in failed } || _state.value.downloadsPaused)) {
                        delay(1000)
                        waited++
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: RecorderBusyException) {
                    _state.update { it.copy(bleSyncMessage = "录音优先 · 空闲后从上次位置继续") }
                    delay(1000)
                } catch (error: Throwable) {
                    _state.update { it.copy(bleSyncMessage = "${error.message ?: "蓝牙同步失败"} · 稍后重试") }
                    delay(10_000)
                }
            }
        }
    }

    private suspend fun syncBleFile(file: BleRemoteFile, queue: BleDownloadQueue) {
        _state.update { it.copy(bleSyncMessage = "正准备读取 · ${OpenMicProtocol.displayName(file.name)}") }
        val progress = DownloadProgress()
        try {
            repository.downloadBle(bleClient, file, canContinue = {
                val idle = bleIdle()
                if (_state.value.downloadsPaused) throw BleDownloadPreempted()
                if (idle && queue.shouldYield(file.name, _state.value.priorityBleName)) throw BleDownloadPreempted()
                idle
            }) { received, total ->
                progress.sample(received, total, SystemClock.elapsedRealtime())?.let { sample ->
                    val label = OpenMicProtocol.displayName(file.name)
                    val message = if (sample.bytesPerSecond > 0) {
                        "$label · 已接收 ${formatByteCount(received)} / ${formatByteCount(total)}"
                    } else {
                        "$label · 已保存 ${formatByteCount(received)} / ${formatByteCount(total)}"
                    }
                    _state.update { it.copy(bleSyncMessage = message, transfers = it.transfers + (file.name to sample)) }
                }
            }
            manualBleRequests.remove(file.name)
            _state.update {
                it.copy(
                    cachedNames = it.cachedNames + file.name,
                    priorityBleName = it.priorityBleName?.takeUnless { name -> name == file.name },
                )
            }
            if (playAfterBle == file.name) {
                playAfterBle = null
                playback.play(repository.fileFor(file.name), file.name)
            }
        } finally {
            if (downloadJobs[file.name]?.isActive != true) {
                _state.update { it.copy(transfers = it.transfers - file.name) }
            }
        }
    }

    private class BleDownloadPreempted : Exception()

    private fun readableNetworkError(error: Throwable): String {
        return when (error) {
            is UnknownHostException -> "找不到录音卡，请确认地址正确且手机与录音卡在同一 Wi-Fi"
            is ConnectException -> "无法连接录音卡，请检查设备是否开机以及 Wi-Fi 是否已开启"
            is SocketTimeoutException -> "连接超时，录音卡可能正在录音或网络信号较弱"
            is SecurityException -> "系统阻止了局域网访问，请检查应用的网络权限"
            is IOException -> error.message?.takeIf { it.isNotBlank() } ?: "网络传输失败"
            else -> error.message?.takeIf { it.isNotBlank() } ?: "操作失败"
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "openmic"
        const val KEY_ADDRESS = "device_address"
        const val BLE_RESCAN_DELAY_MS = 2_000L
    }
}
