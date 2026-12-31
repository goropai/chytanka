package io.github.goropai.chytanka.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import coil3.compose.AsyncImage
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.audio.AudioService
import io.github.goropai.chytanka.data.AudioBook
import io.github.goropai.chytanka.data.Library
import kotlinx.coroutines.*
import java.io.File

private fun time(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

@Composable
private fun Art(a: AudioBook, m: Modifier) = Box(m.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.secondaryContainer), Alignment.Center) { if (a.cover != null) AsyncImage(File(a.cover), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Icon(Icons.Default.Headphones, null, Modifier.fillMaxSize(.4f)) }

/** Вміст розділу «Аудіокниги»; [query] - рядок пошуку або null, якщо пошук закритий. */
@Composable
fun AudioList(all: List<AudioBook>, query: String?, open: (Long) -> Unit) {
    val app = LocalContext.current.app; val s by app.prefs.flow.collectAsStateWithLifecycle(); val q = query?.trim().orEmpty()
    val list = if (q.isEmpty()) all else all.filter { a -> listOf(a.title, a.author, a.path).any { it.contains(q, ignoreCase = true) } }
    LazyColumn(Modifier.fillMaxSize()) {
        if (query == null) item { Column(Modifier.padding(horizontal = 16.dp)) { Toggle("Показувати всі теки зі звуком", s.allAudio, "Також музичні альбоми") { v -> app.prefs.update { it.copy(allAudio = v) }; app.scope.launch { app.library.scan(true) } } } }
        if (list.isEmpty()) item { Text(if (q.isNotEmpty()) "Нічого не знайдено" else "Покладіть теку з аудіофайлами до теки Audiobooks на телефоні: кожна тека - окрема аудіокнига. Файли m4b знаходяться будь-де.", Modifier.padding(32.dp)) }
        items(list, { it.id }) { a -> ListItem({ Text(a.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }, Modifier.clickable { open(a.id) }, leadingContent = { Art(a, Modifier.size(64.dp)) }, supportingContent = { Text(listOfNotNull(a.author.ifBlank { null }, time(a.duration), if (a.finished) "прослухано" else if (a.played > 0) "доріжка ${a.track + 1} з ${a.tracks}" else "${a.tracks} дор.").joinToString(" · "), maxLines = 2) }) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(id: Long, back: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope()
    val book by remember { app.dao.watchAudio(id) }.collectAsStateWithLifecycle(null); var c by remember { mutableStateOf<MediaController?>(null) }
    var playing by remember { mutableStateOf(false) }; var track by remember { mutableIntStateOf(0) }; var pos by remember { mutableLongStateOf(0) }; var length by remember { mutableLongStateOf(0) }; var drag by remember { mutableStateOf<Float?>(null) }; var tracks by remember { mutableStateOf<List<File>>(emptyList()) }; var list by remember { mutableStateOf(false) }; var speed by remember { mutableFloatStateOf(1f) }
    DisposableEffect(id) {
        val f = AudioService.connect(context)
        f.addListener({ runCatching { f.get() }.getOrNull()?.let { ctl -> scope.launch { app.dao.getAudio(id)?.let { a -> tracks = withContext(Dispatchers.IO) { Library.tracks(File(a.path)) }; speed = a.speed; AudioService.load(ctl, a); c = ctl } } } }, ContextCompat.getMainExecutor(context))
        onDispose { MediaController.releaseFuture(f) }
    }
    LaunchedEffect(c) { val p: Player = c ?: return@LaunchedEffect; while (true) { playing = p.isPlaying; track = p.currentMediaItemIndex; pos = p.currentPosition; length = p.duration.coerceAtLeast(0); delay(300) } }
    Scaffold(topBar = { TopAppBar({ Text(book?.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }, actions = { IconButton({ list = true }) { Icon(Icons.AutoMirrored.Filled.QueueMusic, "Доріжки") } }) }) { pad ->
        val a = book ?: return@Scaffold
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp, 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // На низькому екрані (альбомна орієнтація) велика обкладинка виштовхнула б кнопки за край.
            val screen = androidx.compose.ui.platform.LocalConfiguration.current
            Art(a, Modifier.size(if (screen.screenHeightDp < 480) 56.dp else minOf(screen.screenWidthDp * .8f, screen.screenHeightDp * .45f).dp)); Spacer(Modifier.height(16.dp))
            Text(tracks.getOrNull(track)?.nameWithoutExtension.orEmpty(), textAlign = TextAlign.Center, maxLines = 2, style = MaterialTheme.typography.titleMedium); Text("${a.author}${if (a.author.isBlank()) "" else " · "}доріжка ${track + 1} з ${a.tracks}", style = MaterialTheme.typography.bodySmall)
            Slider(drag ?: if (length > 0) (pos.toFloat() / length).coerceIn(0f, 1f) else 0f, { drag = it }, onValueChangeFinished = { drag?.let { c?.seekTo((it * length).toLong()) }; drag = null })
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(time(drag?.let { (it * length).toLong() } ?: pos)); Text("-" + time((length - pos).coerceAtLeast(0))) }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton({ c?.seekToPreviousMediaItem() }) { Icon(Icons.Default.SkipPrevious, "Попередня доріжка") }
                IconButton({ c?.seekBack() }) { Icon(Icons.Default.Replay, "Назад на 15 секунд") }
                FilledIconButton({ c?.let { if (it.isPlaying) it.pause() else { if (it.playbackState == Player.STATE_IDLE) it.prepare(); if (it.playbackState == Player.STATE_ENDED) it.seekTo(0, 0); it.play() } } }, Modifier.size(72.dp)) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Пауза" else "Слухати", Modifier.size(40.dp)) }
                IconButton({ c?.seekForward() }) { Icon(Icons.Default.Forward30, "Вперед на 30 секунд") }
                IconButton({ c?.seekToNextMediaItem() }) { Icon(Icons.Default.SkipNext, "Наступна доріжка") }
            }
            Text("Швидкість: %.2g×".format(speed)); Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { listOf(.75f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f).forEach { v -> FilterChip(v == speed, { speed = v; c?.setPlaybackSpeed(v); scope.launch { app.dao.audioSpeed(id, v) } }, { Text("$v×") }) } }
            Column(Modifier.fillMaxWidth()) { SleepRow {
                // Екран може бути вже закритий, тому таймер підключається до служби окремо.
                val f = AudioService.connect(context.applicationContext); f.addListener({ runCatching { f.get().pause() }; MediaController.releaseFuture(f) }, ContextCompat.getMainExecutor(context))
            } }
        }
    }
    if (list) ModalBottomSheet({ list = false }) { LazyColumn(state = rememberLazyListState((track - 3).coerceAtLeast(0))) { itemsIndexed(tracks) { i, f -> Text("${i + 1}. ${f.nameWithoutExtension}", Modifier.fillMaxWidth().clickable { c?.seekTo(i, 0); c?.play(); list = false }.padding(20.dp, 12.dp), fontWeight = if (i == track) FontWeight.Bold else null, color = if (i == track) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified) } } }
}
