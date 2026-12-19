package io.github.abukarenko.androidradio

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.extractor.metadata.id3.ApicFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class OnAir(
    val stationId: String? = null,
    val track: Track? = null,
    val cover: Any? = null,
    val message: String? = null
)
internal val onAir = MutableStateFlow(OnAir())

@UnstableApi
class RadioService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private lateinit var store: StationStore
    private var session: MediaSession? = null
    private var retryJob: Job? = null
    private var stableJob: Job? = null
    private var coverJob: Job? = null
    private var hlsJob: Job? = null
    private var retryCount = 0
    private var coverSerial = 0
    private var current: Track? = null
    private val artCache = object : LinkedHashMap<String, String?>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > 80
    }

    override fun onCreate() {
        super.onCreate()
        store = StationStore(this)
        val http = DefaultHttpDataSource.Factory().setUserAgent("AndroidRadio/1.0")
            .setConnectTimeoutMs(7_000).setReadTimeoutMs(12_000).setAllowCrossProtocolRedirects(true)
        val sources = DefaultMediaSourceFactory(this).setDataSourceFactory(http)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        player = ExoPlayer.Builder(this).setMediaSourceFactory(sources).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
            volume = store.prefs.getFloat("volume", 1f).coerceIn(0f, 1f)
            addListener(events)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setSessionActivity(open).setCallback(object : MediaSession.Callback {
            override fun onAddMediaItems(
                mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>
            ): ListenableFuture<List<MediaItem>> {
                return Futures.immediateFuture(mediaItems.mapNotNull { item ->
                    val address = webUri((item.requestMetadata.mediaUri ?: item.localConfiguration?.uri)?.toString())
                        ?: return@mapNotNull null
                    item.buildUpon().setUri(Uri.parse(address.toASCIIString())).apply {
                        if (item.mediaMetadata.extras?.getString("hlsPlaylist") != null) setMimeType(MimeTypes.APPLICATION_M3U8)
                    }.build()
                })
            }
        }).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    private val events = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            retryJob?.cancel()
            stableJob?.cancel()
            coverJob?.cancel()
            hlsJob?.cancel()
            retryCount = 0
            coverSerial++
            current = null
            onAir.value = OnAir(mediaItem?.mediaId)
            if (mediaItem != null) store.prefs.edit().putString("last_station", mediaItem.mediaId).apply()
            val playlist = mediaItem?.mediaMetadata?.extras?.getString("hlsPlaylist")
            if (playlist != null) {
                val id = mediaItem.mediaId
                hlsJob = scope.launch {
                    var mediaUrl: String = playlist
                    while (isActive) {
                        if (player.currentMediaItem?.mediaId != id) break
                        if (player.playWhenReady && player.playbackState == Player.STATE_READY) {
                            try {
                                val response = RadioNet.read(mediaUrl)
                                val lines = response.body.lineSequence().map(String::trim).toList()
                                val child = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:", true) }
                                if (child >= 0) {
                                    val relative = lines.drop(child + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                                    val next = relative?.let { webUri(response.address.resolve(it).toString()) }
                                    if (next != null && next.toString() != mediaUrl &&
                                        (response.address.scheme != "https" || next.scheme == "https")) {
                                        mediaUrl = next.toASCIIString()
                                        delay(350)
                                        continue
                                    }
                                }
                                if (isActive && player.currentMediaItem?.mediaId == id) {
                                    hlsTrack(response.body)?.let { showTrack(it) }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) { /* Metadata must never stop audio. */ }
                        }
                        delay(8_000)
                    }
                }
            }
        }
        override fun onVolumeChanged(volume: Float) {
            store.prefs.edit().putFloat("volume", volume).apply()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                retryJob?.cancel()
                onAir.update { it.copy(message = null) }
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            stableJob?.cancel()
            if (isPlaying) {
                retryJob?.cancel()
                onAir.update { it.copy(message = null) }
                stableJob = scope.launch {
                    delay(10_000)
                    if (player.isPlaying) retryCount = 0
                }
            }
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && player.playWhenReady) retry("Поток завершился", true)
        }
        override fun onPlayerError(error: PlaybackException) {
            when (error.errorCode) {
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> {
                    retryJob?.cancel()
                    onAir.update { it.copy(message = "Формат потока не поддерживается") }
                }
                else -> retry("Связь прервалась", false)
            }
        }
        override fun onMetadata(metadata: Metadata) {
            var id3Title: String? = null
            var id3Artist: String? = null
            var embedded: ByteArray? = null
            for (i in 0 until metadata.length()) {
                when (val entry = metadata[i]) {
                    is IcyInfo -> icyTrack(entry.rawMetadata.toString(Charsets.UTF_8), entry.title, entry.url)
                        ?.let { showTrack(it) }
                    is ApicFrame -> if (entry.pictureData.size in 1..512_000) embedded = entry.pictureData
                    is TextInformationFrame -> when (entry.id) {
                        "TIT2", "TT2" -> id3Title = entry.values.firstOrNull()
                        "TPE1", "TP1" -> id3Artist = entry.values.firstOrNull()
                        "TXXX" -> if (entry.description.equals("StreamTitle", true)) id3Title = entry.values.firstOrNull()
                    }
                }
            }
            val title = id3Title?.trim()?.take(280)
            if (!title.isNullOrBlank()) {
                val artist = id3Artist?.trim()?.take(160).orEmpty()
                val track = if (artist.isBlank()) trackFromTitle(title) else Track(title, artist)
                if (track != null) showTrack(track, embedded)
            } else if (embedded != null) {
                current?.let { showTrack(it, embedded) }
            }
        }
    }

    private fun retry(reason: String, ended: Boolean) {
        val item = player.currentMediaItem ?: return
        if (!player.playWhenReady) return
        retryJob?.cancel()
        val wait = retryDelayMillis(retryCount)
        retryCount = (retryCount + 1).coerceAtMost(5)
        onAir.update { it.copy(message = "$reason. Повтор через ${wait / 1000} с") }
        retryJob = scope.launch {
            delay(wait)
            if (!player.playWhenReady || player.currentMediaItem?.mediaId != item.mediaId) return@launch
            onAir.update { it.copy(message = "Переподключение…") }
            if (ended) player.seekToDefaultPosition()
            player.prepare()
        }
    }

    private fun showTrack(track: Track, embedded: ByteArray? = null) {
        val previous = current
        val sameSong = previous != null && previous.title == track.title && previous.artist == track.artist
        if (sameSong && embedded == null && (track.artwork == null || track.artwork == previous?.artwork)) return
        current = track
        coverJob?.cancel()
        val serial = ++coverSerial
        onAir.update { it.copy(track = track, cover = embedded ?: track.artwork) }
        if (embedded != null || track.artwork != null || !store.prefs.getBoolean("online_art", true)) return
        // Avoid asking the external artwork service about generic station names and announcements.
        if (track.artist.isBlank()) return
        val key = normalize(track.label)
        if (artCache.containsKey(key)) {
            onAir.update { it.copy(cover = artCache[key]) }
            return
        }
        coverJob = scope.launch {
            delay(800)
            try {
                val art = RadioNet.artwork(track)
                if (isActive && serial == coverSerial) {
                    artCache[key] = art
                    onAir.update { it.copy(cover = art) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { /* Cover provider is optional. */ }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session?.release()
        session = null
        player.release()
        onAir.value = OnAir()
        super.onDestroy()
    }
}
