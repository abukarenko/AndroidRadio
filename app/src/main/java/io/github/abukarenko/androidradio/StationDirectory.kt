package io.github.abukarenko.androidradio

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale

internal enum class DirectoryField(val key: String, val label: String) {
    NAME("name", "Название"),
    TAG("tag", "Жанр"),
    COUNTRY("country", "Страна")
}

internal data class DirectoryStation(val station: Station, val details: String)

internal object StationDirectory {
    private val mirrors = listOf("de1.api.radio-browser.info", "de2.api.radio-browser.info", "nl1.api.radio-browser.info")
    internal fun request(host: String, query: String, field: DirectoryField): String {
        val text = query.trim().take(120)
        val countryCode = field == DirectoryField.COUNTRY && text.matches(Regex("[a-zA-Z]{2}"))
        val key = if (countryCode) "countrycode" else field.key
        val value = URLEncoder.encode(if (countryCode) text.uppercase(Locale.ROOT) else text, "UTF-8")
        return "https://$host/json/stations/search?$key=$value&hidebroken=true&limit=40&order=votes&reverse=true"
    }

    suspend fun search(query: String, field: DirectoryField): List<DirectoryStation> {
        if (query.isBlank()) return emptyList()
        for (host in mirrors) {
            try {
                return parse(RadioNet.read(request(host, query, field), 256 * 1024).body)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                // Try the next public HTTPS mirror.
            } catch (_: JSONException) {
                // A mirror may be temporarily serving an error page.
            }
        }
        throw IOException("Каталог временно недоступен")
    }

    internal fun parse(body: String): List<DirectoryStation> {
        val items = JSONArray(body)
        val results = ArrayList<DirectoryStation>()
        for (i in 0 until minOf(items.length(), 40)) {
            val item = items.optJSONObject(i) ?: continue
            val uri = webUri(item.optString("url_resolved")) ?: webUri(item.optString("url")) ?: continue
            val name = item.optString("name").trim().ifBlank { uri.host }.take(160)
            val genres = normalizeGenres(item.optString("tags").split(',').map { it.take(100) }).take(8)
            val group = genres.take(3).joinToString(", ").take(100)
            val details = listOf(item.optString("country").take(64), item.optString("codec").take(16),
                item.optInt("bitrate").takeIf { it > 0 }?.let { "$it кбит/с" }.orEmpty(), group)
                .filter(String::isNotBlank).joinToString(" · ")
            results += DirectoryStation(Station.custom(name, uri.toASCIIString(), group).copy(genres = genres), details)
        }
        val seen = HashSet<String>()
        return results.filter { seen.add(StationFile.key(it.station.url)) }
    }
}
