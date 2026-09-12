package com.hrbroadcaster

import kotlin.math.roundToInt

/** A single heart-rate sample from the Samsung Health Sensor SDK. */
data class HeartRateSample(
    val bpm: Int,
    val rrIntervalsMs: List<Int>,
    val hrStatus: Int,
    val timestampMillis: Long = System.currentTimeMillis()
) {
    // A client joins via the HEART_RATE device service; default, guarantees a
    // well-formed first read even before the first sensor sample arrives.
    val hasValidContact: Boolean
        get() = hrStatus == 1

    companion object {
        val EMPTY = HeartRateSample(0, emptyList(), 0)
    }
}

/**
 * Encodes a [HeartRateSample] into the Bluetooth Heart Rate Measurement
 * characteristic (0x2A37) format defined in the Bluetooth Heart Rate Service
 * specification (Assigned Numbers / GATT spec page for 0x2A37).
 */
object HeartRateMeasurementEncoder {

    fun encode(sample: HeartRateSample): ByteArray {
        val validRr = sample.rrIntervalsMs.filter { it > 0 }

        // Bit 0 (LSB): 0 -> uint8 heart rate, 1 -> uint16 heart rate.
        // Bit 1: sensor-contact supported. Bit 2: sensor-contact detected.
        // Bit 3: energy-expended present (0 = not included).
        // Bit 4: RR-interval present.
        val useUint16 = sample.bpm > 255
        val contactDetected = sample.hasValidContact

        var flags = 0
        if (useUint16) flags = flags or 0x01                   // uint16 heart rate
        flags = flags or 0x02                                  // sensor contact supported
        if (contactDetected) flags = flags or 0x04             // sensor contact detected
        if (validRr.isNotEmpty()) flags = flags or 0x10        // RR-Interval present

        val bytes = ArrayList<Byte>(2 + validRr.size * 2)
        bytes.add(flags.toByte())

        if (useUint16) {
            bytes.add((sample.bpm and 0xFF).toByte())
            bytes.add(((sample.bpm shr 8) and 0xFF).toByte())
        } else {
            bytes.add((sample.bpm and 0xFF).toByte())
        }

        // RR interval is a uint16 expressed in units of 1/1024 s.
        for (rrMs in validRr) {
            val rrUnits = ((rrMs * 1024.0) / 1000.0).roundToInt().coerceIn(0, 0xFFFF)
            bytes.add((rrUnits and 0xFF).toByte())
            bytes.add(((rrUnits shr 8) and 0xFF).toByte())
        }

        return bytes.toByteArray()
    }
}