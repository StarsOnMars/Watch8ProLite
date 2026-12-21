package com.watch8pro.lite

import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.UUID

object HryFineProtocol {
    const val DEFAULT_MAC = "1A:7A:02:9C:3D:9B"

    val UART_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9f")
    val UART_WRITE: UUID   = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9f")
    val UART_NOTIFY: UUID  = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9f")

    val BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val BATTERY_LEVEL: UUID   = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID            = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Builds a 0xDF frame with NotifyWriteUtils.addSumCheck() at index 3. */
    fun buildFrame(cmd: Int, sub: Int, payload: ByteArray = byteArrayOf(), ver: Int = 0x01): ByteArray {
        val payLen = payload.size
        val bodyLen = 5 + payLen
        val frame = ByteArray(9 + payLen)

        frame[0] = 0xDF.toByte()
        frame[1] = ((bodyLen shr 8) and 0xFF).toByte()
        frame[2] = (bodyLen and 0xFF).toByte()
        // frame[3] = checksum
        frame[4] = (cmd and 0xFF).toByte()
        frame[5] = (ver and 0xFF).toByte()
        frame[6] = (sub and 0xFF).toByte()
        frame[7] = ((payLen shr 8) and 0xFF).toByte()
        frame[8] = (payLen and 0xFF).toByte()
        payload.copyInto(frame, destinationOffset = 9)

        var sum = 0
        for (i in frame.indices) {
            if (i != 3) sum = (sum + (frame[i].toInt() and 0xFF)) and 0xFF
        }
        frame[3] = sum.toByte()
        return frame
    }

    /** Transport ACK for incoming watch frames. */
    fun buildAck(seq: Int = 0x00): ByteArray =
        byteArrayOf(0xFD.toByte(), 0x00, 0x01, (seq and 0xFF).toByte())

    /** CMD 0x02, SUB 0x01: 4-byte bit-packed clock sync. */
    fun buildTimeSync(cal: Calendar = Calendar.getInstance()): ByteArray {
        val year  = (cal.get(Calendar.YEAR) - 2000).coerceIn(0, 63)
        val month = cal.get(Calendar.MONTH) + 1
        val day   = cal.get(Calendar.DAY_OF_MONTH)
        val hour  = cal.get(Calendar.HOUR_OF_DAY)
        val min   = cal.get(Calendar.MINUTE)
        val sec   = cal.get(Calendar.SECOND)

        val packed = (year shl 26) or
            (month shl 22) or
            (day shl 17) or
            (hour shl 12) or
            (min shl 6) or
            sec

        val payload = byteArrayOf(
            ((packed ushr 24) and 0xFF).toByte(),
            ((packed ushr 16) and 0xFF).toByte(),
            ((packed ushr 8) and 0xFF).toByte(),
            (packed and 0xFF).toByte()
        )
        return buildFrame(cmd = 0x02, sub = 0x01, payload = payload)
    }

    /** CMD 0x02, SUB 0x1A (26): 12-hour (true -> 0x01) or 24-hour (false -> 0x00). */
    fun buildTimeFormat(use12Hour: Boolean): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x1A, payload = byteArrayOf(if (use12Hour) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x1B (27): Imperial (true -> 0x01) or Metric (false -> 0x00). */
    fun buildDistanceUnit(useImperial: Boolean): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x1B, payload = byteArrayOf(if (useImperial) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x1E (30): Fahrenheit (true -> 0x01) or Celsius (false -> 0x00). */
    fun buildTempUnit(useFahrenheit: Boolean): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x1E, payload = byteArrayOf(if (useFahrenheit) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x0B (11): Find My Watch (vibrate + magnifying glass). */
    fun buildFindWatch(enable: Boolean = true): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x0B, payload = byteArrayOf(if (enable) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x0C (12): Remote Camera mode. */
    fun buildRemoteCamera(enable: Boolean): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x0C, payload = byteArrayOf(if (enable) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x09 (9): Raise-to-Wake (default 08:00–22:00). */
    fun buildRaiseToWake(
        enable: Boolean,
        startHour: Int = 8, startMin: Int = 0,
        endHour: Int = 22, endMin: Int = 0
    ): ByteArray {
        val start = startHour * 60 + startMin
        val end = endHour * 60 + endMin
        return buildFrame(
            cmd = 0x02, sub = 0x09,
            payload = byteArrayOf(
                if (enable) 0x01 else 0x00,
                ((start shr 8) and 0xFF).toByte(), (start and 0xFF).toByte(),
                ((end shr 8) and 0xFF).toByte(), (end and 0xFF).toByte()
            )
        )
    }

    /** CMD 0x02, SUB 0x14 (20): Do Not Disturb (default 22:00–08:00). */
    fun buildDoNotDisturb(
        enable: Boolean,
        startHour: Int = 22, startMin: Int = 0,
        endHour: Int = 8, endMin: Int = 0
    ): ByteArray {
        val start = startHour * 60 + startMin
        val end = endHour * 60 + endMin
        return buildFrame(
            cmd = 0x02, sub = 0x14,
            payload = byteArrayOf(
                if (enable) 0x01 else 0x00,
                ((start shr 8) and 0xFF).toByte(), (start and 0xFF).toByte(),
                ((end shr 8) and 0xFF).toByte(), (end and 0xFF).toByte()
            )
        )
    }

    /** CMD 0x05, SUB 0x06: Toggle real-time step/health updates from the watch. */
    fun buildRealTimeSteps(enable: Boolean): ByteArray =
        buildFrame(cmd = 0x05, sub = 0x06, payload = byteArrayOf(if (enable) 0x01 else 0x00))

        /** CMD 0x02, SUB 0x0D (13): Start/stop live Heart Rate measurement. */
    fun buildMeasureHeartRate(enable: Boolean = true): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x0D, payload = byteArrayOf(if (enable) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x0E (14): Start/stop live Blood Pressure measurement. */
    fun buildMeasureBloodPressure(enable: Boolean = true): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x0E, payload = byteArrayOf(if (enable) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x1C (28): Start/stop live SpO2 (Blood Oxygen) measurement. */
    fun buildMeasureSpO2(enable: Boolean = true): ByteArray =
        buildFrame(cmd = 0x02, sub = 0x1C, payload = byteArrayOf(if (enable) 0x01 else 0x00))

    /** CMD 0x02, SUB 0x12 (18): Push notification text to watch (max 196 UTF-8 bytes). */
    fun buildNotification(appId: Byte, title: String, text: String): ByteArray {
        val combined = if (title.isNotBlank() && text.isNotBlank()) "$title: $text" else "$title$text"
        val raw = combined.toByteArray(StandardCharsets.UTF_8)
        val clipped = if (raw.size > 196) raw.copyOf(196) else raw
        val payload = ByteArray(clipped.size + 3)
        payload[0] = appId
        payload[1] = 0x00
        payload[2] = 0x00
        clipped.copyInto(payload, destinationOffset = 3)
        return buildFrame(cmd = 0x02, sub = 0x12, payload = payload)
    }

    /** CMD 0x02, SUB 0x11 (17): Incoming call alert. */
    fun buildIncomingCall(state: Byte, caller: String): ByteArray {
        val raw = caller.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(raw.size + 2)
        payload[0] = state
        payload[1] = 0x00
        raw.copyInto(payload, destinationOffset = 2)
        return buildFrame(cmd = 0x02, sub = 0x11, payload = payload)
    }

    /** CMD 0x02, SUB 0x1D (29): Push current weather (temps in °C; watch converts if °F is set). */
    fun buildWeather(
        city: String,
        weatherCode: Int,
        tempCurrentC: Int,
        tempMinC: Int,
        tempMaxC: Int,
        cal: Calendar = Calendar.getInstance()
    ): ByteArray {
        val cityBytes = city.toByteArray(StandardCharsets.UTF_8).let {
            if (it.size > 50) it.copyOf(50) else it
        }
        val year = cal.get(Calendar.YEAR)
        val minT = if (tempMinC == tempMaxC) tempMinC - 1 else tempMinC
        val payload = ByteArray(cityBytes.size + 10)
        payload[0] = ((year shr 8) and 0xFF).toByte()
        payload[1] = (year and 0xFF).toByte()
        payload[2] = (cal.get(Calendar.MONTH) + 1).toByte()
        payload[3] = cal.get(Calendar.DAY_OF_MONTH).toByte()
        payload[4] = 0x00
        payload[5] = weatherCode.toByte()
        payload[6] = minT.toByte()
        payload[7] = tempMaxC.toByte()
        payload[8] = cityBytes.size.toByte()
        cityBytes.copyInto(payload, destinationOffset = 9)
        payload[cityBytes.size + 9] = tempCurrentC.toByte()
        return buildFrame(cmd = 0x02, sub = 0x1D, payload = payload)
    }
}

fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }
