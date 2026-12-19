package io.github.abukarenko.androidradio

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class StationFileTest {
    @Test fun m3uWithBomGenreAndComma() {
        val parsed = StationFile.parse(
            "\uFEFF#EXTM3U\r\n#EXTINF:-1 group-title=\"Рок, поп\",Радио, Бишкек\r\nhttps://example.org/rock"
        )
        assertEquals(0, parsed.invalid)
        assertEquals("Радио, Бишкек", parsed.stations.single().name)
        assertEquals("Рок, поп", parsed.stations.single().group)
    }

    @Test fun textWithNamedBareAndInvalidLinks() {
        val parsed = StationFile.parse(
            "# комментарий\nРадио|http://example.org/radio\nhttps://example.net/live\nfile:///etc/passwd"
        )
        assertEquals(listOf("Радио", "example.net"), parsed.stations.map { it.name })
        assertEquals(1, parsed.invalid)
    }

    @Test fun jsonPreservesStationFieldsButIgnoresForeignIds() {
        val parsed = StationFile.parse(
            """{"stations":[{"id":"groove","name":"ABC","url":"https://host.test/live","group":"Jazz"},null]}"""
        )
        val item = parsed.stations.single()
        assertEquals("Jazz", item.group)
        assertNotEquals("groove", item.id)
        assertEquals(1, parsed.invalid)
    }

    @Test fun webStreamPlaylistImportsDirectly() {
        val parsed = StationFile.parse(
            """[{"Name":"Моя станция","Description":"Some description","StreamUrl":"https://example.net/live","PlayedAt":null}]"""
        )
        assertEquals("Моя станция", parsed.stations.single().name)
        assertEquals("https://example.net/live", parsed.stations.single().url)
        assertEquals(0, parsed.invalid)
    }

    @Test fun espFirmwareStationListImportsDirectly() {
        val url = "https://example.net/live".toByteArray()
        val name = "Радио".toByteArray()
        val binary = byteArrayOf(0x32, 0x44, 0x53, 0x52, 1, url.size.toByte(), name.size.toByte()) +
            url + name + ByteArray(63 * 2)
        val parsed = StationFile.read(ByteArrayInputStream(binary))
        assertEquals("Радио", parsed.stations.single().name)
        assertEquals("https://example.net/live", parsed.stations.single().url)
        assertEquals(0, parsed.invalid)
    }

    @Test(expected = ImportProblem::class) fun rejectTruncatedEspList() {
        StationFile.read(ByteArrayInputStream(byteArrayOf(0x32, 0x44, 0x53, 0x52, 1, 5, 0)))
    }

    @Test fun mergeKeepsExistingNamesAndSkipsDuplicates() {
        val old = Station.custom("Edited", "HTTPS://EXAMPLE.ORG:443/stream", "")
        val parsed = StationFile.parse(
            "https://example.org/stream\nhttps://example.org/stream?alt=1\nhttps://example.org/stream?alt=1#frag"
        )
        val merge = StationFile.merge(listOf(old), parsed.stations)
        assertEquals(2, merge.duplicates)
        assertEquals("https://example.org/stream?alt=1", merge.additions.single().url)
    }

    @Test(expected = ImportProblem::class) fun rejectHlsSegments() {
        StationFile.parse("#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:5,\nhttps://test.org/segment.ts")
    }

    @Test(expected = ImportProblem::class) fun rejectBrokenJson() {
        StationFile.parse("""[{"name":""")
    }

    @Test(expected = ImportProblem::class) fun rejectOversizedInput() {
        StationFile.read(ByteArrayInputStream(ByteArray(1024 * 1024 + 1)))
    }

    @Test(expected = ImportProblem::class) fun rejectNonUtf8() {
        StationFile.read(ByteArrayInputStream(byteArrayOf((-1).toByte())))
    }
}
