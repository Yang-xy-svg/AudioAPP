package com.example.audio_app.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.audio_app.data.OpenMicProtocol
import org.json.JSONObject
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Result of the microphone self test the firmware runs once at boot.
 *  UNTESTED means the test had not finished when this status was read, which is
 *  not a fault - a phone that connects quickly would otherwise see FAIL. */
enum class MicState { OK, FAIL, UNTESTED, UNKNOWN;
    companion object {
        fun from(value: String?): MicState = when (value?.uppercase()) {
            "OK" -> OK
            "FAIL" -> FAIL
            "UNTESTED" -> UNTESTED
            else -> UNKNOWN
        }
    }
}

/** What the device says the WiFi radio is doing.
 *
 *  [UNKNOWN] means the firmware predates the field, in which case the only
 *  signal available is whether an address was reported. */
enum class WifiState { OFF, CONNECTING, ON, UNKNOWN;
    companion object {
        fun from(value: String?): WifiState = when (value?.uppercase()) {
            "OFF" -> OFF
            "CONNECTING" -> CONNECTING
            "ON" -> ON
            else -> UNKNOWN
        }
    }
}

data class OpenMicBleStatus(
    val recording: Boolean,
    val sdPresent: Boolean?,
    val sdMounted: Boolean?,
    val batteryMv: Int?,
    val wifiIp: String?,
    val apRunning: Boolean = false,
    val micLeft: MicState = MicState.UNKNOWN,
    val micRight: MicState = MicState.UNKNOWN,
    val charging: Boolean = false,
    val usbPower: Boolean = false,
    val wifiState: WifiState = WifiState.UNKNOWN,
    /** Segment number of the file being written, zero when none is open.
     *  It also goes to zero briefly during a size-limit rollover, which is why
     *  the time and the byte count are reported separately rather than derived
     *  from a single "recording since" timestamp. */
    val recordSeg: Int = 0,
    val recordBytes: Long = 0,
    /** Seconds since the current segment opened. */
    val recordSeconds: Int = 0,
    val recordFile: String? = null,
    val soundDb: Int? = null,
    val vadDb: Int? = null,
) {
    /** Battery percentage for display.
     *
     *  Uses the same 3100..4100 mV span as the firmware's LED bar, so the number
     *  here and the number of lit LEDs always agree. A lithium cell's real
     *  voltage curve is not linear, so this reads high in the middle of the
     *  range; showing the voltage alongside lets the user judge for themselves.
     *  Charging raises the terminal voltage, which inflates the reading further,
     *  hence the separate charging flag rather than trying to correct for it. */
    val batteryPercent: Int?
        get() = batteryMv?.let { mv ->
            ((mv - BAT_EMPTY_MV) * 100 / (BAT_FULL_MV - BAT_EMPTY_MV)).coerceIn(0, 100)
        }

    companion object {
        const val BAT_EMPTY_MV = 3100
        const val BAT_FULL_MV = 4100

        fun parse(json: String): OpenMicBleStatus {
            val obj = JSONObject(json)
            val sd = obj.optString("sdcard", "").uppercase()
            return OpenMicBleStatus(
                recording = obj.optString("record", "OFF").equals("ON", ignoreCase = true),
                sdPresent = when (sd) {
                    "NONE" -> false
                    "MOUNTED", "UNMOUNTED" -> true
                    else -> null
                },
                sdMounted = sd == "MOUNTED",
                batteryMv = obj.optInt("battery_mv", -1).takeIf { it > 0 },
                wifiIp = obj.optString("wifi", "").trim().ifBlank { null },
                apRunning = obj.optInt("ap", 0) != 0,
                // optString's two-arg form takes a non-null fallback, so map a
                // missing field to blank first and treat that as "unknown".
                micLeft = MicState.from(obj.optString("mic_l", "").ifBlank { null }),
                micRight = MicState.from(obj.optString("mic_r", "").ifBlank { null }),
                // Absent in older firmware, which simply means "not reported".
                charging = obj.optInt("charging", 0) != 0,
                usbPower = obj.optInt("usb", 0) != 0,
                // Older firmware has no wifi_state. Fall back to whether an
                // address arrived, which is the best that can be inferred.
                wifiState = WifiState.from(obj.optString("wifi_state", "").ifBlank { null })
                    .let {
                        if (it != WifiState.UNKNOWN) {
                            it
                        } else if (!obj.optString("wifi", "").trim().isBlank()) {
                            WifiState.ON
                        } else {
                            WifiState.UNKNOWN
                        }
                    },
                // Absent in older firmware: the phone then shows only the
                // recording flag, as it did before.
                recordSeg = obj.optInt("record_seg", 0),
                recordBytes = obj.optLong("record_bytes", 0L),
                recordSeconds = obj.optInt("record_sec", 0),
                soundDb = obj.optInt("sound_db", -1).takeIf { it >= 0 },
                vadDb = obj.optInt("vad_db", -1).takeIf { it in 30..100 },
                recordFile = obj.optString("record_file", "").trim().ifBlank { null },
            )
        }
    }
}

interface OpenMicBleListener {
    fun onBleScanResult(name: String?, address: String)
    fun onBleConnected()
    fun onBleDisconnected()
    fun onBleStatus(status: OpenMicBleStatus)
    fun onBleError(message: String)

    /** Something the user should act on that does not mean the link is down.
     *
     *  Kept separate from onBleError, which marks the connection as lost: a
     *  failed notification subscription or a refused command leaves a working
     *  link, and reporting it as a disconnect would strand the UI. */
    fun onBleNotice(message: String)

    /** Outcome of a written control command. success is only reported once the
     *  ATT write has been acknowledged, or refused, by the device - a true
     *  return from writeCharacteristic() alone only means "queued". */
    fun onBleCommandResult(command: String, success: Boolean, reason: String?)
}

class OpenMicBleClient(
    private val context: Context,
    private val listener: OpenMicBleListener,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter = manager.adapter
    private val scanner = adapter?.bluetoothLeScanner
    @Volatile private var gatt: BluetoothGatt? = null
    private var service: android.bluetooth.BluetoothGattService? = null
    private var statusCharacteristic: BluetoothGattCharacteristic? = null
    private var wifiIpCharacteristic: BluetoothGattCharacteristic? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var timeCharacteristic: BluetoothGattCharacteristic? = null
    private var fileCharacteristic: BluetoothGattCharacteristic? = null
    private val fileMutex = Mutex()
    @Volatile private var fileReply: CompletableDeferred<ByteArray>? = null
    private var fileSequence = 0
    private var indexedFileProtocol = false
    private var queuedControls = 0
    val supportsFileTransfer: Boolean get() = fileCharacteristic != null
    val deviceAddress: String? get() = gatt?.device?.address
    private var isScanning = false
    @Volatile private var lastStatus: OpenMicBleStatus? = null
    private var discoveryStarted = false
    @Volatile private var statusSyncInProgress = false
    private var subscriptionAttempt = 0
    private var lastStatusAt = 0L
    private var lastPeerReplyAt = 0L
    private var statusReadPending = false
    /** Command awaiting its ATT write acknowledgement, so the result reported
     *  from onCharacteristicWrite can name the command that was sent. */
    @Volatile private var pendingCommand: String? = null
    private var commandGeneration = 0
    private val handler = Handler(Looper.getMainLooper())
    private val discoverFallback = Runnable { discoverServices() }
    private val statusOperationTimeout = Runnable {
        Log.w(TAG, "Status operation timed out; reconnecting")
        closeGatt()
        listener.onBleDisconnected()
    }
    private val statusMaintenance = object : Runnable {
        override fun run() {
            val link = gatt ?: return
            val silenceMs = SystemClock.elapsedRealtime() - lastPeerReplyAt
            if (silenceMs >= PEER_SILENCE_TIMEOUT_MS) {
                Log.w(TAG, "Recorder did not reply for ${silenceMs}ms; reconnecting")
                closeGatt()
                listener.onBleDisconnected()
                return
            }
            refreshStatusIfIdle(link)
            handler.postDelayed(this, STATUS_CHECK_MS)
        }
    }
    private val scanTimeout = Runnable {
        if (isScanning) {
            stopScan()
            listener.onBleError("没有找到录音豆：请确认录音豆已开机、没有进入自动关机，并且手机蓝牙已打开")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!isScanning) return
            val record = result.scanRecord
            // device.name needs BLUETOOTH_CONNECT; the advertised name does not.
            val advertisedName = record?.deviceName
                ?: runCatching { result.device.name }.getOrNull()
            val serviceUuids = record?.serviceUuids?.map { it.uuid }
            // The firmware advertises 录音豆-<suffix> now. OpenMic is kept so a
            // recorder that has not been reflashed is still found, and the
            // service UUID is checked first because a name can be anything.
            val isOpenMic = serviceUuids?.contains(SERVICE_UUID) == true ||
                advertisedName?.startsWith("录音豆") == true ||
                advertisedName?.startsWith("OpenMic", ignoreCase = true) == true
            if (!isOpenMic) return
            stopScan()
            listener.onBleScanResult(advertisedName, result.device.address)
        }

        override fun onScanFailed(errorCode: Int) {
            if (!isScanning) return
            isScanning = false
            handler.removeCallbacks(scanTimeout)
            listener.onBleError("蓝牙扫描失败（$errorCode）")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post { handleConnectionStateChange(gatt, status, newState) }
        }

        private fun handleConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@OpenMicBleClient.gatt) return
            Log.d(TAG, "connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                discoveryStarted = false
                notePeerReply()
                handler.removeCallbacks(statusMaintenance)
                handler.postDelayed(statusMaintenance, STATUS_CHECK_MS)
                // Android keeps the default ATT MTU of 23 until asked, which
                // caps reads and notifications at 20 bytes. The status JSON is
                // around 90 bytes, so it would arrive truncated.
                val requested = runCatching { gatt.requestMtu(REQUESTED_MTU) }.getOrDefault(false)
                Log.d(TAG, "requestMtu($REQUESTED_MTU)=$requested")
                // Do not stall if the peripheral ignores the request.
                handler.removeCallbacks(discoverFallback)
                handler.postDelayed(discoverFallback, MTU_TIMEOUT_MS)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // A write still awaiting acknowledgement will never get one now.
                pendingCommand?.let { pending ->
                    pendingCommand = null
                    listener.onBleCommandResult(pending, false, "连接已断开")
                }
                closeGatt()
                listener.onBleDisconnected()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "mtu=$mtu status=$status")
            handler.post {
                if (gatt !== this@OpenMicBleClient.gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) notePeerReply()
                discoverServices()
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            Log.d(TAG, "descriptor ${descriptor.uuid} status=$status")
            if (descriptor.uuid != CLIENT_CHARACTERISTIC_CONFIGURATION ||
                descriptor.characteristic.uuid != STATUS_CHARACTERISTIC
            ) return
            handler.post {
                if (gatt !== this@OpenMicBleClient.gatt || !statusSyncInProgress) return@post
                handler.removeCallbacks(statusOperationTimeout)
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    notePeerReply()
                    readInitialStatus(gatt)
                } else retryStatusSubscription(gatt)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post { handleServicesDiscovered(gatt, status) }
        }

        private fun handleServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@OpenMicBleClient.gatt) return
            Log.d(TAG, "services discovered status=$status")
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onBleError("读取蓝牙服务失败（$status）")
                    return
                }
                notePeerReply()
                val found = gatt.getService(SERVICE_UUID)
                if (found == null) {
                    listener.onBleError("设备不是录音豆")
                    gatt.disconnect()
                    return
                }
                service = found
                statusCharacteristic = found.getCharacteristic(STATUS_CHARACTERISTIC)
                wifiIpCharacteristic = found.getCharacteristic(WIFI_IP_CHARACTERISTIC)
                commandCharacteristic = found.getCharacteristic(COMMAND_CHARACTERISTIC)
                timeCharacteristic = found.getCharacteristic(TIME_CHARACTERISTIC)
                fileCharacteristic = found.getCharacteristic(FILE_CHARACTERISTIC)
                Log.d(
                    TAG,
                    "chars status=${statusCharacteristic != null} ip=${wifiIpCharacteristic != null} " +
                        "cmd=${commandCharacteristic != null} time=${timeCharacteristic != null}",
                )

                // Reserve the ATT channel before the connection listener queues the clock write.
                statusSyncInProgress = true
                handler.post {
                    if (gatt !== this@OpenMicBleClient.gatt) return@post
                    subscriptionAttempt = 0
                    subscribeStatus(gatt)
                }
                listener.onBleConnected()
            } catch (error: Exception) {
                fail("读取蓝牙服务失败", error)
            }
        }

        @Deprecated("Used on Android 12 and older")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            onCharacteristicRead(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (gatt !== this@OpenMicBleClient.gatt) return
            if (characteristic.uuid == FILE_CHARACTERISTIC) {
                val reply = fileReply ?: return
                handler.post {
                    if (gatt !== this@OpenMicBleClient.gatt || fileReply !== reply) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        notePeerReply()
                        reply.complete(value)
                    } else reply.completeExceptionally(IOException("蓝牙读取失败（$status）"))
                }
                return
            }
            handler.post {
                if (gatt !== this@OpenMicBleClient.gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    notePeerReply()
                    handleCharacteristic(characteristic, value)
                }
                if (characteristic.uuid == STATUS_CHARACTERISTIC) {
                    handler.removeCallbacks(statusOperationTimeout)
                    statusReadPending = false
                    finishStatusSync()
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            // The characteristic object does not carry the new value here.
            handler.post {
                if (gatt === this@OpenMicBleClient.gatt) handleCharacteristic(characteristic, value)
            }
        }

        @Deprecated("Used on Android 12 and older")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onCharacteristicChanged(gatt, characteristic, characteristic.value ?: return)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (gatt !== this@OpenMicBleClient.gatt) return
            if (characteristic.uuid == FILE_CHARACTERISTIC) {
                val reply = fileReply ?: return
                handler.post {
                    if (gatt !== this@OpenMicBleClient.gatt || fileReply !== reply) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        reply.completeExceptionally(FileWriteException(status))
                        return@post
                    }
                    notePeerReply()
                    if (!gatt.readCharacteristic(characteristic)) {
                        reply.completeExceptionally(IOException("蓝牙读取未就绪"))
                    }
                }
                return
            }
            if (characteristic.uuid == COMMAND_CHARACTERISTIC) {
                handler.post { handleCommandWrite(gatt, status) }
            }
        }

        private fun handleCommandWrite(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@OpenMicBleClient.gatt) return
            val command = pendingCommand ?: return
            pendingCommand = null
            if (status == BluetoothGatt.GATT_SUCCESS) {
                notePeerReply()
                // Allow the firmware loop to apply a recording command before checking it.
                if (command == "REC_ON" || command == "REC_OFF") {
                    handler.postDelayed({
                        if (lastStatus?.recording != (command == "REC_ON")) {
                            refreshStatusIfIdle(gatt, force = true)
                        }
                    }, RECORD_STATUS_READ_DELAY_MS)
                }
                listener.onBleCommandResult(command, true, null)
            } else {
                // A firmware that does not know the command answers with an ATT
                // error (0x13), which arrives here as a non-success status.
                listener.onBleCommandResult(command, false, "录音卡拒绝了指令（$status）")
            }
        }
    }

    val isSupported: Boolean
        get() = adapter != null

    fun startScan() {
        if (!isSupported) {
            listener.onBleError("设备不支持蓝牙")
            return
        }
        if (adapter?.isEnabled != true) {
            listener.onBleError("请先打开手机蓝牙")
            return
        }
        if (isScanning) return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        isScanning = true
        try {
            // Scan without a platform filter and match in code. Some phones only
            // expose the service UUID once the advertisement also carries a name,
            // and a name match makes the device easy to recognise either way.
            scanner?.startScan(null, settings, scanCallback)
            handler.removeCallbacks(scanTimeout)
            handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
        } catch (error: SecurityException) {
            isScanning = false
            listener.onBleError("没有蓝牙扫描权限")
        }
    }

    fun stopScan() {
        if (isScanning) {
            isScanning = false
            handler.removeCallbacks(scanTimeout)
            runCatching { scanner?.stopScan(scanCallback) }
        }
    }

    fun connect(address: String) {
        val device = adapter?.getRemoteDevice(address) ?: return
        runCatching {
            gatt = device.connectGatt(context, false, gattCallback)
        }.onFailure {
            listener.onBleError("无法连接蓝牙设备")
        }
    }

    fun requestWifiOn() = writeCommand("WIFI_ON")

    fun requestWifiOff() = writeCommand("WIFI_OFF")

    fun setVadDb(db: Int) = writeCommand("VAD_DB:$db")
    fun requestRecordOn() = writeCommand("REC_ON")

    fun requestPowerOff() = writeCommand("POWER_OFF")

    fun requestRecordOff() = writeCommand("REC_OFF")

    /** Ask the device to start its own configuration hotspot.
     *
     *  The firmware starts this access point on its own only when joining a
     *  network fails, which never happens while the radio is deliberately off.
     *  This is the way to reach its web interface when the radio is down. */
    fun requestAccessPointOn() = writeCommand("AP_ON")

    fun requestAccessPointOff() = writeCommand("AP_OFF")

    /** Hand the device a network to join, as "WIFI_SET:<ssid>,<password>".
     *
     *  Carried over the command channel rather than the web page because the
     *  whole point is to configure a device that is not on a network yet. An
     *  empty password is passed through: open networks exist. */
    fun sendWifiCredentials(ssid: String, password: String) {
        writeCommand("WIFI_SET:${ssid},${password}")
    }

    /** Send the phone's clock to the device, as Unix seconds UTC.
     *
     *  The phone's time is normally network synchronised, and unlike NTP it is
     *  available with no WiFi, which is why this fixes the recording file names
     *  even when the device never joins a network. The device applies it with
     *  settimeofday() and still formats names using its own time zone, so this
     *  corrects the clock but not the zone.
     *
     *  Sent over the command characteristic rather than the dedicated time one
     *  that the firmware also exposes: Android caches a device's GATT table, so
     *  a phone that connected before that characteristic existed never sees it
     *  and the clock would never be set. The command characteristic exists in
     *  every build, so this path always works.
     *
     *  Silent on failure by design: a clock that could not be set is not worth
     *  an error dialog, and the next connection retries it. */
    fun sendTime() {
        if (gatt == null || commandCharacteristic == null) return
        writeCommand("TIME:${System.currentTimeMillis() / 1000L}")
    }

    /** Write one control command.
     *
     *  Every failure path reports through onBleCommandResult, because a button
     *  that does nothing and says nothing cannot be diagnosed: the fault could
     *  be a missing characteristic, a refused write, an unknown command, or a
     *  status notification that never arrived, and those need different fixes.
     *
     *  The final verdict comes from onCharacteristicWrite: this call only queues
     *  the write, and a true return does not mean the device accepted it. */
    private fun writeCommand(command: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { writeCommand(command) }
            return
        }
        // Controls have priority over the next file packet. Never overlap ATT operations.
        if (statusSyncInProgress || statusReadPending || fileReply != null || pendingCommand != null) {
            val expectedLink = gatt
            queuedControls++
            handler.postDelayed({
                queuedControls--
                if (gatt === expectedLink && gatt != null) writeCommand(command)
                else listener.onBleCommandResult(command, false, "蓝牙连接已改变，请重试")
            }, 40)
            return
        }
        val characteristic = commandCharacteristic
        if (characteristic == null) {
            listener.onBleCommandResult(command, false, "蓝牙指令通道尚未就绪")
            return
        }
        if (gatt == null) {
            listener.onBleCommandResult(command, false, "蓝牙未连接")
            return
        }
        pendingCommand = command
        val generation = ++commandGeneration
        characteristic.value = command.toByteArray(Charsets.UTF_8)
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val queued = runCatching { gatt?.writeCharacteristic(characteristic) ?: false }
            .getOrElse { error ->
                pendingCommand = null
                listener.onBleCommandResult(command, false, "发送失败：${error.message ?: "未知错误"}")
                return
            }
        if (!queued) {
            pendingCommand = null
            listener.onBleCommandResult(command, false, "发送失败")
        } else {
            handler.postDelayed({
                if (commandGeneration == generation && pendingCommand == command) {
                    pendingCommand = null
                    listener.onBleCommandResult(command, false, "蓝牙指令超时，正在重新连接")
                    closeGatt()
                    listener.onBleDisconnected()
                }
            }, 5000)
        }
    }

    internal suspend fun withFastFileConnection(transfer: suspend () -> Unit) {
        val link = gatt ?: throw IOException("请先连接蓝牙")
        val highPriority = runCatching {
            link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (adapter?.isLe2MPhySupported == true) {
                    val phys = BluetoothDevice.PHY_LE_1M_MASK or BluetoothDevice.PHY_LE_2M_MASK
                    link.setPreferredPhy(phys, phys, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
            }
        }
        try {
            transfer()
        } finally {
            if (highPriority && gatt === link) runCatching {
                link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            }
        }
    }

    internal suspend fun selectFile(index: Long, cursor: String): IndexedFileSelection =
        fileTransaction { link, characteristic ->
            if (!indexedFileProtocol) {
                try {
                    val packet = namedFileRequest(link, characteristic, 1, 0, cursor)
                    if (packet.status == 1) return@fileTransaction IndexedFileSelection.End
                    val name = packet.data.toString(Charsets.US_ASCII)
                    if (!OpenMicProtocol.isValidFileName(name) ||
                        name <= cursor || packet.total < 44) throw IOException("蓝牙文件列表无效")
                    return@fileTransaction IndexedFileSelection.File(BleRemoteFile(name, packet.total))
                } catch (error: FileWriteException) {
                    // Recorder firmware rejects the named protocol's request length.
                    if (index != 0L || error.status != BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH) throw error
                    indexedFileProtocol = true
                }
            }
            val bytes = exchangeFileRequest(link, characteristic, RecorderFileProtocol.request(1, index))
            RecorderFileProtocol.parseSelection(bytes, index)
        }

    internal suspend fun readFileChunk(recording: BleRemoteFile, offset: Long): ByteArray =
        fileTransaction { link, characteristic ->
            if (recording.directoryIndex != null) {
                val bytes = exchangeFileRequest(link, characteristic, RecorderFileProtocol.request(2, offset))
                RecorderFileProtocol.parseChunk(bytes)
            } else {
                val packet = namedFileRequest(link, characteristic, 2, offset, recording.name)
                if (packet.status != 0 || packet.offset != offset || packet.total != recording.size) {
                    throw IOException("录音文件已变化，请重新同步")
                }
                packet.data
            }
        }

    private suspend fun namedFileRequest(
        link: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        operation: Int,
        offset: Long,
        name: String,
    ): BleFilePacket {
        val id = (++fileSequence and 65535)
        var request: ByteArray? = BleFileProtocol.request(operation, id, offset, name)
        while (true) {
            val packet = BleFileProtocol.parse(exchangeFileRequest(link, characteristic, request), id)
            if (packet.status != 6) return packet
            request = null
            delay(20)
        }
    }

    private suspend fun exchangeFileRequest(
        link: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        request: ByteArray?,
    ): ByteArray {
        val reply = CompletableDeferred<ByteArray>()
        fileReply = reply
        val queued = when {
            request == null -> link.readCharacteristic(characteristic)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                link.writeCharacteristic(characteristic, request, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            else -> {
                characteristic.value = request
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                link.writeCharacteristic(characteristic)
            }
        }
        if (!queued) throw IOException("蓝牙通道忙，请重试")
        return reply.await()
    }

    /** Drain an in-flight GATT exchange when sync pauses so its callbacks cannot
     *  satisfy a later request. Close only the stalled connection on timeout. */
    private suspend fun <T> fileTransaction(
        operation: suspend (BluetoothGatt, BluetoothGattCharacteristic) -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        fileMutex.withLock {
            val link = gatt ?: throw IOException("请先连接蓝牙")
            // A continuous download can occupy the radio during every timer tick.
            // Give an overdue status read its turn before starting another chunk.
            refreshStatusIfIdle(link)
            val ready = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                while (statusSyncInProgress || statusReadPending || pendingCommand != null || queuedControls > 0) delay(40)
                true
            }
            if (ready != true) throw IOException("蓝牙控制通道忙，稍后重试")
            if (gatt !== link) throw IOException("蓝牙连接已改变，请重试")
            if (lastStatus?.recording != false || lastStatus?.recordSeg != 0) throw RecorderBusyException()
            if (lastStatus?.sdMounted == false) throw IOException("SD 卡尚未挂载")
            val characteristic = fileCharacteristic ?: throw IOException("请更新录音豆固件以支持蓝牙文件同步")
            ensureActive()
            withContext(NonCancellable) {
                try {
                    withTimeout(15_000) { operation(link, characteristic) }
                } catch (error: RecorderBusyException) {
                    // The recorder can reject FFF5 before FFF1 has reported the
                    // hardware button press. Read the full status as soon as ATT is free.
                    fileReply = null
                    refreshStatusIfIdle(link, force = true)
                    throw error
                } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                    if (gatt === link) {
                        closeGatt()
                        listener.onBleDisconnected()
                    }
                    throw IOException("蓝牙传输超时，重连后继续", error)
                } finally {
                    fileReply = null
                }
            }
        }
    }

    private class FileWriteException(val status: Int) : IOException("蓝牙文件请求失败（$status）")

    fun disconnect() {
        stopScan()
        closeGatt()
    }

    private fun subscribeStatus(link: BluetoothGatt) {
        val characteristic = statusCharacteristic
        val descriptor = characteristic?.getDescriptor(CLIENT_CHARACTERISTIC_CONFIGURATION)
        if (characteristic == null || descriptor == null || !runCatching {
                link.setCharacteristicNotification(characteristic, true)
            }.getOrDefault(false)
        ) {
            readInitialStatus(link)
            return
        }
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val queued = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                link.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                link.writeDescriptor(descriptor)
            }
        }.getOrDefault(false)
        if (queued) armStatusTimeout()
        else retryStatusSubscription(link)
    }

    private fun retryStatusSubscription(link: BluetoothGatt) {
        if (++subscriptionAttempt >= SUBSCRIBE_MAX_RETRIES) {
            Log.w(TAG, "Status subscription unavailable; reading status instead")
            readInitialStatus(link)
            return
        }
        handler.postDelayed({
            if (link === gatt && statusSyncInProgress) subscribeStatus(link)
        }, SUBSCRIBE_RETRY_MS)
    }

    private fun readInitialStatus(link: BluetoothGatt) {
        if (!requestStatusRead(link)) finishStatusSync()
    }

    private fun finishStatusSync() {
        statusSyncInProgress = false
    }

    private fun notePeerReply() {
        lastPeerReplyAt = SystemClock.elapsedRealtime()
    }

    private fun refreshStatusIfIdle(link: BluetoothGatt?, force: Boolean = false) {
        if (link == null || link !== gatt || statusSyncInProgress || statusReadPending ||
            pendingCommand != null || queuedControls > 0 || fileReply != null
        ) return
        if (force || SystemClock.elapsedRealtime() - lastStatusAt >= STATUS_STALE_MS) {
            requestStatusRead(link)
        }
    }

    private fun requestStatusRead(link: BluetoothGatt): Boolean {
        val characteristic = statusCharacteristic ?: return false
        val queued = runCatching { link.readCharacteristic(characteristic) }.getOrDefault(false)
        if (queued) {
            statusReadPending = true
            armStatusTimeout()
        }
        return queued
    }

    private fun armStatusTimeout() {
        handler.removeCallbacks(statusOperationTimeout)
        handler.postDelayed(statusOperationTimeout, STATUS_OPERATION_TIMEOUT_MS)
    }

    private fun handleCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray?) {
        val text = value?.toString(Charsets.UTF_8) ?: return
        Log.d(TAG, "${characteristic.uuid} <- ${value.size} bytes: $text")
        when (characteristic.uuid) {
            STATUS_CHARACTERISTIC -> runCatching {
                OpenMicBleStatus.parse(text)
            }.onSuccess { status ->
                notePeerReply()
                lastStatusAt = lastPeerReplyAt
                lastStatus = status
                listener.onBleStatus(status)
            }.onFailure {
                Log.w(TAG, "Status payload could not be parsed; waiting for a fresh value", it)
            }
            // FFF2 carries a bare IPv4 address, not JSON. Merge it into the last
            // status instead of parsing it as a status document.
            WIFI_IP_CHARACTERISTIC -> {
                notePeerReply()
                val ip = text.trim().ifBlank { null }
                val status = lastStatus?.copy(wifiIp = ip)
                    ?: OpenMicBleStatus(false, null, null, null, ip)
                lastStatus = status
                listener.onBleStatus(status)
            }
        }
    }

    private fun discoverServices() {
        if (discoveryStarted) return
        val gatt = gatt ?: return
        discoveryStarted = true
        handler.removeCallbacks(discoverFallback)
        runCatching { gatt.discoverServices() }
            .onFailure { fail("服务发现启动失败", it) }
    }

    /** Exceptions must never escape a BluetoothGattCallback; they kill the
     *  callback thread and drop the link with no trace in the UI. */
    private fun fail(message: String, error: Throwable) {
        Log.e(TAG, "$message: ${error.message}", error)
        listener.onBleError("$message（${error.message ?: error.javaClass.simpleName}）")
    }

    private fun closeGatt() {
        val link = gatt
        gatt = null
        // This handler only queues work for the active scan and GATT session.
        handler.removeCallbacksAndMessages(null)
        statusSyncInProgress = false
        statusReadPending = false
        lastStatusAt = 0L
        lastPeerReplyAt = 0L
        fileReply?.completeExceptionally(IOException("蓝牙已断开，重连后继续同步"))
        fileReply = null
        fileCharacteristic = null
        indexedFileProtocol = false
        pendingCommand = null
        queuedControls = 0
        if (link != null) {
            runCatching { link.disconnect() }.onFailure { Log.w(TAG, "GATT disconnect failed", it) }
            runCatching { link.close() }.onFailure { Log.w(TAG, "GATT close failed", it) }
        }
        service = null
        statusCharacteristic = null
        wifiIpCharacteristic = null
        commandCharacteristic = null
        timeCharacteristic = null
        lastStatus = null
        discoveryStarted = false
    }

    private companion object {
        const val TAG = "OpenMicBle"
        const val SCAN_TIMEOUT_MS = 12_000L
        const val REQUESTED_MTU = 517
        const val MTU_TIMEOUT_MS = 1_500L
        /** Spacing between subscription attempts while the stack is busy. */
        const val SUBSCRIBE_RETRY_MS = 250L
        const val SUBSCRIBE_MAX_RETRIES = 4
        const val STATUS_CHECK_MS = 1_000L
        const val STATUS_STALE_MS = 2_000L
        const val PEER_SILENCE_TIMEOUT_MS = 8_000L
        const val RECORD_STATUS_READ_DELAY_MS = 150L
        const val STATUS_OPERATION_TIMEOUT_MS = 5_000L
        val SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        val STATUS_CHARACTERISTIC: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
        val WIFI_IP_CHARACTERISTIC: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        val COMMAND_CHARACTERISTIC: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
        val FILE_CHARACTERISTIC: UUID = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb")
        val TIME_CHARACTERISTIC: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        val CLIENT_CHARACTERISTIC_CONFIGURATION: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
