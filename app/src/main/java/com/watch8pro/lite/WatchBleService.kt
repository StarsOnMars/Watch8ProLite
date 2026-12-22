package com.watch8pro.lite

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.UUID

@SuppressLint("MissingPermission")
class WatchBleService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.watch8pro.lite.CONNECT"
        const val ACTION_DISCONNECT = "com.watch8pro.lite.DISCONNECT"
        const val ACTION_SYNC_ALL = "com.watch8pro.lite.SYNC_ALL"
        const val ACTION_FIND_WATCH = "com.watch8pro.lite.FIND_WATCH"
        const val ACTION_PUSH_WEATHER = "com.watch8pro.lite.PUSH_WEATHER"
        const val ACTION_RAISE_TO_WAKE = "com.watch8pro.lite.RAISE_TO_WAKE"
        const val ACTION_DND = "com.watch8pro.lite.DND"
        const val ACTION_MEASURE_HR = "com.watch8pro.lite.MEASURE_HR"
        const val ACTION_MEASURE_SPO2 = "com.watch8pro.lite.MEASURE_SPO2"
        const val ACTION_MEASURE_BP = "com.watch8pro.lite.MEASURE_BP"
        const val ACTION_SEND_RAW = "com.watch8pro.lite.SEND_RAW"
        const val EXTRA_BYTES = "bytes"
        const val EXTRA_ENABLED = "enabled"

        private val DEVICE_INFO_SERVICE: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val DEVICE_FUNCTION_READ: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")

        val connectionState = MutableStateFlow("Disconnected")
        val batteryLevel = MutableStateFlow<Int?>(null)
        val deviceRid = MutableStateFlow(1)
        val packetLog = MutableStateFlow<List<String>>(emptyList())

        @Volatile
        private var activeInstance: WatchBleService? = null

        fun sendIfConnected(data: ByteArray) {
            activeInstance?.enqueueUartWrite(data)
        }

        fun uploadWatchFace(binData: ByteArray) {
            activeInstance?.startWatchFaceUpload(binData)
        }

        fun log(msg: String) {
            packetLog.value = (packetLog.value + msg).takeLast(60)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var gatt: BluetoothGatt? = null
    private var uartWriteChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null
    private var featureChar: BluetoothGattCharacteristic? = null
    private var otaWriteChar: BluetoothGattCharacteristic? = null
    private var otaNotifyChar: BluetoothGattCharacteristic? = null

    private var currentMtu = 23
    private val writeQueue = ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>()
    private var isWriting = false

    // Multi-chunk incoming 0xDF frame reassembly buffer
    private var rxBuffer: ByteArray? = null
    private var rxPos = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        startForegroundWithNotification("Ready — tap Connect")
    }

    override fun onDestroy() {
        activeInstance = null
        disconnectWatch()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> connectToWatch()
            ACTION_DISCONNECT -> disconnectWatch()
            ACTION_SYNC_ALL -> syncAllSettings()
            ACTION_FIND_WATCH -> enqueueUartWrite(HryFineProtocol.buildFindWatch())
            ACTION_PUSH_WEATHER -> pushWeatherAsync()
            ACTION_RAISE_TO_WAKE -> enqueueUartWrite(
                HryFineProtocol.buildRaiseToWake(intent.getBooleanExtra(EXTRA_ENABLED, true))
            )
            ACTION_DND -> enqueueUartWrite(
                HryFineProtocol.buildDoNotDisturb(intent.getBooleanExtra(EXTRA_ENABLED, false))
            )
            ACTION_MEASURE_HR -> enqueueUartWrite(HryFineProtocol.buildMeasureHeartRate(true))
            ACTION_MEASURE_SPO2 -> enqueueUartWrite(HryFineProtocol.buildMeasureSpO2(true))
            ACTION_MEASURE_BP -> enqueueUartWrite(HryFineProtocol.buildMeasureBloodPressure(true))
            ACTION_SEND_RAW -> intent.getByteArrayExtra(EXTRA_BYTES)?.let { enqueueUartWrite(it) }
        }
        return START_STICKY
    }

    private fun connectToWatch() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val device = adapter?.getRemoteDevice(HryFineProtocol.DEFAULT_MAC) ?: return
        connectionState.value = "Connecting..."
        updateNotification("Connecting to Watch8 Pro...")
        gatt?.close()
        gatt = device.connectGatt(this, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun disconnectWatch() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        uartWriteChar = null
        batteryChar = null
        featureChar = null
        otaWriteChar = null
        otaNotifyChar = null
        writeQueue.clear()
        isWriting = false
        rxBuffer = null
        rxPos = 0
        connectionState.value = "Disconnected"
        updateNotification("Disconnected")
    }

    private fun syncAllSettings() {
        // Request full 18+ byte device features over UART (cmd 0x19)
        enqueueUartWrite(
            byteArrayOf(0xDF.toByte(), 0x00, 0x05, 0xFE.toByte(), 0x19, 0x01, 0x00, 0x00, 0x00)
        )
        enqueueUartWrite(HryFineProtocol.buildTimeSync())
        enqueueUartWrite(HryFineProtocol.buildTimeFormat(use12Hour = true))
        enqueueUartWrite(HryFineProtocol.buildDistanceUnit(useImperial = true))
        enqueueUartWrite(HryFineProtocol.buildTempUnit(useFahrenheit = true))
        enqueueUartWrite(HryFineProtocol.buildRealTimeSteps(true))
        pushWeatherAsync()
    }

    private fun pushWeatherAsync() {
        serviceScope.launch {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc = runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            val lat = loc?.latitude ?: 26.6253
            val lon = loc?.longitude ?: -81.6248

            WeatherFetcher.fetch(lat, lon)?.let { w ->
                enqueueUartWrite(HryFineProtocol.buildWeather(w.city, w.hryCode, w.tempC, w.minC, w.maxC))
                log("SYS: Pushed weather ${w.tempC}°C (${w.minC}..${w.maxC}°C)")
            } ?: log("SYS: Weather fetch failed")
        }
    }

    private fun startWatchFaceUpload(binData: ByteArray) {
        val g = gatt ?: run {
            log("SYS: Not connected")
            return
        }
        val otaW = otaWriteChar ?: run {
            log("SYS: Watch has no 0xFF02 OTA characteristic")
            return
        }
        WatchFaceUploader.prepare(
            binData = binData,
            writeOta = { packet -> enqueueRawWrite(otaW, packet) },
            onFinish = { ok ->
                log(if (ok) "SYS: Watch face installed!" else "SYS: Watch face upload failed")
            }
        )
        g.requestMtu(185)
    }

    @Synchronized
    private fun enqueueUartWrite(data: ByteArray) {
        val ch = uartWriteChar ?: return
        if (gatt == null) return
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + 20, data.size)
            writeQueue.addLast(ch to data.copyOfRange(offset, end))
            offset = end
        }
        if (!isWriting) drainQueue()
    }

    @Synchronized
    private fun enqueueRawWrite(ch: BluetoothGattCharacteristic, packet: ByteArray) {
        if (gatt == null) return
        writeQueue.addLast(ch to packet)
        if (!isWriting) drainQueue()
    }

    @Synchronized
    private fun drainQueue() {
        val g = gatt ?: return
        val next = writeQueue.pollFirst() ?: run {
            isWriting = false
            return
        }
        val (ch, data) = next
        isWriting = true
        if (ch.uuid == HryFineProtocol.UART_WRITE) {
            log("TX: ${data.toHex()}")
        }

        val writeType = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, writeType)
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(HryFineProtocol.CCCD) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    @Synchronized
    private fun handleIncoming(uuid: UUID, chunk: ByteArray) {
        if (uuid == WatchFaceUploader.OTA_NOTIFY) {
            WatchFaceUploader.onOtaNotify(chunk)
            return
        }
        if (uuid == HryFineProtocol.BATTERY_LEVEL && chunk.isNotEmpty()) {
            batteryLevel.value = chunk[0].toInt() and 0xFF
            return
        }
        if (chunk.isEmpty()) return

        // Transport ACK from watch (0xFD) — ignore
        if (rxBuffer == null && chunk[0] == 0xFD.toByte()) {
            log("RX ACK: ${chunk.toHex()}")
            return
        }

        // Start of a new 0xDF frame
        if (rxBuffer == null) {
            if (chunk[0] != 0xDF.toByte() || chunk.size < 4) {
                log("RX: ${chunk.toHex()}")
                return
            }
            val bodyLen = ((chunk[1].toInt() and 0xFF) shl 8) or (chunk[2].toInt() and 0xFF)
            val totalLen = bodyLen + 4
            if (totalLen <= 0 || totalLen > 1024) return
            rxBuffer = ByteArray(totalLen)
            rxPos = 0
        }

        val buf = rxBuffer ?: return
        val copyLen = minOf(chunk.size, buf.size - rxPos)
        chunk.copyInto(buf, destinationOffset = rxPos, startIndex = 0, endIndex = copyLen)
        rxPos += copyLen

        // Wait until all 20-byte chunks arrive
        if (rxPos < buf.size) return

        val fullFrame = buf
        rxBuffer = null
        rxPos = 0

        log("RX FULL: ${fullFrame.toHex()}")
        if (fullFrame.size >= 9 && fullFrame[4] == 0x05.toByte()) {
            HealthParser.parse(fullFrame)
        }
        if (fullFrame.size > 9 && fullFrame[4] == 0x19.toByte()) {
            parseFeatureBytes(fullFrame.copyOfRange(9, fullFrame.size))
        }
        enqueueUartWrite(HryFineProtocol.buildAck())
    }

    private fun parseFeatureBytes(b: ByteArray) {
        log("SYS: Features (${b.size}B): ${b.toHex()}")
        if (b.size < 3 || b[0] != 0xAA.toByte()) return
        var rid = b[2].toInt() and 0x0F
        val shape = if (b.size >= 4) b[3].toInt() and 0x0F else 0
        if (b.size >= 17 && (b[16].toInt() and 0x3F) != 0) {
            rid = (b[16].toInt() and 0x3F) + 15
        }
        val codeFormat = if (b.size >= 18) b[17].toInt() and 0xFF else 0
        deviceRid.value = rid
        log("SYS: rid=$rid | shape=$shape | codeFormat=$codeFormat")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectionState.value = "Connected"
                updateNotification("Connected to Watch8 Pro")
                log("SYS: Connected, discovering services...")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionState.value = "Reconnecting..."
                updateNotification("Watch out of range (auto-reconnecting)")
                uartWriteChar = null
                batteryChar = null
                featureChar = null
                otaWriteChar = null
                otaNotifyChar = null
                writeQueue.clear()
                isWriting = false
                rxBuffer = null
                rxPos = 0
                log("SYS: Disconnected (status=$status)")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return

            val uart = g.getService(HryFineProtocol.UART_SERVICE)
            uartWriteChar = uart?.getCharacteristic(HryFineProtocol.UART_WRITE)
            val uartNotify = uart?.getCharacteristic(HryFineProtocol.UART_NOTIFY)

            batteryChar = g.getService(HryFineProtocol.BATTERY_SERVICE)
                ?.getCharacteristic(HryFineProtocol.BATTERY_LEVEL)
            featureChar = g.getService(DEVICE_INFO_SERVICE)
                ?.getCharacteristic(DEVICE_FUNCTION_READ)

            val otaSvc = g.getService(WatchFaceUploader.OTA_SERVICE)
            otaWriteChar = otaSvc?.getCharacteristic(WatchFaceUploader.OTA_WRITE)
            otaNotifyChar = otaSvc?.getCharacteristic(WatchFaceUploader.OTA_NOTIFY)

            // Step 1: Enable UART notifications
            if (uartNotify == null || !enableNotifications(g, uartNotify)) {
                readFeaturesOrBattery(g)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            currentMtu = mtu
            if (WatchFaceUploader.isUploading.value) {
                val otaN = otaNotifyChar
                if (otaN == null || !enableNotifications(g, otaN)) {
                    WatchFaceUploader.sendStartHandshake(mtu)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (d.characteristic.uuid == WatchFaceUploader.OTA_NOTIFY) {
                WatchFaceUploader.sendStartHandshake(currentMtu)
                return
            }
            // Step 2: Read watch features (for Dial Mall rid) and battery
            readFeaturesOrBattery(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            drainQueue()
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            handleCharacteristicRead(g, c.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            handleCharacteristicRead(g, c.uuid, c.value ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) {
            handleIncoming(c.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            handleIncoming(c.uuid, v)
        }
    }

    private fun handleCharacteristicRead(g: BluetoothGatt, uuid: UUID, value: ByteArray) {
        when (uuid) {
            DEVICE_FUNCTION_READ -> {
                parseFeatureBytes(value)
                readBatteryThenSync(g)
            }
            HryFineProtocol.BATTERY_LEVEL -> {
                if (value.isNotEmpty()) {
                    batteryLevel.value = value[0].toInt() and 0xFF
                    log("SYS: Battery ${batteryLevel.value}%")
                }
                syncAllSettings()
            }
        }
    }

    private fun readFeaturesOrBattery(g: BluetoothGatt) {
        val feat = featureChar
        if (feat != null) {
            g.readCharacteristic(feat)
        } else {
            readBatteryThenSync(g)
        }
    }

    private fun readBatteryThenSync(g: BluetoothGatt) {
        val bat = batteryChar
        if (bat != null) {
            g.readCharacteristic(bat)
        } else {
            syncAllSettings()
        }
    }

    private fun startForegroundWithNotification(text: String) {
        val channelId = "watch8_ble_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Watch8 Pro Connection", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, buildNotification(channelId, text))
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(1, buildNotification("watch8_ble_channel", text))
    }

    private fun buildNotification(channelId: String, text: String): Notification =
        Notification.Builder(this, channelId)
            .setContentTitle("Watch8 Pro Lite")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
}
