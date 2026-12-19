package io.github.abukarenko.androidradio

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RadioDataTest {
    @Test fun validatesHttpAddresses() {
        assertNotNull(webUri(" https://radio.example:8080/live?a=1 "))
        assertNotNull(webUri("http://149.3.104.166:8000/stream.ogg"))
        listOf("file:///tmp/a", "http://user:pass@radio.example/live", "http:/", "radio.example", "http://example.com:80000").forEach {
            assertNull(it, webUri(it))
        }
    }
    @Test fun handlesIcyCoverAndApostrophe() {
        val raw = "StreamTitle='Guns N' Roses - Sweet Child O’ Mine';CoverArtURL='https://covers.example/image?id=4';"
        assertEquals(Track("Sweet Child O’ Mine", "Guns N' Roses", "https://covers.example/image?id=4"), icyTrack(raw, null, null))
    }
    @Test fun hasStreamUrlImageFallbackButNotStationPage() {
        assertEquals("https://host.example/cover.PNG?q=1", icyTrack("", "Song", "https://host.example/cover.PNG?q=1")?.artwork)
        assertNull(icyTrack("", "Song", "https://host.example/radio")?.artwork)
    }
    @Test fun normalizesSeparatorsWithoutChangingWords() {
        assertEquals(Track("Song - Broadcast Mix", "Artist"), trackFromTitle("Artist — Song - Broadcast Mix"))
        assertNull(trackFromTitle(" \u0000 "))
    }
    @Test fun handlesHlsMetadataWithEscapedQuotesAndLatestTrack() {
        val hls = """
            #EXTM3U
            #EXTINF:6, title="Old", artist="Artist"
            x.ts
            #EXTINF:6, title=\"New\", artist=\"Artist\", amgArtworkURL=\"https://example.com/cover.jpg\"
            y.ts
        """.trimIndent()
        assertEquals(Track("New", "Artist", "https://example.com/cover.jpg"), hlsTrack(hls))
    }
    @Test fun keepsAnHlsManifestInsteadOfPlayingASegment() {
        val url = URI("https://example.com/live.m3u")
        val input = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:7,\nfirst.ts"
        assertEquals(Resolved(url.toString(), true), parsePlaylist(input, url))
    }
    @Test fun readsM3uAndPlsAndHonorsFileOrder() {
        val m3u = "\uFEFF#EXTM3U\n#EXTINF:-1, Radio\n../live"
        assertEquals(Resolved("https://example.com/live", false), parsePlaylist(m3u, URI("https://example.com/a/list.m3u")))
        assertEquals(Resolved("https://example.com/one", false),
            parsePlaylist("[playlist]\nFile2=/two\nTitle1=News\nFile1=/one", URI("https://example.com/list.pls")))
    }
    @Test fun selectsMatchingArtworkNotFirstUnrelatedResult() {
        val data = """{"results":[
            {"trackName":"Other","artistName":"A","artworkUrl100":"https://example.com/wrong"},
            {"trackName":"Café Song","artistName":"Other","artworkUrl100":"https://example.com/wrong"},
            {"trackName":"Cafe Song","artistName":"Artíst","artworkUrl100":"https://example.com/right"}
        ]}"""
        assertEquals("https://example.com/right", bestArtwork(data, Track("Café Song", "Artist")))
        assertNull(bestArtwork(data, Track("Other title", "Artist")))
    }
    @Test fun rejectsUnsafeCoverSchemes() {
        val data = """{"results":[{"trackName":"Song","artistName":"Artist","artworkUrl100":"http://example.com/art"}]}"""
        assertNull(bestArtwork(data, Track("Song", "Artist")))
    }
    @Test fun reconnectionBackoffIsBounded() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L),
            (0..6).map(::retryDelayMillis))
    }
    @Test fun realHttpPlaylistRedirectAndByteCap() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                try {
                    while (!server.isClosed) server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().orEmpty().split(' ').getOrNull(1)
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                        val body = "#EXTM3U\n../live.mp3"
                        val reply = if (path == "/radio.m3u")
                            "HTTP/1.1 302 Found\r\nLocation: /alt/list.m3u\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        socket.getOutputStream().write(reply.toByteArray())
                    }
                } catch (_: java.net.SocketException) { /* Server closed at end of test. */ }
            }
            val root = "http://127.0.0.1:${server.localPort}"
            assertEquals(Resolved("$root/live.mp3", false), RadioNet.resolve("$root/radio.m3u"))
            assertTrue(runCatching { RadioNet.read("$root/alt/list.m3u", 4) }.isFailure)
        }
    }
}
