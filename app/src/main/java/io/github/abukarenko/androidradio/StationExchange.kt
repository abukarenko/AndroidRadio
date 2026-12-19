package io.github.abukarenko.androidradio

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.UUID

internal enum class ExchangeFormat(val fileName: String, val label: String) {
    NATIVE("androidradio-stations.json", "AndroidRadio: станции и оценки"),
    WEBSTREAM_LIST("playlist.json", "WebStream: playlist.json"),
    WEBSTREAM_RATINGS("url-ratings.json", "WebStream: url-ratings.json")
}

internal data class ExchangeImport(
    val stations: List<Station> = emptyList(),
    val ratings: Map<String, Int> = emptyMap(),
    val invalid: Int = 0
)

internal data class ExchangeResult(
    val stations: List<Station>,
    val added: Int,
    val updated: Int,
    val duplicates: Int,
    val invalid: Int,
    val unmatchedRatings: Int
)

internal object StationExchange {
    private const val maxBytes = 1024 * 1024
    private const val maxRecords = 5000
    private const val nativeFormat = "AndroidRadioStations"
    private const val genreMarker = "\nЖанры AndroidRadio: "
    private val knownGenres = setOf(
        "ambient", "jazz", "pop", "rock", "classical", "blues", "electronic", "folk", "country",
        "roots", "news", "talk", "hip hop", "hip-hop", "reggae", "soul", "metal", "indie",
        "chillout", "lounge", "dance", "house", "trance", "techno", "disco", "retro", "oldies",
        "эмбиент", "джаз", "рок", "поп", "классика", "новости", "электроника", "блюз", "диско"
    )

    fun read(input: InputStream): ExchangeImport {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            if (bytes.size() + count > maxBytes) throw ImportProblem("Файл больше 1 МБ.")
            bytes.write(chunk, 0, count)
        }
        val data = bytes.toByteArray()
        // Binary files from ESP Zero Radio and legacy text/M3U retain the existing parser.
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString().removePrefix("\uFEFF").trim()
        } catch (_: CharacterCodingException) {
            null
        }
        if (text == null || !(text.startsWith('{') || text.startsWith('['))) {
            val old = StationFile.read(ByteArrayInputStream(data))
            return ExchangeImport(stations = old.stations, invalid = old.invalid)
        }
        try {
            val tokener = JSONTokener(text)
            val root = tokener.nextValue()
            if (tokener.nextClean() != '\u0000') throw JSONException("Trailing data")
            return when (root) {
                is JSONArray -> readStations(root, false)
                is JSONObject -> {
                    val format = root.optString("format")
                    when {
                        format == nativeFormat && root.optInt("version", -1) != 1 ->
                            throw ImportProblem("Эта версия файла AndroidRadio не поддерживается.")
                        format == nativeFormat -> readStations(root.getJSONArray("stations"), true)
                        format.isNotBlank() -> throw ImportProblem("Неизвестный формат списка.")
                        root.has("stations") -> readStations(root.getJSONArray("stations"), false)
                        else -> readRatings(root)
                    }
                }
                else -> throw JSONException("Expected a JSON object or list")
            }
        } catch (_: JSONException) {
            throw ImportProblem("Некорректный файл JSON.")
        }
    }

    private fun readStations(list: JSONArray, native: Boolean): ExchangeImport {
        if (list.length() > maxRecords) throw ImportProblem("В одном файле может быть до 5000 записей.")
        val result = mutableListOf<Station>()
        var invalid = 0
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i)
            val address = item?.cleanString("url").orEmpty().ifBlank { item?.cleanString("StreamUrl").orEmpty() }
            val uri = webUri(address)
            if (item == null || uri == null || address.length > 8192) {
                invalid++
                continue
            }
            val name = item.cleanString("name").ifBlank { item.cleanString("Name") }.ifBlank { uri.host }.take(160)
            val rawDescription = item.cleanString("description").ifBlank { item.cleanString("Description") }
            val markerIndex = if (!native) ("\n" + rawDescription).lastIndexOf(genreMarker) else -1
            val descriptionWithPrefix = "\n" + rawDescription
            val description = if (markerIndex >= 0) descriptionWithPrefix.substring(0, markerIndex).trim() else rawDescription
            val explicit = item.optJSONArray("genres") ?: item.optJSONArray("Genres")
            val groups = when {
                explicit != null -> normalizeGenres(
                    (0 until minOf(explicit.length(), 30)).mapNotNull {
                        (explicit.opt(it) as? String)?.take(100)
                    }
                )
                markerIndex >= 0 -> parseGenres(descriptionWithPrefix.substring(markerIndex + genreMarker.length))
                item.cleanString("group").isNotBlank() -> parseGenres(item.cleanString("group"))
                !native && item.has("StreamUrl") -> normalizeGenres(
                    parseGenres(description.replace(" · ", ", ")).filter { it.lowercase(Locale.ROOT) in knownGenres }
                )
                else -> emptyList()
            }.take(30)
            val rating = readRating(item.opt("rating") ?: item.opt("Rating")) ?: 0
            val id = if (native) item.cleanString("id").takeIf { it.length in 1..160 } else null
            result += Station(id = id ?: UUID.randomUUID().toString(), name = name, url = uri.toASCIIString(),
                group = groups.joinToString(", "), origin = if (native) item.cleanString("origin").take(80) else "",
                genres = groups, rating = rating, description = description.take(1500))
        }
        return ExchangeImport(stations = result, invalid = invalid)
    }

    private fun readRatings(root: JSONObject): ExchangeImport {
        if (root.length() > maxRecords) throw ImportProblem("В одном файле может быть до 5000 оценок.")
        val ratings = linkedMapOf<String, Int>()
        var invalid = 0
        for (address in root.keys()) {
            val rating = readRating(root.opt(address))
            if (rating == null || rating !in 1..5 || webUri(address) == null || address.length > 8192) invalid++
            else ratings[StationFile.key(address)] = rating
        }
        return ExchangeImport(ratings = ratings, invalid = invalid)
    }

    private fun readRating(value: Any?): Int? = (value as? Number)?.let {
        it.toInt().takeIf { integer -> integer in 0..5 && integer.toDouble() == it.toDouble() }
    }

    fun apply(existing: List<Station>, imported: ExchangeImport): ExchangeResult {
        val stations = existing.toMutableList()
        val originalCount = existing.size
        val indexes = linkedMapOf<String, Int>()
        val ids = existing.mapTo(HashSet()) { it.id }
        stations.forEachIndexed { i, station -> indexes.putIfAbsent(StationFile.key(station.url), i) }
        val touchedExisting = HashSet<Int>()
        var duplicates = 0
        for (candidate in imported.stations) {
            val key = StationFile.key(candidate.url)
            val index = indexes[key]
            if (index == null) {
                var id = candidate.id
                while (!ids.add(id)) id = UUID.randomUUID().toString()
                indexes[key] = stations.size
                stations += candidate.copy(id = id)
                continue
            }
            duplicates++
            val current = stations[index]
            // Keep local title/edit and existing rating, but recover missing metadata.
            val genres = normalizeGenres(current.genres + candidate.genres)
            val next = current.copy(group = genres.joinToString(", "), genres = genres,
                rating = if (current.rating == 0) candidate.rating else current.rating,
                description = current.description.ifBlank { candidate.description })
            if (next != current) {
                stations[index] = next
                if (index < originalCount) touchedExisting += index
            }
        }
        val relaxed = indexes.keys.groupBy { it.lowercase(Locale.ROOT) }
        var unmatched = 0
        for ((key, rating) in imported.ratings) {
            // WebStream compares entire normalized keys ignoring case; don't match ambiguous HTTP paths.
            val index = indexes[key] ?: relaxed[key.lowercase(Locale.ROOT)]?.singleOrNull()?.let(indexes::get)
            if (index == null) unmatched++
            else if (stations[index].rating != rating) {
                stations[index] = stations[index].copy(rating = rating)
                if (index < originalCount) touchedExisting += index
            }
        }
        return ExchangeResult(stations, stations.size - originalCount, touchedExisting.size,
            duplicates, imported.invalid, unmatched)
    }

    fun write(output: OutputStream, stations: List<Station>, format: ExchangeFormat) {
        if (stations.size > maxRecords) throw ImportProblem("В одном файле может быть до 5000 станций.")
        val json = when (format) {
            ExchangeFormat.NATIVE -> JSONObject().put("format", nativeFormat).put("version", 1)
                .put("stations", JSONArray().apply { stations.forEach { put(encodeStation(it)) } }).toString(2)
            ExchangeFormat.WEBSTREAM_LIST -> JSONArray().apply {
                for (station in stations) {
                    val description = if (station.genres.isEmpty()) station.description else
                        (station.description.trimEnd() + genreMarker + station.genres.joinToString(", ")).trimStart()
                    put(JSONObject().put("Name", station.name).put("Description", description)
                        .put("StreamUrl", station.url).put("PlayedAt", JSONObject.NULL))
                }
            }.toString(2)
            ExchangeFormat.WEBSTREAM_RATINGS -> JSONObject().apply {
                for (station in stations) if (station.rating in 1..5) {
                    put(StationFile.key(station.url), station.rating)
                }
            }.toString(2)
        }
        val bytes = (json + "\n").toByteArray(Charsets.UTF_8)
        if (bytes.size > maxBytes) throw ImportProblem("Список превышает 1 МБ.")
        output.write(bytes)
    }

    private fun JSONObject.cleanString(name: String): String = (opt(name) as? String)?.trim().orEmpty()
}
