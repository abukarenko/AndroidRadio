package io.github.abukarenko.androidradio

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StationCatalogTest {
    @Test fun legacyStationsKeepIdsUrlsAndGenreInformation() {
        val legacy = JSONObject(
            """{"id":"kept-id","name":"Радио","url":"http://example.org/l","group":"Jazz, Ambient","origin":"WebStream"}"""
        )
        val item = decodeStoredStation(legacy)
        assertEquals("kept-id", item.id)
        assertEquals("Радио", item.name)
        assertEquals("http://example.org/l", item.url)
        assertEquals("WebStream", item.origin)
        assertEquals(listOf("Jazz", "Ambient"), item.genres)
        assertEquals(0, item.rating)
    }

    @Test fun aStoredStationPreservesNewFieldsAndExplicitlyClearedGenres() {
        val station = Station(
            "a", "Radio", "https://example.org", "Legacy group", "WebStream",
            emptyList(), 4, "Program notes"
        )
        val reloaded = decodeStoredStation(JSONObject(encodeStation(station).toString()))
        assertEquals(emptyList<String>(), reloaded.genres)
        assertEquals(4, reloaded.rating)
        assertEquals("Program notes", reloaded.description)
        assertEquals("a", reloaded.id)
        val reset = decodeStoredStation(encodeStation(station.copy(rating = 0)))
        assertEquals(0, reset.rating)
        val updated = station.copy(genres = listOf("Jazz", "Ambient"), rating = 5)
        val reopened = decodeStoredStation(encodeStation(updated))
        assertEquals(updated.genres, reopened.genres)
        assertEquals(5, reopened.rating)
    }

    @Test fun oldBuiltInCodecIsNotAStationGenre() {
        val legacy = JSONObject(
            """{"id":"ogg-sample","name":"OGG","url":"https://example.org/a.ogg","group":"OGG"}"""
        )
        assertTrue(decodeStoredStation(legacy).genres.isEmpty())
        val custom = JSONObject(legacy.toString()).put("id", "other")
        assertEquals(listOf("OGG"), decodeStoredStation(custom).genres)
    }

    @Test fun normalizeAndFilterIndividualGenresThenFilterByName() {
        assertEquals(listOf("Jazz", "Soul", "Smooth Jazz"),
            parseGenres("Jazz, jazz ; Soul · Smooth   Jazz\n; Не определён"))
        val a = station("1", "Джаз", listOf("Jazz", "Soul"))
        val b = station("2", "Без жанра", emptyList())
        val c = station("3", "Микс", listOf("jazz"))
        val list = listOf(a, b, c)
        assertEquals(listOf("Jazz", "Soul", UNDEFINED_GENRE), stationGenres(list))
        assertEquals(listOf(a, c), displayStations(list, "", "JAZZ", StationSort.ORIGINAL))
        assertEquals(listOf(c), displayStations(list, "микс", "jazz", StationSort.ORIGINAL))
        assertEquals(listOf(b), displayStations(list, "", UNDEFINED_GENRE, StationSort.ORIGINAL))
        assertEquals(listOf(a), displayStations(list, "soul", null, StationSort.ORIGINAL))
        assertTrue(UNDEFINED_GENRE !in stationGenres(listOf(a, c)))
    }

    @Test fun ratingsFollowWebStreamWithAnExplicitReset() {
        assertEquals(5, ratingAfterStarTap(0, 5))
        assertEquals(4, ratingAfterStarTap(5, 5))
        assertEquals(2, ratingAfterStarTap(4, 2))
        assertEquals(0, ratingAfterStarTap(1, 1))
        assertEquals(0, ratingAfterStarTap(5, 0))
        assertEquals(4, ratingAfterStarTap(4, 6))
    }

    @Test fun allSortModesKeepSourceListAndPlayIdsIntact() {
        val a = station("1", "Волна", listOf("Рок"), 3)
        val b = station("2", "Блюз", listOf("Джаз"), 3)
        val c = station("3", "Арфа", emptyList(), 0)
        val d = station("4", "Гитара", listOf("Джаз", "Рок"), 5)
        val original = listOf(a, b, c, d)
        fun sorted(sort: StationSort) = displayStations(original, "", null, sort)
        assertEquals(listOf(a,b,c,d), sorted(StationSort.ORIGINAL))
        assertEquals(listOf(c,b,a,d), sorted(StationSort.NAME_ASC))
        assertEquals(listOf(d,a,b,c), sorted(StationSort.NAME_DESC))
        assertEquals(listOf(b,d,a,c), sorted(StationSort.GENRE))
        assertEquals(listOf(c,a,b,d), sorted(StationSort.RATING_ASC))
        assertEquals(listOf(d,a,b,c), sorted(StationSort.RATING_DESC))
        assertEquals(listOf("1","2","3","4"), original.map(Station::id))
    }

    private fun station(id: String, name: String, genres: List<String>, rating: Int = 0) =
        Station(id, name, "https://example.org/" + id, genres = genres, rating = rating)
}
