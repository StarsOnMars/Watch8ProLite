package com.watch8pro.lite

import kotlinx.coroutines.flow.MutableStateFlow

data class HealthState(
    val spo2: Int? = null,
    val lastWorkoutSummary: String? = null,
    val lastRawHealthEvent: String? = null
)

object HealthParser {
    val state = MutableStateFlow(HealthState())

    fun parse(frame: ByteArray) {
        if (frame.size < 9 || frame[4] != 0x05.toByte()) return
        val sub = frame[6].toInt() and 0xFF
        val payloadLen = (((frame[1].toInt() and 0xFF) shl 8) or (frame[2].toInt() and 0xFF)) - 5
        if (payloadLen <= 0 || frame.size < 9 + payloadLen) return

        val p = frame.copyOfRange(9, 9 + payloadLen)

        when (sub) {
            14 -> { // SpO2 (Blood Oxygen)
                if (p.size >= 12) {
                    val spo2Val = p[11].toInt() and 0xFF
                    state.value = state.value.copy(
                        spo2 = spo2Val,
                        lastRawHealthEvent = "SpO2: $spo2Val%"
                    )
                }
            }
            16 -> { // Workout summary
                if (p.size >= 29) {
                    val durationSec = readInt32BE(p, 6)
                    if (durationSec > 0) {
                        val calories = readInt32BE(p, 17)
                        val distance = readInt32BE(p, 21)
                        val steps = readInt32BE(p, 25)
                        val summary = "${durationSec / 60}m | $steps steps | $calories kcal | ${distance}m"
                        state.value = state.value.copy(
                            lastWorkoutSummary = summary,
                            lastRawHealthEvent = "Workout: $summary"
                        )
                    }
                }
            }
            2, 12 -> state.value = state.value.copy(lastRawHealthEvent = "Steps (SUB $sub): ${p.toHex()}")
            4 -> state.value = state.value.copy(lastRawHealthEvent = "Heart Rate (SUB 4): ${p.toHex()}")
            5 -> state.value = state.value.copy(lastRawHealthEvent = "Blood Pressure (SUB 5): ${p.toHex()}")
            9 -> state.value = state.value.copy(lastRawHealthEvent = "Sleep (SUB 9): ${p.toHex()}")
            13 -> state.value = state.value.copy(lastRawHealthEvent = "Body Temp (SUB 13): ${p.toHex()}")
        }
    }

    private fun readInt32BE(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
}