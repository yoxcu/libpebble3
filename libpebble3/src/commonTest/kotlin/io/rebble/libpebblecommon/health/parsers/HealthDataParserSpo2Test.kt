package io.rebble.libpebblecommon.health.parsers

import io.rebble.libpebblecommon.util.DataBuffer
import io.rebble.libpebblecommon.util.Endian
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * stoandl: the v14 minute record's SpO2 bytes (AlgMinuteDLSSample, PebbleOS 4.38.0). Kept apart
 * from upstream's HealthDataParserTest so a bump doesn't conflict on it.
 */
class HealthDataParserSpo2Test {
    private fun stepsItem(version: Int, sampleSize: Int, tail: List<List<Int>>): ByteArray {
        val itemSize = 9 + sampleSize * tail.size
        val buffer = DataBuffer(itemSize)
        buffer.setEndian(Endian.Little)
        buffer.putUShort(version.toUShort())
        buffer.putUInt(1600000000u)
        buffer.putUByte(0u)
        buffer.putUByte(sampleSize.toUByte())
        buffer.putUByte(tail.size.toUByte())
        tail.forEachIndexed { s, extra ->
            buffer.putUByte((100 + s).toUByte()) // steps
            buffer.putUByte(1u) // orientation
            buffer.putUShort(500u) // vmc
            buffer.putUByte(10u) // light
            buffer.putUByte(2u) // flags
            buffer.putUShort(10u) // resting cal
            buffer.putUShort(50u) // active cal
            buffer.putUShort(7000u) // distance
            buffer.putUByte((60 + s).toUByte()) // hr
            buffer.putUShort(1u) // hr weight
            buffer.putUByte(3u) // hr zone
            extra.forEach { buffer.putUByte(it.toUByte()) }
        }
        return buffer.array().toByteArray()
    }

    @Test
    fun `version 14 with 18 byte samples reads SpO2`() {
        val payload = stepsItem(version = 14, sampleSize = 18, tail = listOf(listOf(97, 3), listOf(0, 0)))
        val records = parseStepsData(payload, payload.size.toUShort())
        assertEquals(listOf(97, 0), records.map { it.spo2Percent })
        assertEquals(listOf(3, 0), records.map { it.spo2Quality })
        assertEquals(listOf(60, 61), records.map { it.heartRate })
        assertEquals(1600000060L, records[1].timestamp)
    }

    @Test
    fun `a newer 20 byte sample keeps the known prefix`() {
        val payload = stepsItem(version = 15, sampleSize = 20, tail = listOf(listOf(95, 2, 0xAA, 0xAA), listOf(96, 1, 0xAA, 0xAA)))
        val records = parseStepsData(payload, payload.size.toUShort())
        assertEquals(listOf(95, 96), records.map { it.spo2Percent })
        assertEquals(listOf(2, 1), records.map { it.spo2Quality })
        assertEquals(listOf(100, 101), records.map { it.steps })
    }

    @Test
    fun `version 13 has no SpO2`() {
        val payload = stepsItem(version = 13, sampleSize = 16, tail = listOf(emptyList()))
        val records = parseStepsData(payload, payload.size.toUShort())
        assertEquals(1, records.size)
        assertEquals(0, records[0].spo2Percent)
        assertEquals(3, records[0].heartRateZone)
    }
}
