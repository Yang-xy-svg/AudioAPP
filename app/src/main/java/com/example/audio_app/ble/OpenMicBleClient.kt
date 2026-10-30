package com.example.audio_app.ble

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
import android.util.Log
import org.json.JSONObject
import java.util.UUID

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
    private var gatt: BluetoothGatt? = null
    private var service: android.bluetooth.BluetoothGattService? = null
    private var statusCharacteristic: BluetoothGattCharacteristic? = null
    private var wifiIpCharacteristic: BluetoothGattCharacteristic? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var timeCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private var lastStatus: OpenMicBleStatus? = null
    private var discoveryStarted = false
    /** Guards the single retry of a rejected subscription descriptor write. */
    private var descriptorRetried = false
    /** Steps of the post-discovery sync, run one per gap so that only one GATT
     *  operation is ever in flight. */
    private val syncSteps = ArrayDeque<() -> Unit>()
    /** Command awaiting its ATT write acknowledgement, so the result reported
     *  from onCharacteristicWrite can name the command that was sent. */
    private var pendingCommand: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val discoverFallback = Runnable { discoverServices() }
    private val scanTimeout = Runnable {
        if (isScanning) {
            stopScan()
            listener.onBleError("没有找到录音豆：请确认录音豆已开机、没有进入自动关机，并且手机蓝牙已打开")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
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
            isScanning = false
            handler.removeCallbacks(scanTimeout)
            listener.onBleError("蓝牙扫描失败（$errorCode）")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                this@OpenMicBleClient.gatt = gatt
                discoveryStarted = false
                // Android keeps the default ATT MTU of 23 until asked, which
                // caps reads and notifications at 20 bytes. The status JSON is
                // around 90 bytes, so it would arrive truncated.
                val requested = runCatching { gatt.requestMtu(REQUESTED_MTU) }.getOrDefault(false)
                Log.d(TAG, "requestMtu($REQUESTED_MTU)=$requested")
                // Do not stall if the peripheral ignores the request.
                handler.removeCallbacks(discoverFallback)
                syncSteps.clear()
                handler.postDelayed(discoverFallback, MTU_TIMEOUT_MS)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.removeCallbacks(discoverFallback)
                syncSteps.clear()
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
            discoverServices()
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            Log.d(TAG, "descriptor ${descriptor.uuid} status=$status")
            if (descriptor.uuid != CLIENT_CHARACTERISTIC_CONFIGURATION) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // The descriptor write is the only way to make the device send a
                // status, so a rejected one leaves the screen empty. Android
                // serialises GATT operations, so the usual cause is a request that
                // arrived while another was in flight; try once more now that the
                // queue has drained.
                if (!descriptorRetried) {
                    descriptorRetried = true
                    Log.w(TAG, "subscribe rejected ($status), retrying once")
                    val retried = runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)
                    if (!retried) {
                        listener.onBleError(
                            "无法订阅状态通知：请在手机设置里关闭再打开蓝牙，然后重新连接",
                        )
                    }
                    return
                }
                listener.onBleNotice("无法订阅状态通知：请在手机设置里关闭再打开蓝牙，然后重新连接")
                return
            }
            // Nothing to do here: the status is fetched by its own step in
            // beginStatusSync, so the data does not depend on this write.
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            Log.d(TAG, "services discovered status=$status")
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onBleError("读取蓝牙服务失败（$status）")
                    return
                }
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
                Log.d(
                    TAG,
                    "chars status=${statusCharacteristic != null} ip=${wifiIpCharacteristic != null} " +
                        "cmd=${commandCharacteristic != null} time=${timeCharacteristic != null}",
                )

                // Report the link first: the phone is connected whether or not
                // the subscriptions below succeed.
                listener.onBleConnected()
                // Android allows one GATT operation at a time: a second request
                // issued while one is in flight is simply dropped. Subscribing and
                // then reading straight away was doing exactly that, so the
                // subscription descriptor write could be lost and the device never
                // started notifying. The reads now wait for the descriptor write
                // to finish, in onDescriptorWrite below.
                descriptorRetried = false
                beginStatusSync()
            } catch (error: Exception) {
                fail("读取蓝牙服务失败", error)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristic(characteristic, characteristic.value)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            // The characteristic object does not carry the new value here.
            handleCharacteristic(characteristic, value)
        }

        @Deprecated("Used on Android 12 and older")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            handleCharacteristic(characteristic, characteristic.value)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val command = pendingCommand ?: return
            pendingCommand = null
            if (status == BluetoothGatt.GATT_SUCCESS) {
                // The device accepted the write. Note this still does not prove
                // it acted on the command; that shows up in the next status
                // notification, which is what the UI waits for.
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

    fun requestRecordOn() = writeCommand("REC_ON")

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
        writeCommand("WIFI_SET:${ssid.trim()},${password}")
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
        }
    }

    fun disconnect() {
        stopScan()
        closeGatt()
    }

    /** Fetches the status once and tries to enable notifications, one step at a time.
     *
     *  Two things make this delicate. Android allows a single GATT operation at a
     *  time and refuses one issued from inside the discovery callback, so every
     *  request here is posted and spaced out. And the read and the subscription
     *  must not depend on each other: reading is what actually delivers the
     *  numbers, so it has to happen even if the subscription cannot be set up.
     *  That is why the read is its own step and is repeated at the end as a
     *  fallback. */
    private fun beginStatusSync() {
        syncSteps.clear()
        syncSteps.addLast { requestStatusRead() }
        syncSteps.addLast { setNotification(statusCharacteristic, true) }
        syncSteps.addLast { requestStatusRead() }
        runNextSyncStep(SUBSCRIBE_START_DELAY_MS)
    }

    private fun runNextSyncStep(delayMs: Long) {
        val step = syncSteps.removeFirstOrNull() ?: return
        handler.postDelayed(
            {
                if (gatt != null) {
                    step()
                    runNextSyncStep(SUBSCRIBE_STEP_GAP_MS)
                }
            },
            delayMs,
        )
    }

    private fun requestStatusRead() {
        val gatt = gatt ?: return
        val characteristic = statusCharacteristic ?: return
        val ok = runCatching { gatt.readCharacteristic(characteristic) }.getOrDefault(false)
        Log.d(TAG, "read status requested=$ok")
        if (!ok) {
            // Refused because the stack was still busy: try once more shortly.
            handler.postDelayed(
                {
                    val retried = runCatching { gatt.readCharacteristic(characteristic) }
                        .getOrDefault(false)
                    Log.d(TAG, "read status retried=$retried")
                },
                SUBSCRIBE_RETRY_MS,
            )
        }
    }

    /** Enables notifications on one characteristic, retrying while the stack is busy.
     *
     *  writeDescriptor returns false when the request cannot be queued, and in
     *  practice it does so when called straight from the service-discovery
     *  callback: the stack has not finished that operation yet. Since a status
     *  notification is the only way this app learns anything about the device, a
     *  dropped request is retried rather than reported, and the retries are
     *  spaced out so the previous operation can settle.
     *
     *  On Android 13 and later the value-carrying overload is used where it
     *  exists: the deprecated path sets the value on the descriptor first, which
     *  newer versions ignore. */
    private fun setNotification(
        characteristic: BluetoothGattCharacteristic?,
        enabled: Boolean,
        attempt: Int = 0,
    ) {
        val gatt = gatt ?: return
        val characteristic = characteristic ?: return
        runCatching { gatt.setCharacteristicNotification(characteristic, enabled) }
            .onFailure { fail("订阅通知失败", it) }
        val descriptor = characteristic.descriptors
            .firstOrNull { it.uuid == CLIENT_CHARACTERISTIC_CONFIGURATION }
        if (descriptor == null) {
            // Without this descriptor the device has no way to know it should
            // notify, so say so rather than looking connected but dead.
            listener.onBleNotice("设备缺少通知配置，无法接收状态")
            return
        }
        val value = if (enabled) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        }
        val queued: Boolean
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // The value-carrying overload reports a status code rather than a
            // boolean, and SUCCESS is the one that means "accepted".
            queued = try {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } catch (error: Exception) {
                Log.w(TAG, "writeDescriptor threw", error)
                false
            }
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            queued = try {
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            } catch (error: Exception) {
                Log.w(TAG, "writeDescriptor threw", error)
                false
            }
        }
        Log.d(TAG, "subscribe ${characteristic.uuid} = $enabled queued=$queued attempt=$attempt")
        if (queued) return
        if (attempt < SUBSCRIBE_MAX_RETRIES) {
            handler.postDelayed(
                { setNotification(characteristic, enabled, attempt + 1) },
                SUBSCRIBE_RETRY_MS,
            )
            return
        }
        listener.onBleNotice("无法订阅状态通知：请在手机设置里关闭再打开蓝牙，然后重新连接")
    }

    private fun handleCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray?) {
        val text = value?.toString(Charsets.UTF_8) ?: return
        Log.d(TAG, "${characteristic.uuid} <- ${value.size} bytes: $text")
        when (characteristic.uuid) {
            STATUS_CHARACTERISTIC -> runCatching {
                OpenMicBleStatus.parse(text)
            }.onSuccess { status ->
                lastStatus = status
                listener.onBleStatus(status)
            }.onFailure {
                listener.onBleError("蓝牙状态数据无法解析")
            }
            // FFF2 carries a bare IPv4 address, not JSON. Merge it into the last
            // status instead of parsing it as a status document.
            WIFI_IP_CHARACTERISTIC -> {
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
        gatt?.disconnect()
        gatt?.close()
        gatt = null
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
        /** Delay before subscribing, so the discovery operation is fully done. */
        const val SUBSCRIBE_START_DELAY_MS = 150L
        /** Spacing between subscription attempts while the stack is busy. */
        const val SUBSCRIBE_RETRY_MS = 250L
        const val SUBSCRIBE_MAX_RETRIES = 4
        /** Gap between the sync steps; long enough for one GATT operation. */
        const val SUBSCRIBE_STEP_GAP_MS = 300L
        val SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        val STATUS_CHARACTERISTIC: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
        val WIFI_IP_CHARACTERISTIC: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        val COMMAND_CHARACTERISTIC: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
        val TIME_CHARACTERISTIC: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        val CLIENT_CHARACTERISTIC_CONFIGURATION: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
