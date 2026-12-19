package io.github.abukarenko.androidradio

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

data class Station(
    val id: String,
    val name: String,
    val url: String,
    val group: String = "",
    val origin: String = "",
    val genres: List<String> = parseGenres(group),
    val rating: Int = 0,
    val description: String = ""
) {
    companion object {
        fun custom(name: String, url: String, group: String, id: String = UUID.randomUUID().toString()) =
            Station(id, name.trim(), url.trim(), group.trim())
    }
}

internal val defaultStations = listOf(
    Station("groove", "SomaFM Groove Salad", "https://ice1.somafm.com/groovesalad-128-mp3", "Ambient", "WebStream"),
    Station("drone", "SomaFM Drone Zone", "https://ice1.somafm.com/dronezone-128-mp3", "Ambient", "WebStream"),
    Station("roots", "American Roots", "http://stream.americanrootsradio.com:3035/stream", "Roots", "ESP Zero Radio"),
    Station("nrj", "NRJ", "https://streaming.nrjaudio.fm/ouvfydoarp52", "Pop", "ESP Zero Radio"),
    Station("ogg-sample", "OGG Stream", "http://149.3.104.166:8000/stream.ogg", "", "ESP Zero Radio")
)

internal class StationStore(context: Context) {
    val prefs = context.getSharedPreferences("androidradio", Context.MODE_PRIVATE)
    var sort: StationSort
        get() = prefs.getString("station_sort", null)?.let { stored ->
            StationSort.entries.firstOrNull { it.name == stored }
        } ?: StationSort.ORIGINAL
        set(value) { prefs.edit().putString("station_sort", value.name).apply() }

    var genreFilter: String?
        get() = prefs.getString("station_genre_filter", null)
        set(value) { prefs.edit().putString("station_genre_filter", value).apply() }

    fun load(): List<Station> {
        val raw = prefs.getString("stations", null) ?: return defaultStations
        return runCatching {
            val json = JSONArray(raw)
            List(json.length()) { i -> decodeStoredStation(json.getJSONObject(i)) }
        }.getOrElse { defaultStations }
    }

    fun save(stations: List<Station>) {
        val json = JSONArray()
        for (station in stations) json.put(encodeStation(station))
        prefs.edit().putString("stations", json.toString()).apply()
    }
}

internal fun webUri(value: String?): URI? {
    if (value.isNullOrBlank()) return null
    return runCatching { URI(value.trim()) }.getOrNull()?.takeIf {
        it.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
            !it.host.isNullOrBlank() && it.userInfo == null && (it.port == -1 || it.port in 1..65535)
    }
}

internal data class Resolved(val url: String, val hls: Boolean)
internal fun pathExtension(uri: URI) = uri.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
internal fun parsePlaylist(text: String, address: URI): Resolved? {
    val lines = text.trimStart('\uFEFF').lineSequence().map(String::trim).filter(String::isNotBlank).toList()
    if (lines.any { it.startsWith("#EXT-X-", true) }) return Resolved(address.toASCIIString(), true)
    val pls = lines.any { it.equals("[playlist]", true) } || pathExtension(address) == "pls"
    val files = if (pls) {
        lines.mapNotNull { row ->
            Regex("""^File(\d+)\s*=\s*(.+)$""", RegexOption.IGNORE_CASE).matchEntire(row)?.let {
                (it.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE) to it.groupValues[2]
            }
        }.sortedBy { it.first }.map { it.second }
    } else lines.filterNot { it.startsWith('#') || it.startsWith(';') }
    return files.firstNotNullOfOrNull {
        runCatching { address.resolve(it.trim()).toString() }.getOrNull()?.let(::webUri)?.let { uri ->
            Resolved(uri.toASCIIString(), pathExtension(uri) == "m3u8")
        }
    }
}

internal data class Track(val title: String, val artist: String = "", val artwork: String? = null) {
    val label get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" · ")
}

internal fun trackFromTitle(value: String?, cover: String? = null): Track? {
    val text = value.orEmpty().trim { it.isWhitespace() || it == '\u0000' }.take(280)
    if (text.isBlank()) return null
    val parts = text.split(Regex("""\s+[-–—]\s+"""), limit = 2)
    return if (parts.size == 2 && parts.all { it.isNotBlank() }) Track(parts[1].trim(), parts[0].trim(), cover)
    else Track(text, artwork = cover)
}

internal fun attribute(raw: String, names: String): String? {
    val pattern = Regex("""(?i)(?:^|[;,\s])(?:$names)\s*=\s*(?:"([^"]*)"|'(.*?)'(?=\s*(?:;|,|$))|([^,;\s]+))""")
    val match = pattern.find(raw.replace("\\\"", "\"").trimEnd('\u0000')) ?: return null
    return match.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim()
}

internal fun icyTrack(raw: String, fallbackTitle: String?, streamUrl: String?): Track? {
    val image = attribute(raw, "coverarturl|albumarturl|artworkurl|imageurl")
    val cover = webUri(image)?.toASCIIString() ?: webUri(streamUrl)?.takeIf {
        pathExtension(it) in setOf("jpg", "jpeg", "png", "webp")
    }?.toASCIIString()
    return trackFromTitle(attribute(raw, "streamtitle") ?: fallbackTitle, cover)
}

internal fun hlsTrack(text: String): Track? {
    for (line in text.lineSequence().filter { it.startsWith("#EXTINF:", true) }.toList().asReversed()) {
        val title = attribute(line, "title") ?: continue
        val artist = attribute(line, "artist").orEmpty()
        val artwork = webUri(attribute(line, "amgartworkurl|artworkurl|imageurl"))?.toASCIIString()
        if (artist.isBlank()) return trackFromTitle(title, artwork)
        return Track(title.take(280), artist.take(160), artwork)
    }
    return null
}

internal fun retryDelayMillis(attempt: Int): Long = listOf(1L, 2L, 4L, 8L, 16L, 30L)[attempt.coerceIn(0, 5)] * 1000L

internal data class NetText(val body: String, val address: URI)

internal object RadioNet {
    suspend fun read(url: String, maxBytes: Int = 192 * 1024): NetText = withContext(Dispatchers.IO) {
        var current = webUri(url) ?: throw IOException("Некорректный адрес")
        repeat(6) {
            val c = URL(current.toASCIIString()).openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 5_000
                c.readTimeout = 6_000
                c.setRequestProperty("User-Agent", "AndroidRadio/1.0")
                val status = c.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location") ?: throw IOException("Пустой редирект")
                    val next = webUri(current.resolve(loc).toString()) ?: throw IOException("Некорректный редирект")
                    if (url.startsWith("https://", true) && next.scheme.equals("http", true))
                        throw IOException("Небезопасный редирект")
                    current = next
                } else {
                    if (status !in 200..299) throw IOException("HTTP $status")
                    if (c.contentLength > maxBytes) throw IOException("Ответ слишком большой")
                    val out = ByteArrayOutputStream()
                    c.inputStream.use { input ->
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (out.size() + n > maxBytes) throw IOException("Ответ слишком большой")
                            out.write(buffer, 0, n)
                        }
                    }
                    return@withContext NetText(out.toByteArray().toString(Charsets.UTF_8), current)
                }
            } finally {
                c.disconnect()
            }
        }
        throw IOException("Слишком много редиректов")
    }

    suspend fun resolve(raw: String): Resolved {
        var uri = webUri(raw) ?: throw IOException("Некорректный адрес")
        repeat(4) {
            val ext = pathExtension(uri)
            if (ext !in setOf("m3u", "pls", "m3u8")) return Resolved(uri.toASCIIString(), false)
            if (ext == "m3u8") return Resolved(uri.toASCIIString(), true)
            val result = read(uri.toASCIIString())
            val next = parsePlaylist(result.body, result.address) ?: throw IOException("В плейлисте нет потока")
            if (next.hls) return next
            uri = webUri(next.url) ?: throw IOException("Некорректный адрес")
        }
        throw IOException("Слишком много вложенных плейлистов")
    }

    suspend fun artwork(track: Track): String? {
        val term = URLEncoder.encode("${track.artist} ${track.title}".trim(), "UTF-8")
        val body = read("https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=8").body
        return bestArtwork(body, track)
    }
}

internal fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
    .lowercase(Locale.ROOT).replace(Regex("""\p{M}+"""), "")
    .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

internal fun bestArtwork(json: String, track: Track): String? {
    val results = JSONObject(json).optJSONArray("results") ?: return null
    val title = normalize(track.title)
    val artist = normalize(track.artist)
    if (title.isBlank()) return null
    fun agrees(a: String, b: String): Boolean = a == b ||
        (a.length >= 4 && b.length >= 4 && (" $b " in " $a " || " $a " in " $b "))
    for (i in 0 until results.length()) {
        val item = results.optJSONObject(i) ?: continue
        if (!agrees(title, normalize(item.optString("trackName")))) continue
        if (artist.isNotBlank() && !agrees(artist, normalize(item.optString("artistName")))) continue
        val cover = webUri(item.optString("artworkUrl100"))?.takeIf { it.scheme.equals("https", true) } ?: continue
        return cover.toASCIIString()
    }
    return null
}
