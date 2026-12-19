package io.github.abukarenko.androidradio

import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

internal const val UNDEFINED_GENRE = "Не определён"

internal enum class StationSort(val label: String) {
    ORIGINAL("Исходный порядок"),
    NAME_ASC("По названию: А–Я"),
    NAME_DESC("По названию: Я–А"),
    GENRE("По жанру"),
    RATING_ASC("По рейтингу: сначала низкий"),
    RATING_DESC("По рейтингу: сначала высокий")
}

private val genreSeparators = Regex("[,;·\\n\\r]+")
private val repeatedWhitespace = Regex("\\s+")
private fun alphabet() = Collator.getInstance(Locale.forLanguageTag("ru-RU")).apply {
    strength = Collator.SECONDARY
    decomposition = Collator.CANONICAL_DECOMPOSITION
}
private fun lookupKey(text: String): String =
    Normalizer.normalize(text.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

internal fun normalizeGenres(values: Iterable<String>): List<String> {
    val seen = HashSet<String>()
    return values.mapNotNull { raw ->
        val genre = Normalizer.normalize(
            raw.trim().replace(repeatedWhitespace, " "), Normalizer.Form.NFC
        )
        val key = lookupKey(genre)
        genre.takeIf { it.isNotEmpty() && key != lookupKey(UNDEFINED_GENRE) && seen.add(key) }
    }
}

internal fun parseGenres(text: String): List<String> = normalizeGenres(text.split(genreSeparators))

internal fun ratingAfterStarTap(current: Int, tapped: Int): Int = when {
    tapped !in 0..5 -> current.coerceIn(0, 5)
    tapped == current && tapped > 0 -> tapped - 1
    else -> tapped
}

internal fun stationGenres(stations: List<Station>): List<String> {
    val labels = normalizeGenres(stations.flatMap(Station::genres))
    val collator = alphabet()
    val sorted = labels.sortedWith(compareBy(collator) { it })
    return if (stations.any { it.genres.isEmpty() }) sorted + UNDEFINED_GENRE else sorted
}

internal fun displayStations(
    stations: List<Station>, query: String, genre: String?, sort: StationSort
): List<Station> {
    val search = lookupKey(query)
    val filterGenre = genre?.let(::lookupKey)?.takeIf(String::isNotEmpty)
    val filtered = stations.filter { station ->
        val matchesGenre = when (filterGenre) {
            null -> true
            lookupKey(UNDEFINED_GENRE) -> station.genres.isEmpty()
            else -> station.genres.any { lookupKey(it) == filterGenre }
        }
        matchesGenre && (search.isEmpty() || lookupKey(station.name).contains(search) ||
            station.genres.any { lookupKey(it).contains(search) })
    }
    val collator = alphabet()
    val byName = compareBy<Station, String>(collator) { it.name }
    val byGenre = compareBy<Station> { it.genres.isEmpty() }
        .thenBy(collator) { it.genres.firstOrNull().orEmpty() }
        .then(byName)
    val byRating = compareBy<Station> { it.rating }
    return when (sort) {
        StationSort.ORIGINAL -> filtered
        StationSort.NAME_ASC -> filtered.sortedWith(byName)
        StationSort.NAME_DESC -> filtered.sortedWith(byName.reversed())
        StationSort.GENRE -> filtered.sortedWith(byGenre)
        StationSort.RATING_ASC -> filtered.sortedWith(byRating)
        StationSort.RATING_DESC -> filtered.sortedWith(byRating.reversed())
    }
}

internal fun encodeStation(station: Station): JSONObject = JSONObject()
    .put("id", station.id)
    .put("name", station.name)
    .put("url", station.url)
    .put("group", normalizeGenres(station.genres).joinToString(", "))
    .put("origin", station.origin)
    .put("genres", JSONArray(normalizeGenres(station.genres)))
    .put("rating", station.rating.coerceIn(0, 5))
    .put("description", station.description)

internal fun decodeStoredStation(item: JSONObject): Station {
    val id = item.getString("id")
    val group = (item.opt("group") as? String).orEmpty()
    val pickedGenres = item.optJSONArray("genres")
    val genres = if (pickedGenres != null) {
        normalizeGenres((0 until pickedGenres.length()).mapNotNull { pickedGenres.opt(it) as? String })
    } else if (id == "ogg-sample" && group.equals("OGG", ignoreCase = true)) {
        // An older bundled entry called its codec a genre; don't show it as one.
        emptyList()
    } else {
        parseGenres(group)
    }
    return Station(
        id, item.getString("name"), item.getString("url"), group,
        (item.opt("origin") as? String).orEmpty(), genres,
        item.optInt("rating", 0).takeIf { it in 1..5 } ?: 0,
        (item.opt("description") as? String).orEmpty()
    )
}
