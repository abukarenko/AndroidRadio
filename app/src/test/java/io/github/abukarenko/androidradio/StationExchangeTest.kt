package io.github.abukarenko.androidradio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StationExchangeTest {
    private fun read(content: String) = ByteArrayInputStream(content.toByteArray()).use(StationExchange::read)

    private fun export(stations: List<Station>, format: ExchangeFormat): String =
        ByteArrayOutputStream().use { out ->
            StationExchange.write(out, stations, format)
            out.toString("UTF-8")
        }

    @Test fun nativePreservesIdsTitlesGenresRatingsAndDescription() {
        val station = Station("mine", "Моя станция", "https://example.com/live",
            "Ambient, Jazz", "WebStream", listOf("Ambient", "Jazz"), 4, "Подборка")
        val imported = read(export(listOf(station), ExchangeFormat.NATIVE))
        assertEquals(listOf(station), imported.stations)
        assertEquals(0, imported.invalid)
    }

    @Test fun webStreamNativePairRoundTripAndOrder() {
        val stations = listOf(
            Station("one", "Б", "https://example.com/b", "Jazz", genres = listOf("Jazz"), rating = 3),
            Station("two", "А", "https://example.com/a", "Rock, Blues",
                genres = listOf("Rock", "Blues"), rating = 5, description = "Бишкек")
        )
        val playlist = export(stations, ExchangeFormat.WEBSTREAM_LIST)
        val items = JSONArray(playlist)
        assertEquals(listOf("Name", "Description", "StreamUrl", "PlayedAt").toSet(),
            items.getJSONObject(0).keys().asSequence().toSet())
        assertTrue(items.getJSONObject(1).isNull("PlayedAt"))
        val afterPlaylist = StationExchange.apply(emptyList(), read(playlist))
        assertEquals(listOf("Б", "А"), afterPlaylist.stations.map(Station::name))
        val ratings = export(stations, ExchangeFormat.WEBSTREAM_RATINGS)
        assertEquals(5, JSONObject(ratings).getInt("https://example.com/a"))
        val result = StationExchange.apply(afterPlaylist.stations, read(ratings))
        assertEquals(listOf(3, 5), result.stations.map(Station::rating))
        assertEquals(listOf("Rock", "Blues"), result.stations[1].genres)
        assertEquals("Бишкек", result.stations[1].description)
    }

    @Test fun webStreamDescriptionCountryIsNotAGenreButKnownTagsAre() {
        val parsed = read("""[
          {"Name":"Country lookup","StreamUrl":"https://t.test/1","Description":"Kyrgyzstan"},
          {"Name":"Tags lookup","StreamUrl":"https://t.test/2","Description":"Jazz, Rock"}
        ]""")
        assertTrue(parsed.stations[0].genres.isEmpty())
        assertEquals("Kyrgyzstan", parsed.stations[0].description)
        assertEquals(listOf("Jazz", "Rock"), parsed.stations[1].genres)
    }

    @Test fun mergeAddsMetadataWithoutReplacingLocalNameIdsOrRatings() {
        val old = Station("kept", "Изменено", "https://example.com/Case", "Pop", rating = 5)
        val candidate = Station("kept", "Новый заголовок", old.url, "Jazz", rating = 1)
        val different = Station("kept", "Другая станция", "https://example.com/case")
        val result = StationExchange.apply(listOf(old), ExchangeImport(stations = listOf(candidate, different)))
        assertEquals(1, result.added)
        assertEquals(1, result.updated)
        assertEquals(1, result.duplicates)
        assertEquals(old.id, result.stations[0].id)
        assertEquals(old.name, result.stations[0].name)
        assertEquals(5, result.stations[0].rating)
        assertEquals(listOf("Pop", "Jazz"), result.stations[0].genres)
        assertNotEquals(old.id, result.stations[1].id)
    }

    @Test fun webStreamRatingsPreferExactAvoidAmbiguousAndReportInvalid() {
        val stations = listOf(
            Station("one", "Upper", "https://x.test/Foo"),
            Station("two", "Lower", "https://x.test/foo"),
            Station("three", "Unique", "https://x.test/bar"),
        )
        val sidecar = read("""{"HTTPS://X.TEST:443/Foo":4,"https://x.test/FOO":1,
            "https://x.test/BAR":3,"https://x.test/missing":5,"https://x.test/weird":4.5,"file:///invalid":2}""")
        val result = StationExchange.apply(stations, sidecar)
        assertEquals(listOf(4, 0, 3), result.stations.map(Station::rating))
        assertEquals(2, result.unmatchedRatings)
        assertEquals(2, result.invalid)
    }

    @Test fun stillReadsM3uTxtAndBinaryFromEsp() {
        val m3u = read("#EXTM3U\n#EXTINF:-1 group-title=\"Jazz; Blues\",Мой джаз\nhttps://x.test/jazz")
        assertEquals(listOf("Jazz", "Blues"), m3u.stations.single().genres)
        assertEquals("Станция", read("Станция|http://x.test/radio").stations.single().name)
        val url = "https://x.test".toByteArray()
        val bytes = byteArrayOf(0x32, 0x44, 0x53, 0x52, 1, url.size.toByte(), 1) + url +
            byteArrayOf('R'.code.toByte()) + ByteArray(63 * 2)
        assertEquals("R", StationExchange.read(ByteArrayInputStream(bytes)).stations.single().name)
    }

    @Test(expected = ImportProblem::class) fun rejectFutureNativeVersions() {
        read("""{"format":"AndroidRadioStations","version":2,"stations":[]}""")
    }
}
