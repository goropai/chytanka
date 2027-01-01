package io.github.goropai.chytanka.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.data.ReaderTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** PdfRenderer дозволяє відкрити лише одну сторінку одночасно, тому доступ послідовний. */
private class PdfDoc(file: File) {
    private val renderer = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)); private val lock = Mutex(); private var closed = false
    val count = renderer.pageCount
    suspend fun ratio(): Float = lock.withLock { renderer.openPage(0).use { it.height.toFloat() / it.width } }
    suspend fun render(page: Int, width: Int): Bitmap? = lock.withLock { if (closed) null else withContext(Dispatchers.IO) { renderer.openPage(page).use { p ->
        val w = width.coerceAtMost(3000); val h = (w.toLong() * p.height / p.width).toInt().coerceIn(1, 6000)
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(-1); p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) } } } }
    suspend fun close() = lock.withLock { closed = true; renderer.close() }
}

@Composable
fun PdfScreen(id: Long, onClose: () -> Unit, texts: List<Book>, onFormat: (Book) -> Unit, onText: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); val s by app.prefs.flow.collectAsStateWithLifecycle()
    var doc by remember { mutableStateOf<PdfDoc?>(null) }; var book by remember { mutableStateOf<Book?>(null) }; var error by remember { mutableStateOf<String?>(null) }; var ratio by remember { mutableFloatStateOf(1.4f) }; var menu by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }; var running by remember { mutableStateOf(false) }
    LaunchedEffect(id) { try { val b = app.dao.get(id)!!; val d = withContext(Dispatchers.IO) { PdfDoc(app.library.file(b)) }; ratio = d.ratio(); val share = app.library.shares.remove(id); book = if (share != null) b.copy(page = (share * d.count).roundToInt() - 1) else b; doc = d } catch (e: CancellationException) { throw e } catch (e: Exception) { error = "Не вдалося відкрити PDF: ${e.message}" } }
    DisposableEffect(Unit) { onDispose { doc?.let { d -> app.scope.launch { d.close() } } } }
    BackHandler(menu) { menu = false }; BackHandler(auto) { auto = false; running = false }
    ReaderWindow(menu, if (running) s.copy(keepScreen = true) else s)
    Box(Modifier.fillMaxSize().background(if (s.theme == ReaderTheme.DAY) Color(0xFFD8D8D8) else lerp(parseColor(s.theme.bg), Color.Gray, .15f))) {
        val d = doc
        if (d == null) { if (error != null) Column(Modifier.align(Alignment.Center).padding(32.dp)) { Text(error!!); texts.forEach { t -> Button({ onFormat(t) }) { Text("Відкрити ${t.kind}") } }; TextButton(onClose) { Text("Назад") } } else CircularProgressIndicator(Modifier.align(Alignment.Center)); return@Box }
        val list = rememberLazyListState(book!!.page.coerceIn(0, d.count - 1)); var zoom by remember { mutableFloatStateOf(1f) }; val sideways = rememberScrollState()
        LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex to (list.layoutInfo.visibleItemsInfo.isNotEmpty() && !list.canScrollForward) }.distinctUntilChanged().collect { (p, end) -> app.dao.page(id, p, if (end) 1f else (p + 1f) / d.count, System.currentTimeMillis()) } }
        LaunchedEffect(Unit) { Keys.page.collect { x -> if (auto) app.prefs.update { it.copy(autoPdf = (it.autoPdf - x).coerceIn(AutoScroll.levels)) } else list.animateScrollBy(x * list.layoutInfo.viewportSize.height * .9f) } }
        val density = androidx.compose.ui.platform.LocalDensity.current.density
        LaunchedEffect(auto, running, s.autoPdf) {
            if (!auto || !running) return@LaunchedEffect
            val speed = AutoScroll.speed(s.autoPdf) * density; var last = withFrameNanos { it }; var rest = 0f
            while (true) {
                val t = withFrameNanos { it }; val dt = ((t - last) / 1e9f).coerceAtMost(.1f); last = t
                if (list.isScrollInProgress) { rest = 0f; continue } // стрічку веде палець
                rest += speed * zoom * dt; val whole = rest.toInt(); if (whole == 0) continue
                rest -= whole; list.dispatchRawDelta(whole.toFloat())
                if (!list.canScrollForward) { auto = false; running = false; break }
            }
        }
        DisposableEffect(s.volumeKeys) { Keys.active = s.volumeKeys; onDispose { Keys.active = false } }
        BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            do { val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial); if (e.changes.count { it.pressed } > 1) { zoom = (zoom * e.calculateZoom()).coerceIn(1f, 4f); val p = e.calculatePan(); sideways.dispatchRawDelta(-p.x); list.dispatchRawDelta(-p.y); e.changes.forEach { it.consume() } } } while (e.changes.any { it.pressed })
        } }.pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoom = if (zoom > 1.1f) 1f else 2f }) { if (auto) running = !running else menu = !menu } }) {
            val w = maxWidth * zoom; val px = with(androidx.compose.ui.platform.LocalDensity.current) { maxWidth.roundToPx() }
            Box(Modifier.fillMaxSize().horizontalScroll(sideways)) { LazyColumn(Modifier.width(w).fillMaxHeight(), list, verticalArrangement = Arrangement.spacedBy(6.dp)) { items(d.count) { n -> PdfPage(d, n, (px * if (zoom > 2.2f) 3f else if (zoom > 1.3f) 2f else 1f).toInt(), ratio, s.theme) } } }
        }
        val now by remember { derivedStateOf { list.firstVisibleItemIndex } }
        if (auto) AutoScrollBar(running, s.autoPdf, Modifier.align(Alignment.BottomCenter), { v -> app.prefs.update { it.copy(autoPdf = v) } }, { running = !running }) { auto = false; running = false }
        if (menu) {
            Surface(Modifier.align(Alignment.TopCenter), tonalElevation = 3.dp, shadowElevation = 6.dp) { Row(Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "До бібліотеки") }; Text(book!!.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({ app.prefs.update { it.copy(theme = if (it.theme.dark) ReaderTheme.DAY else ReaderTheme.NIGHT) } }) { Icon(Icons.Default.DarkMode, "Нічний режим") }
            } }
            Surface(Modifier.align(Alignment.BottomCenter), tonalElevation = 3.dp, shadowElevation = 6.dp) { Column(Modifier.navigationBarsPadding().padding(12.dp, 6.dp)) {
                Text("Сторінка ${now + 1} з ${d.count}", Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall)
                Slider(now.toFloat(), { scope.launch { list.scrollToItem(it.toInt()) } }, valueRange = 0f..(d.count - 1).coerceAtLeast(1).toFloat())
                // Книга є й текстовим файлом: перетворювати сторінки на текст не потрібно.
                if (texts.isNotEmpty()) Row(Modifier.align(Alignment.CenterHorizontally).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { texts.forEach { t -> Button({ onFormat(t) }) { Icon(Icons.AutoMirrored.Filled.Article, null); Spacer(Modifier.width(8.dp)); Text(if (texts.size == 1) "${t.kind}: озвучення, пошук, цитати" else t.kind) } } }
                else Button({ scope.launch { app.dao.textMode(id, true); onText() } }, Modifier.align(Alignment.CenterHorizontally)) { Icon(Icons.AutoMirrored.Filled.Article, null); Spacer(Modifier.width(8.dp)); Text("Режим тексту: озвучення, пошук, цитати") }
                TextButton({ menu = false; auto = true; running = true }, Modifier.align(Alignment.CenterHorizontally)) { Icon(Icons.Default.KeyboardDoubleArrowDown, null); Spacer(Modifier.width(8.dp)); Text("Автопрокрутка") }
            } }
        }
    }
}

/** Білий папір стає тлом теми, чорний текст — її кольором тексту, щоб сторінки PDF і режим тексту мали однакові кольори. */
private fun recolor(t: ReaderTheme): ColorFilter? {
    if (t == ReaderTheme.DAY) return null
    val bg = parseColor(t.bg); val fg = parseColor(t.fg)
    return ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(bg.red - fg.red, 0f, 0f, 0f, fg.red * 255, 0f, bg.green - fg.green, 0f, 0f, fg.green * 255, 0f, 0f, bg.blue - fg.blue, 0f, fg.blue * 255, 0f, 0f, 0f, 1f, 0f)))
}

@Composable
private fun PdfPage(d: PdfDoc, n: Int, width: Int, ratio: Float, theme: ReaderTheme) {
    val filter = remember(theme) { recolor(theme) }
    val bmp by produceState<Bitmap?>(null, n, width) { value = runCatching { d.render(n, width) }.getOrElse { if (it is CancellationException) throw it; null } }
    val b = bmp
    if (b == null) Box(Modifier.fillMaxWidth().aspectRatio(1f / ratio).background(parseColor(theme.bg))) else Image(b.asImageBitmap(), "Сторінка ${n + 1}", Modifier.fillMaxWidth().aspectRatio(b.width.toFloat() / b.height), contentScale = ContentScale.FillWidth, colorFilter = filter)
}
