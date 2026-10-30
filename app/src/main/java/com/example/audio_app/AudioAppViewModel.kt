package com.example.audio_app

import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio_app.data.DownloadState
import com.example.audio_app.data.OpenMicProtocol
import com.example.audio_app.data.OpenMicRepository
import com.example.audio_app.data.Recording
import com.example.audio_app.ble.OpenMicBleClient
import com.example.audio_app.ble.OpenMicBleListener
import com.example.audio_app.ble.OpenMicBleStatus
import com.example.audio_app.ble.WifiState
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

data class AudioUiState(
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
    /** Command sent to the device and not yet confirmed by a write
     *  acknowledgement; the buttons are disabled while this is set. */
    val pendingCommand: String? = null,
)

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
    private var bleEnabled = false
    private val pendingDiscoveryCandidates = ArrayDeque<String>()
    private val probedDiscoveryCandidates = mutableSetOf<String>()
    private var bleDevice: String? = null
    /* Set when credentials were handed over. The recorder restarts on that
     * change, so the radio has to be asked for again once it comes back;
     * without this the user saves a network and then sees an idle recorder. */
    private var wifiEnableAfterReconnect = false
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
            }

            override fun onBleDisconnected() {
                _state.update {
                    it.copy(
                        bleState = BleLinkState.DISCONNECTED,
                        bleStatus = null,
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
                    viewModelScope.launch {
                        delay(BLE_RESCAN_DELAY_MS)
                        if (bleEnabled && _state.value.bleState != BleLinkState.CONNECTED) {
                            bleClient.startScan()
                            _state.update { it.copy(bleState = BleLinkState.SCANNING) }
                        }
                    }
                }
            }

            override fun onBleStatus(status: OpenMicBleStatus) {
                _state.update { it.copy(bleStatus = status) }
                if (wifiEnableAfterReconnect && !status.recording &&
                    status.wifiState == WifiState.OFF
                ) {
                    wifiEnableAfterReconnect = false
                    setWifiEnabled(true)
                }
                if (autoQueryOnWifi && !status.wifiIp.isNullOrBlank()) {
                    autoQueryOnWifi = false
                    connect("http://${status.wifiIp}")
                }
            }

            override fun onBleError(message: String) {
                _state.update {
                    it.copy(
                        bleState = BleLinkState.DISCONNECTED,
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
                // Deliberately not routed through onBleError: a refused command
                // does not mean the link dropped, and marking it disconnected
                // here would tear down a working connection.
                _state.update {
                    if (success) {
                        it.copy(
                            pendingCommand = null,
                            error = null,
                            notice = "指令已发送，等待录音卡确认…",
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
        if (initialAddress.isNotBlank()) {
            connect(initialAddress)
        }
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
        preferences.edit().putString(KEY_ADDRESS, baseUrl).apply()
        _state.update {
            it.copy(
                address = baseUrl,
                isLoading = true,
                error = null,
                notice = null,
            )
        }
        viewModelScope.launch {
            loadRecordings(baseUrl)
        }
    }

    fun querySdCard() {
        // Recording turns WiFi off on the device, so an HTTP attempt now would
        // only sit there until the connect timeout expires. Say so instead.
        if (_state.value.bleStatus?.recording == true) {
            _state.update {
                it.copy(
                    error = null,
                    notice = "录音卡正在录音，录音期间 WiFi 已关闭。请先停止录音，再查询 SD 卡。",
                )
            }
            return
        }
        if (_state.value.bleState == BleLinkState.CONNECTED) {
            val ip = _state.value.bleStatus?.wifiIp
            if (!ip.isNullOrBlank()) {
                connect("http://$ip")
                return
            }
            autoQueryOnWifi = true
            // Distinguish "radio off" from "radio up but no address yet": only
            // the first one needs a WIFI_ON. Asking again while the device is
            // already connecting would restart the association.
            if (_state.value.bleStatus?.wifiState == WifiState.CONNECTING) {
                _state.update {
                    it.copy(
                        error = null,
                        notice = "录音卡正在连接 Wi-Fi，稍后自动查询…",
                    )
                }
                return
            }
            bleClient.requestWifiOn()
            _state.update {
                it.copy(
                    error = null,
                    notice = "已通过蓝牙请求打开 Wi-Fi，等待录音卡上线后自动查询…",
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
        if (ssid.length > 32) {
            _state.update { it.copy(error = "WiFi 名称超过 32 个字符", notice = null) }
            return
        }
        if (password.length > 63) {
            _state.update { it.copy(error = "WiFi 密码超过 63 个字符", notice = null) }
            return
        }
        _state.update { it.copy(pendingCommand = "WIFI_SET", error = null, notice = null) }
        wifiEnableAfterReconnect = true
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
        _state.update {
            it.copy(
                pendingCommand = if (enabled) "WIFI_ON" else "WIFI_OFF",
                error = null,
                notice = if (enabled) {
                    "已通过蓝牙请求打开 WiFi，等待录音卡上线…"
                } else {
                    "已通过蓝牙请求关闭 WiFi…"
                },
            )
        }
        if (enabled) bleClient.requestWifiOn() else bleClient.requestWifiOff()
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
        bleEnabled = false
        autoQueryOnWifi = false
        bleClient.disconnect()
        _state.update {
            it.copy(
                bleState = BleLinkState.IDLE,
                bleDeviceName = null,
                bleStatus = null,
                pendingCommand = null,
                notice = "蓝牙待机连接已停止",
            )
        }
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

    fun deleteCached(recording: Recording) {
        playback.pauseIfPlaying(recording.name)
        if (repository.deleteCached(recording.name)) {
            val cached = repository.cachedRecordings()
            _state.update {
                it.copy(
                    cachedNames = cached.mapTo(mutableSetOf()) { item -> item.name },
                    recordings = if (it.connectedAddress == null) cached else it.recordings,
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
        bleClient.disconnect()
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
        if (downloadJobs[recording.name]?.isActive == true) return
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
        var lastReported = 0L
        downloadJobs[recording.name] = viewModelScope.launch {
            try {
                repository.download(baseUrl, recording) { received, total ->
                    if (received - lastReported >= PROGRESS_STEP_BYTES || received == total) {
                        lastReported = received
                        _state.update {
                            it.copy(
                                transfers = it.transfers + (
                                    recording.name to DownloadState(received, total)
                                    ),
                            )
                        }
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
        const val PROGRESS_STEP_BYTES = 256L * 1024
        const val BLE_RESCAN_DELAY_MS = 2_000L
    }
}
