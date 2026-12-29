package io.github.abukarenko.androidradio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BufferGaugeTest {
    @Test fun fixedTimeScaleAndClamping() {
        assertEquals(0, bufferSegments(null))
        assertEquals(0, bufferSegments(-9223372036854775807L))
        assertEquals(0, bufferSegments(0))
        assertEquals(1, bufferSegments(1))
        assertEquals(1, bufferSegments(3_000))
        assertEquals(2, bufferSegments(3_001))
        assertEquals(5, bufferSegments(15_000))
        assertEquals(10, bufferSegments(30_000))
        assertEquals(10, bufferSegments(Long.MAX_VALUE))
    }

    @Test fun reserveDoesNotLeakFromDifferentStationOrPause() {
        val reading = BufferReading("a", 18_000)
        assertEquals(18_000L, visibleBufferMs(reading, "a", "a", true, false) ?: -1L)
        assertEquals(0L, visibleBufferMs(reading, "b", "a", false, true) ?: -1L)
        assertNull(visibleBufferMs(reading, "b", "a", true, false))
        assertNull(visibleBufferMs(reading, "a", "a", false, false))
        assertNull(visibleBufferMs(BufferReading("b", 18_000), "a", "a", true, false))
        assertNull(visibleBufferMs(BufferReading("a", -1), "a", "a", true, false))
        assertNull(visibleBufferMs(BufferReading(), null, null, true, false))
    }

    @Test fun reserveLabelShowsSecondsNotPercentOfInfiniteStream() {
        assertEquals("–", bufferLabel(null))
        assertEquals("0с", bufferLabel(0))
        assertEquals("8с", bufferLabel(8_999))
        assertEquals("45с", bufferLabel(45_000))
        assertEquals("99+с", bufferLabel(120_000))
        assertEquals("8 с аудио; шкала до 30 с", bufferDescription(8_000))
    }
}
