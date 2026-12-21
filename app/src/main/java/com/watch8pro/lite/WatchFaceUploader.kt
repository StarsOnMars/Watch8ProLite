package com.watch8pro.lite

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.ArrayDeque
import java.util.UUID

object WatchFaceUploader {
    val OTA_SERVICE: UUID = UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb")
    val OTA_NOTIFY: UUID  = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
    val OTA_WRITE: UUID   = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")

    private const val CMD_WATCH_FACE: Byte = 5
    private const val SUB_WATCH_FACE: Byte = 1

    val statusText = MutableStateFlow("Idle")
    val isUploading = MutableStateFlow(false)

    private var fileBytes: ByteArray = byteArrayOf()
    private val packets = ArrayDeque<ByteArray>()
    private var totalPackets = 0
    private var sentPackets = 0
    private var remainingGroups = 0
    private var groupPacNum = 1
    private var fileCrc = 0
    private var rxBuf: ByteArray? = null
    private var rxPos = 0

    private var writeOtaFn: ((ByteArray) -> Unit)? = null
    private var finishCallback: ((Boolean) -> Unit)? = null

    fun prepare(binData: ByteArray, writeOta: (ByteArray) -> Unit, onFinish: (Boolean) -> Unit) {
        fileBytes = binData
        writeOtaFn = writeOta
        finishCallback = onFinish
        packets.clear()
        rxBuf = null
        rxPos = 0
        fileCrc = 0
        sentPackets = 0
        isUploading.value = true
        statusText.value = "Preparing transfer (${binData.size / 1024} KB)..."
    }

    /** Called once MTU is negotiated and 0xFF01 notifications are enabled. */
    fun sendStartHandshake(negotiatedMtu: Int) {
        statusText.value = "Starting watch-face handshake..."
        val payloadSize = (negotiatedMtu - 3).coerceAtLeast(20)
        writeOtaFn?.invoke(buildStartOta(payloadSize, fileBytes.size))
    }

    /** Feed incoming 0xFF01 notification chunks here. */
    fun onOtaNotify(chunk: ByteArray) {
        if (!isUploading.value || chunk.isEmpty()) return

        if (rxBuf == null) {
            if (chunk[0] == 0xD6.toByte()) {
                fail("Watch rejected transfer (0xD6)")
                return
            }
            if (chunk[0] != 0xD5.toByte() || chunk.size < 8) return
            val payloadLen = ((chunk[6].toInt() and 0xFF) shl 8) or (chunk[7].toInt() and 0xFF)
            rxBuf = ByteArray(payloadLen + 9)
            rxPos = 0
        }

        val buf = rxBuf ?: return
        val copyLen = minOf(chunk.size, buf.size - rxPos)
        chunk.copyInto(buf, destinationOffset = rxPos, startIndex = 0, endIndex = copyLen)
        rxPos += copyLen
        if (rxPos < buf.size) return

        val frame = buf
        rxBuf = null
        rxPos = 0

        when (frame[3]) {
            (-127).toByte() -> { // 0x81: Watch accepted startOTA, returns MTU & group size
                if (frame.size < 14) {
                    fail(if (frame[5].toInt() == 13) "Watch face too large" else "Handshake error")
                    return
                }
                val deviceMtu = ((frame[8].toInt() and 0xFF) shl 8) or (frame[9].toInt() and 0xFF)
                groupPacNum = (frame[12].toInt() and 0xFF).coerceAtLeast(1)
                sliceFile(deviceMtu)
                sendNextGroup()
            }
            (-126).toByte() -> { // 0x82: Group CRC ACK
                if (frame[5].toInt() != 0) {
                    fail("Group CRC mismatch")
                    return
                }
                if (remainingGroups == 0) {
                    writeOtaFn?.invoke(buildCrcFrame(step = 3, crc = (fileCrc and 0xFF).toByte()))
                } else {
                    sendNextGroup()
                }
            }
            (-125).toByte() -> { // 0x83: File CRC ACK (Done!)
                if (frame[5].toInt() == 0) {
                    isUploading.value = false
                    statusText.value = "Watch face installed!"
                    finishCallback?.invoke(true)
                } else {
                    fail("File CRC mismatch")
                }
            }
        }
    }

    private fun sliceFile(deviceMtu: Int) {
        packets.clear()
        val chunkSize = (deviceMtu - 1).coerceAtLeast(19)
        var offset = 0
        while (offset < fileBytes.size) {
            val end = minOf(offset + chunkSize, fileBytes.size)
            packets.addLast(fileBytes.copyOfRange(offset, end))
            offset = end
        }
        totalPackets = packets.size
        remainingGroups = (totalPackets + groupPacNum - 1) / groupPacNum
    }

    private fun sendNextGroup() {
        val count = if (remainingGroups > 1) groupPacNum else packets.size
        var groupCrc = 0
        repeat(count) {
            val data = packets.pollFirst() ?: return@repeat
            for (b in data) {
                groupCrc = updateCrc8(groupCrc, b)
                fileCrc = updateCrc8(fileCrc, b)
            }
            val packet = ByteArray(data.size + 1)
            packet[0] = 0xD6.toByte()
            data.copyInto(packet, destinationOffset = 1)
            writeOtaFn?.invoke(packet)
            sentPackets++
        }
        val pct = ((sentPackets * 100) / totalPackets.coerceAtLeast(1)).coerceIn(0, 100)
        statusText.value = "Uploading watch face: $pct%"
        writeOtaFn?.invoke(buildCrcFrame(step = 2, crc = (groupCrc and 0xFF).toByte()))
        remainingGroups--
    }

    private fun updateCrc8(crcIn: Int, b: Byte): Int {
        var crc = crcIn xor (b.toInt() and 0xFF)
        repeat(8) {
            crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x31) and 0xFF else (crc shl 1) and 0xFF
        }
        return crc
    }

    private fun buildControlFrame(step: Byte, payload: ByteArray): ByteArray {
        val len = 9 + payload.size
        val frame = ByteArray(len)
        frame[0] = 0xD5.toByte()
        frame[1] = CMD_WATCH_FACE
        frame[2] = SUB_WATCH_FACE
        frame[3] = step
        frame[4] = 0
        frame[5] = 0
        frame[6] = ((payload.size shr 8) and 0xFF).toByte()
        frame[7] = (payload.size and 0xFF).toByte()
        payload.copyInto(frame, destinationOffset = 8)
        var sum = 0
        for (i in 0 until len - 1) sum = (sum + (frame[i].toInt() and 0xFF)) and 0xFF
        frame[len - 1] = sum.toByte()
        return frame
    }

    private fun buildStartOta(mtuPayload: Int, fileLen: Int): ByteArray =
        buildControlFrame(
            step = 1,
            payload = byteArrayOf(
                ((mtuPayload shr 8) and 0xFF).toByte(),
                (mtuPayload and 0xFF).toByte(),
                ((fileLen ushr 24) and 0xFF).toByte(),
                ((fileLen ushr 16) and 0xFF).toByte(),
                ((fileLen ushr 8) and 0xFF).toByte(),
                (fileLen and 0xFF).toByte()
            )
        )

    private fun buildCrcFrame(step: Byte, crc: Byte): ByteArray =
        buildControlFrame(step = step, payload = byteArrayOf(crc))

    private fun fail(reason: String) {
        isUploading.value = false
        statusText.value = "Error: $reason"
        finishCallback?.invoke(false)
    }
}
