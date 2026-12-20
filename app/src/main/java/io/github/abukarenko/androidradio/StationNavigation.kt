package io.github.abukarenko.androidradio

/** The caller supplies the saved sort order and genre filter, excluding transient search text. */
internal fun <T> adjacentItem(items: List<T>, index: Int, next: Boolean): T? {
    if (items.isEmpty()) return null
    if (index !in items.indices) return if (next) items.first() else items.last()
    if (items.size == 1) return null
    return items[Math.floorMod(index + if (next) 1 else -1, items.size)]
}

internal fun adjacentStation(stations: List<Station>, currentId: String?, next: Boolean): Station? =
    adjacentItem(stations, stations.indexOfFirst { it.id == currentId }, next)
