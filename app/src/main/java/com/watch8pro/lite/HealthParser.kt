package com.watch8pro.lite

import kotlinx.coroutines.flow.MutableStateFlow

data class HealthState(
    val steps: Int? = null,
    val distanceMeters: Int? = null,
    val calories: Int? = null,
    val heartRateBpm: Int? = null,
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
            12 -> { // Total Steps (StepUtils.getTotalStepData)
                if (p.size >= 12) {
                    var steps = readInt32BE(p, 0)
                    var dist = readInt32BE(p, 4)
                    var cal = readInt32BE(p, 8)
                    if (steps > 240000 || dist > 192000 || cal > 4464000) {
                        steps = 0; dist = 0; cal = 0
                    }
                    state.value = state.value.copy(
                        steps = steps,
                        distanceMeters = dist,
                        calories = cal,
                        lastRawHealthEvent = "Steps: $steps | ${"%.2f".format(dist / 1609.34)} mi | $cal kcal"
                    )
                }
            }
            2 -> { // Hourly Steps (StepUtils.getSportBy1Hour)
                if (p.size >= 2 + 24 * 8) {
                    var totalSteps = 0
                    var totalDist = 0
                    var totalCal = 0
                    for (i in 0 until 24) {
                        val off = 2 + i * 8
                        val s = readInt16BE(p, off)
                        if (s != 65535) {
                            totalSteps += minOf(s, 20000)
                            totalDist += minOf(readInt16BE(p, off + 2), 20000)
                            totalCal += readInt32BE(p, off + 4)
                        }
                    }
                    state.value = state.value.copy(
                        steps = totalSteps,
                        distanceMeters = totalDist,
                        calories = totalCal,
                        lastRawHealthEvent = "Hourly Sync: $totalSteps steps"
                    )
                }
            }
            4 -> { // Heart Rate (HrUtils.getHrDataList)
                if (p.size >= 4) {
                    val count = p[3].toInt() and 0xFF
                    var latestBpm: Int? = null
                    for (i in 0 until count) {
                        val off = 4 + i * 8
                        if (off + 8 <= p.size) {
                            val bpm = p[off + 7].toInt() and 0xFF
                            if (bpm in 40..200) latestBpm = bpm
                        }
                    }
                    if (latestBpm != null) {
                        state.value = state.value.copy(
                            heartRateBpm = latestBpm,
                            lastRawHealthEvent = "Heart Rate: $latestBpm BPM"
                        )
                    }
                }
            }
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
                        val summary = "${durationSec / 60}m | $steps steps | $calories kcal | ${"%.2f".format(distance / 1609.34)} mi"
                        state.value = state.value.copy(
                            lastWorkoutSummary = summary,
                            lastRawHealthEvent = "Workout: $summary"
                        )
                    }
                }
            }
            5 -> state.value = state.value.copy(lastRawHealthEvent = "Blood Pressure (SUB 5): ${p.toHex()}")
            9 -> state.value = state.value.copy(lastRawHealthEvent = "Sleep (SUB 9): ${p.toHex()}")
            13 -> state.value = state.value.copy(lastRawHealthEvent = "Body Temp (SUB 13): ${p.toHex()}")
        }
    }

    private fun readInt16BE(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)

    private fun readInt32BE(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
}
