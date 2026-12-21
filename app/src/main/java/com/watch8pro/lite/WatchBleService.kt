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

        val connectionState = MutableStateFlow("Disconnected")
        val batteryLevel = MutableStateFlow<Int?>(null)
        val packetLog = MutableStateFlow<List<String>>(emptyList())

        @Volatile
        private var activeInstance: WatchBleService? = null

        fun sendIfConnected(data: ByteArray) {
            activeInstance?.enqueueWrite(data)
        }

        fun log(msg: String) {
            packetLog.value = (packetLog.value + msg).takeLast(60)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var gatt: BluetoothGatt? = null
    private var uartWriteChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null
    private val writeQueue = ArrayDeque<ByteArray>()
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
            ACTION_FIND_WATCH -> enqueueWrite(HryFineProtocol.buildFindWatch())
            ACTION_PUSH_WEATHER -> pushWeatherAsync()
            ACTION_RAISE_TO_WAKE -> enqueueWrite(
                HryFineProtocol.buildRaiseToWake(intent.getBooleanExtra(EXTRA_ENABLED, true))
            )
            ACTION_DND -> enqueueWrite(
                HryFineProtocol.buildDoNotDisturb(intent.getBooleanExtra(EXTRA_ENABLED, false))
            )
            ACTION_MEASURE_HR -> enqueueWrite(HryFineProtocol.buildMeasureHeartRate(true))
            ACTION_MEASURE_SPO2 -> enqueueWrite(HryFineProtocol.buildMeasureSpO2(true))
            ACTION_MEASURE_BP -> enqueueWrite(HryFineProtocol.buildMeasureBloodPressure(true))
            ACTION_SEND_RAW -> intent.getByteArrayExtra(EXTRA_BYTES)?.let { enqueueWrite(it) }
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
        writeQueue.clear()
        isWriting = false
        rxBuffer = null
        rxPos = 0
        connectionState.value = "Disconnected"
        updateNotification("Disconnected")
    }

    private fun syncAllSettings() {
        enqueueWrite(HryFineProtocol.buildTimeSync())
        enqueueWrite(HryFineProtocol.buildTimeFormat(use12Hour = true))
        enqueueWrite(HryFineProtocol.buildDistanceUnit(useImperial = true))
        enqueueWrite(HryFineProtocol.buildTempUnit(useFahrenheit = true))
        enqueueWrite(HryFineProtocol.buildRealTimeSteps(true))
        pushWeatherAsync()
    }

    private fun pushWeatherAsync() {
        serviceScope.launch {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc = runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            val lat = loc?.latitude ?: 26.6253
            val lon = loc?.longitude ?: -81.6248

            WeatherFetcher.fetch(lat, lon)?.let { w ->
                enqueueWrite(HryFineProtocol.buildWeather(w.city, w.hryCode, w.tempC, w.minC, w.maxC))
                log("SYS: Pushed weather ${w.tempC}°C (${w.minC}..${w.maxC}°C)")
            } ?: log("SYS: Weather fetch failed")
        }
    }

    @Synchronized
    private fun enqueueWrite(data: ByteArray) {
        if (gatt == null || uartWriteChar == null) return
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + 20, data.size)
            writeQueue.addLast(data.copyOfRange(offset, end))
            offset = end
        }
        if (!isWriting) drainQueue()
    }

    @Synchronized
    private fun drainQueue() {
        val g = gatt ?: return
        val ch = uartWriteChar ?: return
        val next = writeQueue.pollFirst() ?: run {
            isWriting = false
            return
        }
        isWriting = true
        log("TX: ${next.toHex()}")

        val writeType = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, next, writeType)
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = next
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
        enqueueWrite(HryFineProtocol.buildAck())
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

            // Step 1: Enable UART notifications (battery read runs in onDescriptorWrite)
            if (uartNotify == null || !enableNotifications(g, uartNotify)) {
                readBatteryThenSync(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            // Step 2: Now that GATT is idle, read live battery level
            readBatteryThenSync(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            drainQueue()
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            if (c.uuid == HryFineProtocol.BATTERY_LEVEL && value.isNotEmpty()) {
                batteryLevel.value = value[0].toInt() and 0xFF
                log("SYS: Battery ${batteryLevel.value}%")
            }
            // Step 3: Push time, 12-hour, °F, weather, and live steps
            syncAllSettings()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val v = c.value
            if (c.uuid == HryFineProtocol.BATTERY_LEVEL && v != null && v.isNotEmpty()) {
                batteryLevel.value = v[0].toInt() and 0xFF
                log("SYS: Battery ${batteryLevel.value}%")
            }
            syncAllSettings()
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
