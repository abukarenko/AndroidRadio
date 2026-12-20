package io.github.abukarenko.androidradio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StationNavigationTest {
    private val stations = listOf("C", "A", "B")

    @Test fun followsSuppliedOrderInBothDirections() {
        assertEquals("B", adjacentItem(stations, 1, true))
        assertEquals("C", adjacentItem(stations, 1, false))
    }

    @Test fun wrapsAtBothEnds() {
        assertEquals("C", adjacentItem(stations, 2, true))
        assertEquals("B", adjacentItem(stations, 0, false))
    }

    @Test fun noMatchStartsAtCorrespondingEnd() {
        assertEquals("C", adjacentItem(stations, -1, true))
        assertEquals("B", adjacentItem(stations, -1, false))
        assertEquals("A", adjacentItem(listOf("A"), -1, false))
    }

    @Test fun doesNotRestartOnlyStationOrMoveInEmptyList() {
        assertNull(adjacentItem(listOf("A"), 0, true))
        assertNull(adjacentItem(listOf("A"), 0, false))
        assertNull(adjacentItem(emptyList<String>(), -1, true))
    }
}
