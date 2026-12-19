package io.github.abukarenko.androidradio

import org.junit.Assert.*
import org.junit.Test

class StationDirectoryTest {
    @Test fun queryUsesCorrectFieldAndEscaping() {
        val base = "de1.api.radio-browser.info"
        assertTrue(StationDirectory.request(base, " kg ", DirectoryField.COUNTRY).contains("?countrycode=KG&"))
        assertTrue(StationDirectory.request(base, "ambient & jazz", DirectoryField.TAG).contains("?tag=ambient+%26+jazz&"))
        assertTrue(StationDirectory.request(base, "Kyrgyzstan", DirectoryField.COUNTRY).contains("?country=Kyrgyzstan&"))
    }

    @Test fun cataloguePrefersResolvedLinksAndSkipsInvalidOrDuplicateStations() {
        val result = StationDirectory.parse("""[
            {"name":"Jazz","url":"http://old.example.org/live","url_resolved":"https://stream.example.org/jazz","country":"Kyrgyzstan","tags":"jazz, ambient","codec":"MP3","bitrate":128},
            {"name":"Duplicate","url":"https://STREAM.example.org:443/jazz"},
            {"name":"Invalid","url":"file:///station.mp3"},
            {"name":"Fallback","url_resolved":"ftp://bad.example.org/live","url":"https://fallback.example.org/live"}
        ]""")
        assertEquals(listOf("Jazz", "Fallback"), result.map { it.station.name })
        assertEquals("https://stream.example.org/jazz", result.first().station.url)
        assertTrue(result.first().details.contains("128 кбит/с"))
    }
}
