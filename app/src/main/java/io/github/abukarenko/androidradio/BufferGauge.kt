package io.github.abukarenko.androidradio

import kotlinx.coroutines.flow.MutableStateFlow

// A fixed, comparable time scale for internet radio (not a percentage of
// an infinite stream or of ExoPlayer's adaptive buffer capacity).
internal const val BUFFER_TARGET_MS = 30_000L
internal const val BUFFER_SEGMENTS = 10

internal data class BufferReading(val stationId: String? = null, val milliseconds: Long? = null)
internal val radioBuffer = MutableStateFlow(BufferReading())

internal fun visibleBufferMs(
    reading: BufferReading, stationId: String?, playingId: String?,
    requested: Boolean, opening: Boolean
): Long? = when {
    opening && stationId != null -> 0L
    !requested || stationId == null || stationId != playingId || stationId != reading.stationId -> null
    else -> reading.milliseconds?.takeIf { it >= 0L }
}

internal fun bufferSegments(ms: Long?): Int {
    val value = ms?.coerceIn(0L, BUFFER_TARGET_MS) ?: 0L
    val segment = BUFFER_TARGET_MS / BUFFER_SEGMENTS
    return ((value + segment - 1) / segment).toInt()
}

internal fun bufferLabel(ms: Long?): String = when {
    ms == null || ms < 0 -> "–"
    ms >= 100_000L -> "99+с"
    else -> "${ms / 1000}с"
}

internal fun bufferDescription(ms: Long?): String = if (ms == null || ms < 0) {
    "Нет данных о запасе"
} else {
    "${ms / 1000} с аудио; шкала до ${BUFFER_TARGET_MS / 1000} с"
}
