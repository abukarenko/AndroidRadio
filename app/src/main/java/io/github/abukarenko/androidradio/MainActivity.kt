package io.github.abukarenko.androidradio

import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

private val mint = Color(0xFF8BE5B9)
private val gold = Color(0xFFFFD38A)
private val paper = Color(0xFFE3EEE7)
private val quiet = Color(0xFFB0C5B9)
private val night = Color(0xFF101816)
private val panel = Color(0xFF1B2A24)
private val scheme = darkColorScheme(
    primary = mint, onPrimary = Color(0xFF0D281D), background = night, onBackground = paper,
    surface = night, onSurface = paper, surfaceVariant = panel, onSurfaceVariant = quiet,
    secondary = Color(0xFFC6D6A8), outline = Color(0xFF52665B), error = Color(0xFFFFB4AC)
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : ComponentActivity() {
    private var controller by mutableStateOf<MediaController?>(null)
    private var failed by mutableStateOf(false)
    private var closeConnection: (() -> Unit)? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = StationStore(this)
        connect()
        setContent { MaterialTheme(colorScheme = scheme) { RadioScreen(store, controller, failed, ::connect) } }
    }
    private fun connect() {
        closeConnection?.invoke()
        failed = false
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        closeConnection = { MediaController.releaseFuture(future) }
        future.addListener({
            if (isDestroyed || future.isCancelled) return@addListener
            try { controller = future.get() }
            catch (_: Exception) { controller = null; failed = true }
        }, Executor { task -> runOnUiThread(task) })
    }
    override fun onDestroy() {
        closeConnection?.invoke()
        controller = null
        super.onDestroy()
    }
}

private data class Playback(
    val id: String? = null, val requested: Boolean = false, val isPlaying: Boolean = false,
    val state: Int = Player.STATE_IDLE, val volume: Float = 1f
)

@Composable
private fun RadioScreen(store: StationStore, controller: MediaController?, failed: Boolean, onReconnect: () -> Unit) {
    val air by onAir.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var stations by remember { mutableStateOf(store.load()) }
    var filter by rememberSaveable { mutableStateOf("") }
    var sort by remember { mutableStateOf(store.sort) }
    var genreFilter by remember { mutableStateOf(store.genreFilter) }
    var playback by remember { mutableStateOf(Playback(volume = store.prefs.getFloat("volume", 1f))) }
    val working = air.openingStationId
    var edit by remember { mutableStateOf<Station?>(null) }
    var removing by remember { mutableStateOf<Station?>(null) }
    var config by remember { mutableStateOf(false) }
    var lookup by remember { mutableStateOf(store.prefs.getBoolean("online_art", true)) }
    val resolver = LocalContext.current.contentResolver
    var directory by rememberSaveable { mutableStateOf(false) }
    var fileAction by remember { mutableStateOf(false) }
    var fileStatus by rememberSaveable { mutableStateOf<String?>(null) }
    var stationActions by remember { mutableStateOf(false) }
    var exportOptions by rememberSaveable { mutableStateOf(false) }
    var exportFormat by rememberSaveable { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            fileAction = true
            fileStatus = null
            scope.launch {
                try {
                    val parsed = withContext(Dispatchers.IO) {
                        resolver.openInputStream(uri)?.use(StationExchange::read)
                            ?: throw ImportProblem("Не удалось открыть файл.")
                    }
                    val merged = StationExchange.apply(stations, parsed)
                    if (merged.stations != stations) {
                        store.save(merged.stations)
                        stations = merged.stations
                    }
                    fileStatus = if (merged.added + merged.updated + merged.duplicates +
                        merged.invalid + merged.unmatchedRatings == 0) {
                        "В файле нет станций или оценок."
                    } else {
                        buildList {
                            if (merged.added > 0) add("Добавлено: ${merged.added}")
                            if (merged.updated > 0) add("Обновлено: ${merged.updated}")
                            if (merged.duplicates > 0) add("Дубликатов: ${merged.duplicates}")
                            if (merged.invalid > 0) add("Неверных записей: ${merged.invalid}")
                            if (merged.unmatchedRatings > 0) add("Оценок без станции: ${merged.unmatchedRatings}")
                        }.joinToString(". ", postfix = ".") +
                            if (merged.unmatchedRatings > 0) " Сначала импортируй список станций." else ""
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ImportProblem) {
                    fileStatus = e.message
                } catch (_: Exception) {
                    fileStatus = "Не удалось прочитать список станций."
                } finally {
                    fileAction = false
                }
            }
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val format = exportFormat?.let { name -> ExchangeFormat.entries.firstOrNull { it.name == name } }
        exportFormat = null
        if (uri != null && format != null) {
            val snapshot = stations
            fileAction = true
            fileStatus = null
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        resolver.openOutputStream(uri, "wt")?.use { StationExchange.write(it, snapshot, format) }
                            ?: throw java.io.IOException("Нет доступа к файлу")
                    }
                    fileStatus = "Экспорт завершён."
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    fileStatus = "Не удалось сохранить файл."
                } finally {
                    fileAction = false
                }
            }
        }
    }

    DisposableEffect(controller) {
        fun refresh() {
            if (controller != null) playback = Playback(
                controller.currentMediaItem?.mediaId, controller.playWhenReady,
                controller.isPlaying, controller.playbackState, controller.volume
            )
        }
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = refresh()
        }
        controller?.addListener(listener)
        refresh()
        onDispose { controller?.removeListener(listener) }
    }

    fun changeStations(next: List<Station>) {
        stations = next
        store.save(next)
    }

    fun changeRating(id: String, star: Int) {
        changeStations(stations.map {
            if (it.id != id) it
            else it.copy(rating = ratingAfterStarTap(it.rating, star))
        })
    }

    fun play(s: Station) {
        controller?.sendCustomCommand(SessionCommand(PLAY_STATION, Bundle.EMPTY),
            Bundle().apply { putString("id", s.id) })
    }

    fun cancelOpening() {
        controller?.sendCustomCommand(SessionCommand(CANCEL_OPENING, Bundle.EMPTY), Bundle.EMPTY)
    }

    val station = stations.firstOrNull { it.id == (working ?: playback.id ?: air.stationId ?: store.prefs.getString("last_station", null)) } ?: stations.firstOrNull()
    val actualTrack = if (air.stationId == station?.id && working == null && playback.id == station?.id) air.track else null
    val artwork = if (actualTrack != null) air.cover else null
    val line = when {
        failed -> "Нет связи со службой"
        working != null -> "Открываем станцию…"
        air.message != null && air.stationId == station?.id -> air.message!!
        playback.state == Player.STATE_BUFFERING && playback.requested -> "Буферизация…"
        playback.isPlaying -> "В эфире"
        playback.id != null && !playback.requested -> "Пауза"
        else -> "Выбери станцию"
    }
    val genres = remember(stations) { stationGenres(stations) }
    val navigationList = remember(stations, genreFilter, sort) {
        displayStations(stations, "", genreFilter, sort)
    }
    val anchor = working ?: playback.id ?: air.stationId ?: store.prefs.getString("last_station", null)
    val previousEnabled = controller != null && adjacentStation(navigationList, anchor, false) != null
    val nextEnabled = controller != null && adjacentStation(navigationList, anchor, true) != null
    val onMatch = remember(stations, filter, genreFilter, sort) {
        displayStations(stations, filter, genreFilter, sort)
    }
    Scaffold(containerColor = night, contentWindowInsets = WindowInsets.safeDrawing) { inset ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inset),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("ANDROIDRADIO", color = mint, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text("Интернет-радио", fontWeight = FontWeight.Bold, fontSize = 26.sp, color = paper)
                    }
                    TextButton(onClick = { config = true }) { Text("Настройки") }
                }
            }
            item {
                NowPlaying(station, actualTrack, artwork, line, playback, working != null,
                    enabled = controller != null && station != null,
                    previousEnabled = previousEnabled,
                    nextEnabled = nextEnabled,
                    onPrevious = { controller?.seekToPrevious() },
                    onNext = { controller?.seekToNext() },
                    onToggle = {
                        if (working != null) {
                            cancelOpening()
                        } else if (playback.id == station?.id && playback.requested) {
                            controller?.pause()
                        } else if (playback.id == station?.id && playback.state == Player.STATE_READY) {
                            controller?.play()
                        } else station?.let(::play)
                    },
                    onVolume = { controller?.volume = it; playback = playback.copy(volume = it) },
                    onRating = { value -> station?.let { changeRating(it.id, value) } }
                )
            }
            if (failed) item { OutlinedButton(onClick = onReconnect) { Text("Переподключить службу") } }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Станции", fontSize = 21.sp, fontWeight = FontWeight.Bold)
                        Text("Сохранено: ${stations.size} · Показано: ${onMatch.size}", color = quiet, fontSize = 12.sp)
                    }
                    Box {
                        FilledTonalButton({ stationActions = true }) { Text("Действия") }
                        DropdownMenu(expanded = stationActions, onDismissRequest = { stationActions = false }) {
                            DropdownMenuItem(text = { Text("Добавить станцию") }, onClick = {
                                stationActions = false
                                edit = Station.custom("", "", "")
                            })
                            DropdownMenuItem(text = { Text("Найти станции онлайн") }, onClick = {
                                stationActions = false
                                directory = true
                            })
                            DropdownMenuItem(text = { Text("Импорт из файла") }, enabled = !fileAction, onClick = {
                                stationActions = false
                                try {
                                    filePicker.launch(arrayOf("*/*"))
                                } catch (_: android.content.ActivityNotFoundException) {
                                    fileStatus = "На устройстве не найдено приложение для выбора файлов."
                                }
                            })
                            DropdownMenuItem(text = { Text("Экспорт в файл") }, enabled = !fileAction, onClick = {
                                stationActions = false
                                exportOptions = true
                            })
                        }
                    }
                }
            }
            if (fileAction || fileStatus != null) item {
                Text(if (fileAction) "Работаем с файлом…" else fileStatus.orEmpty(),
                    color = paper, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
            }
            item {
                ListControls(genres, genreFilter, sort, onGenre = {
                    genreFilter = it
                    store.genreFilter = it
                }, onSort = {
                    sort = it
                    store.sort = it
                })
            }
            item {
                OutlinedTextField(filter, { filter = it }, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Поиск по названию или жанру") }, singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    trailingIcon = { if (filter.isNotEmpty()) TextButton({ filter = "" }) { Text("Сброс") } })
            }
            if (onMatch.isEmpty()) item {
                Text(if (stations.isEmpty()) "Добавь станцию по её URL." else "Ничего не найдено.",
                    color = quiet, modifier = Modifier.padding(12.dp))
            }
            items(onMatch, key = { it.id }) { src ->
                val active = station?.id == src.id
                Surface(shape = RoundedCornerShape(16.dp), color = if (active) Color(0xFF263C32) else panel) {
                    Row(Modifier.fillMaxWidth().padding(end = 4.dp, start = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clickable(enabled = controller != null) { play(src) }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(31.dp).clip(RoundedCornerShape(9.dp)).background(night),
                                contentAlignment = Alignment.Center) {
                                Text(if (active && playback.isPlaying) "▮▮" else "▶", fontSize = 12.sp, color = mint)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(src.name, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(src.genres.joinToString(" · ").ifBlank { UNDEFINED_GENRE },
                                    fontSize = 12.sp, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                StationStars(src.rating)
                            }
                        }
                        TextButton(onClick = { edit = src }) { Text("Правка", fontSize = 12.sp) }
                    }
                }
            }
        }
    }

    if (exportOptions) ExportOptions(dismiss = { exportOptions = false }, choose = { format ->
        exportOptions = false
        exportFormat = format.name
        try {
            exportPicker.launch(format.fileName)
        } catch (_: android.content.ActivityNotFoundException) {
            exportFormat = null
            fileStatus = "На устройстве не найдено приложение для сохранения файлов."
        }
    })

    if (directory) DirectoryDialog(stations, dismiss = { directory = false }) { candidate ->
        val merged = StationFile.merge(stations, listOf(candidate))
        if (merged.additions.isNotEmpty()) {
            changeStations(stations + merged.additions)
            filter = ""
        }
    }

    edit?.let { entry ->
        StationEditor(entry, exists = stations.any { it.id == entry.id }, dismiss = { edit = null },
            onSave = { revised ->
                changeStations(if (stations.any { it.id == revised.id }) stations.map {
                    if (it.id == revised.id) it.copy(name = revised.name, url = revised.url,
                        group = revised.group, genres = revised.genres)
                    else it
                } else stations + revised)
                edit = null
                if (playback.id == revised.id && playback.requested && entry.url != revised.url) play(revised)
            },
            onRemove = { edit = null; removing = entry })
    }
    removing?.let { entry ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("Удалить станцию?") },
            text = { Text(entry.name) },
            confirmButton = { TextButton({
                if (working == entry.id) cancelOpening()
                if (playback.id == entry.id) { controller?.pause(); controller?.clearMediaItems() }
                if (store.prefs.getString("last_station", null) == entry.id) {
                    store.prefs.edit().remove("last_station").apply()
                }
                changeStations(stations.filterNot { it.id == entry.id })
                removing = null
            }) { Text("Удалить", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ removing = null }) { Text("Отмена") } })
    }
    if (config) AlertDialog(onDismissRequest = { config = false }, title = { Text("Настройки") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Поиск обложек")
                        Text("Если станция не передала обложку, название трека и исполнитель отправляются в iTunes.",
                            color = quiet, fontSize = 12.sp)
                    }
                    Switch(lookup, {
                        lookup = it
                        store.prefs.edit().putBoolean("online_art", it).apply()
                    }, modifier = Modifier.semantics { contentDescription = "Онлайн-поиск обложек" })
                }
            }
        }, confirmButton = { TextButton({ config = false }) { Text("Готово") } })
}

@Composable
private fun NowPlaying(
    station: Station?, track: Track?, artwork: Any?, line: String, playback: Playback,
    opening: Boolean, enabled: Boolean, onToggle: () -> Unit, onVolume: (Float) -> Unit,
    onRating: (Int) -> Unit,
    previousEnabled: Boolean, nextEnabled: Boolean, onPrevious: () -> Unit, onNext: () -> Unit
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(
        Brush.linearGradient(listOf(Color(0xFF203C31), Color(0xFF192923), Color(0xFF18241F))))
        .padding(start = 15.dp, end = 15.dp, top = 15.dp, bottom = 9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(75.dp).clip(RoundedCornerShape(15.dp)).background(Color(0xFF14251D)),
                contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(37.dp)) {
                    listOf(.4f, .82f, .62f, 1f, .55f).forEachIndexed { i, height ->
                        val x = size.width * (i + 1) / 6
                        val half = size.height * height * .41f
                        drawLine(mint, Offset(x, center.y - half), Offset(x, center.y + half),
                            2.5.dp.toPx(), StrokeCap.Round)
                    }
                }
                if (artwork != null) {
                    AsyncImage(model = artwork, contentDescription = "Обложка композиции",
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text(line, color = mint, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(track?.title ?: station?.name ?: "Радио", fontSize = 20.sp, lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold, color = paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (track?.artist.isNullOrBlank()) station?.genres.orEmpty().joinToString(" · ")
                    else track?.artist.orEmpty(),
                    color = quiet, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(6.dp))
            BufferIndicator(station?.id, playback.id, playback.requested, opening)
        }
        Spacer(Modifier.height(12.dp))
        val buttonLabel = if (opening) "Отменить" else if (playback.requested) "Пауза" else "Слушать"
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StationSkipButton(previousEnabled, false, onPrevious)
            Button(onToggle, enabled = enabled, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) {
                Text(buttonLabel, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            StationSkipButton(nextEnabled, true, onNext)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Громкость", color = quiet, fontSize = 12.sp)
            Slider(playback.volume.coerceIn(0f, 1f), onVolume,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp).semantics { contentDescription = "Громкость радио" })
            Text("${(playback.volume * 100).toInt()}%", color = quiet, fontSize = 12.sp)
        }
        if (station != null) RatingEditor(station.rating, onRating)
    }
}

@Composable
private fun BufferIndicator(
    stationId: String?, playingId: String?, requested: Boolean, opening: Boolean
) {
    val reading by radioBuffer.collectAsStateWithLifecycle()
    val reserve = visibleBufferMs(reading, stationId, playingId, requested, opening)
    val filled = bufferSegments(reserve)
    val color = when {
        reserve == null -> quiet
        reserve < 3_000L -> MaterialTheme.colorScheme.error
        reserve < 12_000L -> gold
        else -> mint
    }
    val emptyColor = quiet.copy(alpha = 0.19f)
    Column(
        modifier = Modifier.width(48.dp).clearAndSetSemantics {
            contentDescription = "Аудиобуфер"
            stateDescription = bufferDescription(reserve)
        },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val thickness = 7.dp.toPx()
                val arcSize = Size(size.width - thickness, size.height - thickness)
                val step = 360f / BUFFER_SEGMENTS
                repeat(BUFFER_SEGMENTS) { index ->
                    drawArc(
                        color = if (index < filled) color else emptyColor,
                        startAngle = -90f + index * step + 3f,
                        sweepAngle = step - 6f,
                        useCenter = false,
                        topLeft = Offset(thickness / 2, thickness / 2),
                        size = arcSize,
                        style = Stroke(width = thickness, cap = StrokeCap.Butt)
                    )
                }
            }
            Text(bufferLabel(reserve), color = color, fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        Text("Буфер", color = quiet, fontSize = 9.sp, maxLines = 1)
    }
}

@Composable
private fun StationSkipButton(enabled: Boolean, next: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).semantics {
        contentDescription = if (next) "Следующая станция" else "Предыдущая станция"
    }) {
        Canvas(Modifier.size(21.dp)) {
            val color = mint.copy(alpha = if (enabled) 1f else .38f)
            fun x(fraction: Float) = size.width * if (next) fraction else 1f - fraction
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(x(.16f), size.height * .16f)
                lineTo(x(.67f), center.y)
                lineTo(x(.16f), size.height * .84f)
                close()
            }
            drawPath(path, color)
            drawLine(color, Offset(x(.79f), size.height * .19f), Offset(x(.79f), size.height * .81f),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun StationEditor(
    entry: Station, exists: Boolean, dismiss: () -> Unit, onSave: (Station) -> Unit, onRemove: () -> Unit
) {
    var name by rememberSaveable(entry.id) { mutableStateOf(entry.name) }
    var url by rememberSaveable(entry.id) { mutableStateOf(entry.url) }
    var group by rememberSaveable(entry.id) { mutableStateOf(entry.genres.joinToString(", ")) }
    val invalid = url.isNotBlank() && webUri(url) == null
    AlertDialog(
        onDismissRequest = dismiss, title = { Text(if (exists) "Правка станции" else "Новая станция") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(100) }, label = { Text("Название") }, singleLine = true)
                OutlinedTextField(url, { url = it.take(2000) }, label = { Text("URL потока") }, singleLine = true,
                    isError = invalid, supportingText = { if (invalid) Text("Нужен адрес http:// или https://") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(group, { group = it.take(240) }, label = { Text("Жанры") },
                    singleLine = true, supportingText = { Text("Перечисли через запятую") })
                if (exists) TextButton(onRemove) { Text("Удалить станцию", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton({
            val genres = parseGenres(group)
            onSave(entry.copy(name = name.trim(), url = url.trim(), group = genres.joinToString(", "), genres = genres))
        }, enabled = name.isNotBlank() && webUri(url) != null) { Text("Сохранить") } },
        dismissButton = { TextButton(dismiss) { Text("Отмена") } })
}

@Composable
private fun ListControls(
    genres: List<String>, activeGenre: String?, sort: StationSort,
    onGenre: (String?) -> Unit, onSort: (StationSort) -> Unit
) {
    var genreOpen by remember { mutableStateOf(false) }
    var sortOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { genreOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Text(activeGenre ?: "Все жанры", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = genreOpen, onDismissRequest = { genreOpen = false }) {
                DropdownMenuItem(text = { Text(if (activeGenre == null) "✓ Все жанры" else "Все жанры") },
                    onClick = { genreOpen = false; onGenre(null) })
                genres.forEach { genre ->
                    DropdownMenuItem(
                        text = { Text(if (genre.equals(activeGenre, true)) "✓ $genre" else genre) },
                        onClick = { genreOpen = false; onGenre(genre) })
                }
            }
        }
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { sortOpen = true }, modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 8.dp)) {
                Text(when (sort) {
                    StationSort.ORIGINAL -> "Исходный"
                    StationSort.NAME_ASC -> "Название А–Я"
                    StationSort.NAME_DESC -> "Название Я–А"
                    StationSort.GENRE -> "По жанру"
                    StationSort.RATING_ASC -> "Рейтинг ↑"
                    StationSort.RATING_DESC -> "Рейтинг ↓"
                }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { contentDescription = "Сортировка: ${sort.label}" })
            }
            DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                StationSort.entries.forEach { order ->
                    DropdownMenuItem(text = { Text(if (sort == order) "✓ ${order.label}" else order.label) },
                        onClick = { sortOpen = false; onSort(order) })
                }
            }
        }
    }
}

@Composable
private fun StationStars(rating: Int) {
    Row(Modifier.clearAndSetSemantics {
        contentDescription = if (rating == 0) "Без оценки" else "Оценка: $rating из 5"
    }) {
        for (value in 1..5) Text(if (value <= rating) "★" else "☆",
            color = if (value <= rating) gold else quiet, fontSize = 12.sp, lineHeight = 14.sp)
    }
}

@Composable
private fun RatingEditor(rating: Int, onRating: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        for (value in 1..5) {
            val filled = value <= rating
            val selected = value == rating
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(9.dp))
                    .clickable(role = Role.Button) { onRating(value) }
                    .semantics {
                        contentDescription = if (selected) "Понизить оценку до ${value - 1}" else "Оценить на $value из 5"
                        if (selected) stateDescription = "Оценка: $rating из 5"
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(if (filled) "★" else "☆", color = if (filled) gold else quiet,
                    fontSize = 26.sp, modifier = Modifier.clearAndSetSemantics {})
            }
        }
        TextButton(onClick = { onRating(0) }, enabled = rating != 0,
            contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.semantics { contentDescription = "Сбросить оценку станции" }
        ) {
            Text("Сброс", maxLines = 1)
        }
    }
}

@Composable
private fun ExportOptions(dismiss: () -> Unit, choose: (ExchangeFormat) -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss, title = { Text("Экспорт станций") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Для WebStream сохрани список и оценки двумя файлами.",
                    style = MaterialTheme.typography.bodySmall, color = quiet)
                ExchangeFormat.entries.forEach { format ->
                    OutlinedButton(onClick = { choose(format) }, modifier = Modifier.fillMaxWidth()) {
                        Text(format.label)
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text("Отмена") } }
    )
}
