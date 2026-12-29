package io.github.abukarenko.androidradio

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaMetadata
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
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class OnAir(
    val stationId: String? = null,
    val track: Track? = null,
    val cover: Any? = null,
    val message: String? = null,
    val openingStationId: String? = null
)
internal val onAir = MutableStateFlow(OnAir())
internal const val PLAY_STATION = "io.github.abukarenko.androidradio.PLAY_STATION"
internal const val CANCEL_OPENING = "io.github.abukarenko.androidradio.CANCEL_OPENING"

@UnstableApi
class RadioService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private lateinit var store: StationStore
    private var session: MediaSession? = null
    private lateinit var stationPlayer: StationPlayer
    private var openingJob: Job? = null
    private var navigation = emptyList<Station>()
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            null, "stations", "station_sort", "station_genre_filter" -> refreshNavigation()
            "last_station" -> stationPlayer.refresh()
        }
    }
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
            // All station streams are network streams. Keep the network and CPU
            // available while playing/buffering even with no visible Activity.
            setWakeMode(C.WAKE_MODE_NETWORK)
            volume = store.prefs.getFloat("volume", 1f).coerceIn(0f, 1f)
            addListener(events)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Sample the backing player, not the controller's potentially stale position.
        // No periodic work while the screen is not collecting the indicator.
        scope.launch {
            radioBuffer.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { visible ->
                if (visible) {
                    try {
                        while (isActive) {
                            publishBuffer()
                            delay(500)
                        }
                    } finally {
                        radioBuffer.value = BufferReading()
                    }
                }
            }
        }
        stationPlayer = StationPlayer(player)
        refreshNavigation()
        store.prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        session = MediaSession.Builder(this, stationPlayer).setSessionActivity(open).setCallback(object : MediaSession.Callback {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                if (controller.uid != applicationInfo.uid || controller.packageName != packageName) {
                    return super.onConnect(session, controller)
                }
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(PLAY_STATION, Bundle.EMPTY))
                    .add(SessionCommand(CANCEL_OPENING, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands).build()
            }

            override fun onCustomCommand(
                session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle
            ): ListenableFuture<SessionResult> {
                if (controller.uid != applicationInfo.uid || controller.packageName != packageName) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                return when (command.customAction) {
                    PLAY_STATION -> {
                        val station = store.load().firstOrNull { it.id == args.getString("id") }
                        if (station == null) {
                            Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                        } else {
                            openStation(station)
                            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                    }
                    CANCEL_OPENING -> {
                        cancelOpening()
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    else -> super.onCustomCommand(session, controller, command, args)
                }
            }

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

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Media3's default tests isPlaying, which is false while buffering. Keep
        // the already-foreground service while the user still requests a live stream.
        // Do not restart paused/stopped playback or keep a non-foreground service alive.
        if (isPlaybackOngoing && player.playWhenReady && player.currentMediaItem != null) {
            Log.d("RadioService", "Task removed while playback requested; retaining foreground service")
            return
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun refreshNavigation() {
        navigation = displayStations(store.load(), "", store.genreFilter, store.sort)
        stationPlayer.refresh()
    }

    private fun stationFor(next: Boolean): Station? =
        adjacentStation(navigation, onAir.value.openingStationId ?: player.currentMediaItem?.mediaId
            ?: onAir.value.stationId ?: store.prefs.getString("last_station", null), next)

    private inner class StationPlayer(private val backing: Player) : ForwardingSimpleBasePlayer(backing) {
        fun refresh() = invalidateState()

        override fun getState(): State {
            val state = super.getState()
            val commands = state.availableCommands.buildUpon()
                .remove(Player.COMMAND_SEEK_TO_NEXT)
                .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            if (stationFor(true) != null) {
                commands.add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            }
            if (stationFor(false) != null) {
                commands.add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            }
            val result = state.buildUpon().setAvailableCommands(commands.build())
            val item = backing.currentMediaItem
            if (item != null) {
                val station = item.mediaMetadata.station?.toString() ?: item.mediaMetadata.title?.toString()
                val track = current.takeIf { onAir.value.stationId == item.mediaId }
                val title = track?.title?.takeIf { it.isNotBlank() } ?: station
                // Publish to the system media session (including Bluetooth AVRCP) without
                // replacing the live media item or touching the playback position.
                val metadata = backing.mediaMetadata.buildUpon()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setArtist(track?.artist?.takeIf { it.isNotBlank() })
                    .setSubtitle(track?.artist?.takeIf { it.isNotBlank() } ?: station)
                    .setAlbumTitle(station)
                    .build()
                result.setPlaylist(backing.currentTimeline, backing.currentTracks, metadata)
            }
            return result.build()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            val next = when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> true
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> false
                else -> return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
            }
            stationFor(next)?.let(::openStation)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (!playWhenReady) cancelOpening()
            return super.handleSetPlayWhenReady(playWhenReady)
        }
    }

    private fun cancelOpening() {
        openingJob?.cancel()
        openingJob = null
        onAir.update { it.copy(openingStationId = null) }
        stationPlayer.refresh()
    }

    private fun openStation(station: Station) {
        openingJob?.cancel()
        radioBuffer.value = BufferReading()
        player.pause()
        // Retain the last media item during URL resolution so the active media session
        // stays addressable by Bluetooth and notification controls between stations.
        onAir.value = OnAir(openingStationId = station.id)
        stationPlayer.refresh()
        openingJob = scope.launch {
            try {
                val source = RadioNet.resolve(station.url)
                val extras = Bundle().apply { if (source.hls) putString("hlsPlaylist", source.url) }
                val builder = MediaItem.Builder().setMediaId(station.id).setUri(Uri.parse(source.url))
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(station.name).setStation(station.name)
                        .setIsPlayable(true).setExtras(extras).build())
                if (source.hls) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                player.setMediaItem(builder.build())
                onAir.update { it.copy(openingStationId = null) }
                player.prepare()
                player.play()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                player.clearMediaItems()
                onAir.value = OnAir(stationId = station.id, message = "Не удалось открыть адрес станции")
                stationPlayer.refresh()
            }
        }
    }

    private fun publishBuffer() {
        val id = player.currentMediaItem?.mediaId
        radioBuffer.value = if (id == null || !player.playWhenReady || onAir.value.openingStationId != null) {
            BufferReading()
        } else {
            val milliseconds = when (player.playbackState) {
                Player.STATE_IDLE, Player.STATE_ENDED -> 0L
                else -> player.totalBufferedDuration.takeIf { it >= 0L }
            }
            BufferReading(id, milliseconds)
        }
    }

    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (radioBuffer.subscriptionCount.value > 0) publishBuffer()
        }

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
            Log.d("RadioService", "playWhenReady=$playWhenReady reason=$reason")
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
            Log.d("RadioService", "Playback state=$playbackState foreground=$isPlaybackOngoing")
            if (playbackState == Player.STATE_ENDED && player.playWhenReady) retry("Поток завершился", true)
        }
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            Log.d("RadioService", "Playback suppression=$playbackSuppressionReason")
        }
        override fun onPlayerError(error: PlaybackException) {
            Log.w("RadioService", "Playback errorCode=${error.errorCode}")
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
            // ExoPlayer normally owns the wake lock, but releases it on IDLE/ENDED.
            // A bounded lease covers the coroutine delay until the next prepare.
            val cpu = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:retry")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(wait + 10_000L)
                }
            try {
                delay(wait)
                if (!player.playWhenReady || player.currentMediaItem?.mediaId != item.mediaId) return@launch
                onAir.update { it.copy(message = "Переподключение…") }
                if (ended) player.seekToDefaultPosition()
                player.prepare()
            } finally {
                if (cpu?.isHeld == true) cpu.release()
            }
        }
    }

    private fun showTrack(track: Track, embedded: ByteArray? = null) {
        if (onAir.value.openingStationId != null) return
        val previous = current
        val sameSong = previous != null && previous.title == track.title && previous.artist == track.artist
        if (sameSong && embedded == null && (track.artwork == null || track.artwork == previous?.artwork)) return
        current = track
        coverJob?.cancel()
        val serial = ++coverSerial
        onAir.update { it.copy(track = track, cover = embedded ?: track.artwork) }
        stationPlayer.refresh()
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
        Log.d("RadioService", "Service destroyed")
        store.prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        scope.cancel()
        session?.release()
        session = null
        player.release()
        onAir.value = OnAir()
        radioBuffer.value = BufferReading()
        super.onDestroy()
    }
}
