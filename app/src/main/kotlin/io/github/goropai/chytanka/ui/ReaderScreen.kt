package io.github.goropai.chytanka.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.audio.SleepTimer
import io.github.goropai.chytanka.core.book.AboutBook
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.TocItem
import io.github.goropai.chytanka.core.book.chapter
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.book.percentDecode
import io.github.goropai.chytanka.data.*
import io.github.goropai.chytanka.translate.QuickTranslate
import io.github.goropai.chytanka.tts.TtsService
import kotlinx.coroutines.*
import io.github.goropai.chytanka.core.convert.NoTextLayer
import java.io.File
import kotlin.math.roundToInt

val quoteColors = listOf(Color(0xFFFFD54F), Color(0xFF81C784), Color(0xFF64B5F6), Color(0xFFF06292))
fun parseColor(s: String) = Color(android.graphics.Color.parseColor(s))

class Hit(val chapter: Int, val block: Int, val start: Int, val end: Int, val snippet: String, /** Блок, у якому закінчується знайдене. */ val last: Int = block)

/** Стан відкритої книги. bookId = 0 означає перегляд незбереженого перекладу: позиція не записується. */
class ReaderState(private val context: Context, val bookId: Long, val file: File, val book: EpubBook, private val scope: CoroutineScope, start: Book?) : ReaderEvents {
    lateinit var web: ReaderWeb
    var chapter by mutableIntStateOf((start?.chapter?.coerceIn(book.spine.indices) ?: 0).let { c -> book.shown(c).takeIf { it >= 0 } ?: book.shown(c, -1).coerceAtLeast(0) })
    var page by mutableIntStateOf(0); var pages by mutableIntStateOf(1)
    var block = start?.takeIf { it.chapter == chapter }?.block ?: 0; var offset = start?.takeIf { it.chapter == chapter }?.offset ?: 0; var text = ""
    var menu by mutableStateOf(false); var ready by mutableStateOf(false)
    var selection by mutableStateOf<Selection?>(null); var openQuote by mutableStateOf<Long?>(null); var image by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    val back = mutableStateListOf<Triple<Int, Int, Int>>()
    /** Автопрокрутка: [auto] - режим увімкнено, [running] - текст рухається. На цей час сторінки замінює вертикальна стрічка. */
    var auto by mutableStateOf(false); var running by mutableStateOf(false)
    fun look() = context.app.prefs.now.let { if (auto) it.copy(scroll = true) else it }
    /** [wait] - новий розділ: дати дочитати початок, перш ніж рушити. */
    fun pushAuto(wait: Boolean = false) { if (ready) web.js("R.auto(${if (auto && running) AutoScroll.speed(context.app.prefs.now.autoText) else 0f},$auto,$wait)") }
    var quotes: List<Quote> = emptyList(); private var found: Hit? = null
    private val sizes = book.spine.mapIndexed { i, s -> if (i in book.hidden) 0L else book.size(s.path).coerceAtLeast(1) }
    private val total = sizes.sum().toFloat()
    private var job: Job? = null
    var language = book.metadata.language

    val progress get() = (sizes.take(chapter).sum() + sizes[chapter] * ((page + 1f) / pages)) / total
    /** Наскрізна нумерація: переглянуті розділи рахуються точно, решта - оцінка за розміром, бо весь текст одразу не верстається. */
    private var layout: Any? = null; private val measured = mutableStateMapOf<Int, Int>()
    private fun pagesOf(range: IntRange): Int {
        val known = measured + (chapter to pages); val rate = known.values.sum() / known.keys.sumOf { sizes[it] }.coerceAtLeast(1).toFloat()
        return range.filter { it !in book.hidden }.sumOf { known[it] ?: (sizes[it] * rate).roundToInt().coerceAtLeast(1) }.coerceAtMost(99_999)
    }
    val bookPages by derivedStateOf { pagesOf(sizes.indices) }
    val bookPage by derivedStateOf { pagesOf(0 until chapter) + page + 1 }
    val chapterTitle: String? get() = tocAt(chapter)?.title
    /** Розділ може мати багато підрозділів у тому самому файлі; називаємо його за першим пунктом. */
    fun tocAt(c: Int): TocItem? = book.toc.firstOrNull { it.spineIndex == c } ?: book.toc.lastOrNull { it.spineIndex in 0 until c }

    /** [exact] - відкрити саме цей розділ, навіть якщо під час гортання його пропускаємо: знахідка пошуку, закладка. */
    fun open(to: Int, start: String = "{}", exact: Boolean = false) {
        val index = if (exact && to in book.spine.indices) to else book.shown(to, if (to < chapter) -1 else 1); if (index < 0) return
        ready = false; counted = false; chapter = index; job?.cancel()
        job = scope.launch {
            try {
                val ch = withContext(Dispatchers.IO) { book.chapter(index) }
                if (language == null) language = guessLanguage(ch.blocks.joinToString(" "))
                web.show(ch, look(), language, start)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Не вдалося відкрити розділ" }
        }
    }
    fun openAt(c: Int, b: Int, o: Int) { if (c == chapter && ready) web.js("R.go($b,$o)") else open(c, """{"block":$b,"offset":$o}""", true) }
    fun remember() { back += Triple(chapter, block, offset); if (back.size > 30) back.removeAt(0) }
    fun goBack() { back.removeLastOrNull()?.let { openAt(it.first, it.second, it.third) } }
    /** Вибір розділу у змісті - звичайний перехід без повернення; [link] - посилання в тексті, наприклад виноска, звідки повертаються до речення. */
    fun openToc(t: TocItem, link: Boolean = false) { if (t.spineIndex < 0) return; if (link) remember() else back.clear(); if (t.spineIndex == chapter && ready && t.fragment != null) web.js("R.anchor(${ReaderWeb.quote(t.fragment!!)})") else open(t.spineIndex, t.fragment?.let { """{"anchor":${ReaderWeb.quote(it)}}""" } ?: "{}") }
    fun openHit(h: Hit) { remember(); found = h; if (h.chapter == chapter && ready) web.js("R.found(${h.block},${h.start},${h.end})") else openAt(h.chapter, h.block, h.start) }
    fun openFraction(f: Float) {
        var left = f * total
        for (i in sizes.indices) { if (sizes[i] == 0L) continue; if (left <= sizes[i] || i == sizes.indexOfLast { it > 0 }) { val x = (left / sizes[i]).coerceIn(0f, 1f); if (i == chapter && ready) web.js("R.page(${((pages - 1) * x).toInt()})") else open(i, """{"fraction":$x}"""); return }; left -= sizes[i] }
    }
    /** Після перемикання формату: частка книги, з якої почати. */
    var share: Float? = null
    /** Перехід за посиланням зі «Співрозмовника»: лише подивитися. Місце читання розпочатої книги не змінюємо зовсім, а нерозпочату вважаємо відкритою, коли її гортають далі. */
    private val begun = (start?.progress ?: 0f) > 0; var visit: Hit? = null; var visiting = false; private val seen = HashSet<Pair<Int, Int>>()
    fun begin() { visit?.let { h -> visit = null; visiting = true; found = h; open(h.chapter, """{"block":${h.block},"offset":${h.start}}""", true); return }; val f = share; share = null; if (f != null) openFraction(f) else open(chapter, """{"block":$block,"offset":$offset}""") }
    fun paintQuotes() { if (ready) web.js("R.quotes([${quotes.filter { it.chapter == chapter }.joinToString(",") { """{"id":"${it.id}","sb":${it.startBlock},"so":${it.startOffset},"eb":${it.endBlock},"eo":${it.endOffset},"color":${it.color}}""" }}])") }
    /** Сторінки цього розділу вже пораховано; доти номер і частка прочитаного - лише заготовка. */
    private var counted by mutableStateOf(false); val numbered get() = counted || measured.isNotEmpty()
    fun save() { if (bookId > 0 && !visiting && ready && counted && chapter !in book.hidden) { val p = progress; val c = chapter; val b = block; val o = offset; context.app.scope.launch { context.app.dao.position(bookId, c, b, o, p, System.currentTimeMillis()) } } }

    override fun onReady() { ready = true; paintQuotes(); found?.takeIf { it.chapter == chapter }?.let { web.js("R.found(${it.block},${it.start},${it.end},${it.last})") }; found = null; if (auto) pushAuto(true); TtsService.state.value?.let { follow(it) } }
    /** Змінюється, коли сторінку треба створити заново після падіння рушія. */
    var generation by mutableIntStateOf(0); private var crashed = 0L
    override fun onCrash() {
        val now = android.os.SystemClock.elapsedRealtime(); ready = false
        if (now - crashed < 15_000) error = "Не вдалося показати цей розділ. Спробуйте вимкнути стилі видавця у вікні «Вигляд»." else generation++
        crashed = now
    }
    override fun onPage(page: Int, pages: Int, block: Int, offset: Int, text: String) { count(pages.coerceAtLeast(1)); this.page = page; this.block = block; this.offset = offset; this.text = text; if (visiting && !begun) { seen += chapter to page; if (seen.size > 5) visiting = false }; save() }
    private fun count(n: Int) { counted = true
        val l = look().let { listOf(it.fontSize, it.lineHeight, it.margin, it.font, it.justify, it.hyphens, it.scroll, it.publisherStyles, web.width) }
        if (l != layout) { measured.clear(); layout = l }
        pages = n; measured[chapter] = n
    }
    override fun onEdge(d: Int) { if (auto && d > 0 && book.shown(chapter + 1) < 0) { auto = false; running = false; open(chapter, """{"end":true}""", true); return }; if (ready) open(chapter + d, if (d < 0) """{"end":true}""" else "{}") }
    override fun onMenu() { if (auto) running = !running else menu = !menu }
    override fun onQuote(id: Long) { running = false; openQuote = id }
    override fun onImage(src: String) { running = false; image = percentDecode(src.removePrefix(ReaderWeb.HOST)) }
    override fun onSelection(s: Selection?) { if (s != null) running = false; selection = s }
    override fun onLink(href: String) {
        if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("mailto:")) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(href)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; return }
        val (path, frag) = book.link(book.spine[chapter].path, href)
        openToc(TocItem("", path, frag, 0, book.spineIndexOf(path)), true)
    }
    fun follow(s: io.github.goropai.chytanka.tts.Speech) {
        if (s.bookId != bookId) return
        if (s.chapter != chapter) { if (s.playing) openAt(s.chapter, s.block, s.start) } else if (ready) web.js("R.speak(${s.block},${s.start},${s.end})")
    }
}

/** Місце уривка. Якщо книгу відтоді перетворено наново, шукаємо його за початком тексту. */
private fun locate(book: EpubBook, f: io.github.goropai.chytanka.core.chat.Found): Hit {
    fun clean(t: String) = io.github.goropai.chytanka.core.chat.Passages.clean(t)
    val key = f.text.lineSequence().first().take(60)
    // Уривок часто складається з кількох абзаців: рахуємо, де закінчується останній.
    fun hit(c: Int, b: Int, blocks: List<String>, from: Int): Hit {
        var left = f.text.length; var i = b; var at = from
        while (true) { val n = clean(blocks[i].substring(at)).length; if (n >= left - 1 || i == blocks.lastIndex) return Hit(c, b, from, (at + left).coerceAtMost(blocks[i].length), "", i); if (n > 0) left -= n + 1; i++; at = 0 }
    }
    val near = runCatching { book.chapter(f.chapter).blocks }.getOrNull(); val here = near?.getOrNull(f.block)
    if (here != null && f.offset < here.length && clean(here.substring(f.offset)).startsWith(key)) return hit(f.chapter, f.block, near, f.offset)
    for (c in book.spine.indices) { val blocks = runCatching { book.chapter(c).blocks }.getOrNull() ?: continue; blocks.forEachIndexed { b, t -> if (key in clean(t)) return hit(c, b, blocks, t.indexOf(key.take(20)).coerceAtLeast(0)) } }
    return Hit(f.chapter.coerceIn(book.spine.indices), 0, 0, 0, "")
}

@Composable
fun ReaderScreen(bookId: Long, previewId: Long, onClose: () -> Unit, onTranslate: (Long) -> Unit, onPdfPages: (() -> Unit)?, others: List<Book> = emptyList(), onFormat: (Book) -> Unit = {}, onRecognize: () -> Unit = {}, spot: io.github.goropai.chytanka.core.chat.Found? = null) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); var scan by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf<ReaderState?>(null) }; var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(bookId, previewId) {
        try {
            var b = if (bookId > 0) context.app.dao.get(bookId) else null
            val file = if (previewId > 0) File(context.app.jobDir(previewId), "result.epub") else context.app.library.epub(b ?: error("Книгу не знайдено"))
            val epub = withContext(Dispatchers.IO) { EpubBook(file).also { it.showAll = context.app.prefs.now.servicePages; it.toc; it.hidden; it.aboutPages } }
            if (b != null) b = context.app.dao.get(bookId) // нове перетворення могло перенести місце читання
            val hit = spot?.let { withContext(Dispatchers.IO) { locate(epub, it) } }
            state = ReaderState(context.applicationContext, bookId, file, epub, scope, b).also { it.share = context.app.library.shares.remove(bookId); it.visit = hit }
            if (b != null && hit == null) context.app.dao.opened(b.id, System.currentTimeMillis())
        } catch (e: CancellationException) { throw e } catch (e: NoTextLayer) { scan = true; error = "Ця книга складається зі знімків сторінок. Щоб читати її як текст, слухати чи перекладати, спершу розпізнайте текст." } catch (e: Exception) { error = e.message ?: "Не вдалося відкрити книгу" }
    }
    DisposableEffect(Unit) { onDispose { state?.save(); state?.book?.close() } }
    val s = state
    if (s != null) Reader(s, onClose, onTranslate, onPdfPages, others, onFormat) else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), Alignment.Center) {
        BackHandler(onBack = onClose)
        if (error != null) Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(error!!); Spacer(Modifier.height(16.dp))
            if (scan) Button(onRecognize) { Text("Розпізнати текст") }
            if (onPdfPages != null) Button(onPdfPages) { Text("Відкрити сторінки книги") }
            others.forEach { o -> Button({ onFormat(o) }) { Text("Відкрити ${o.kind}") } }
            TextButton(onClose) { Text(if (scan) "До бібліотеки" else "Назад") }
        } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // Індикатор читає значення пізніше за композицію, тож потрібна незмінна копія.
            val p = context.app.library.converting.collectAsStateWithLifecycle().value
            if (p != null) { CircularProgressIndicator({ p }); Spacer(Modifier.height(12.dp)); Text("Готую книгу: ${(p * 100).toInt()}%") } else CircularProgressIndicator()
        }
    }
}

@Composable
fun ReaderWindow(menu: Boolean, settings: Settings) {
    val activity = LocalContext.current as Activity
    DisposableEffect(menu, settings.brightness, settings.keepScreen, settings.orientation, settings.theme) {
        val w = activity.window; val c = WindowCompat.getInsetsController(w, w.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (menu) c.show(WindowInsetsCompat.Type.systemBars()) else c.hide(WindowInsetsCompat.Type.systemBars())
        w.attributes = w.attributes.apply { screenBrightness = if (settings.brightness < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else (settings.brightness / 100f).coerceIn(0.01f, 1f) }
        if (settings.keepScreen) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activity.requestedOrientation = when (settings.orientation) { "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        onDispose {}
    }
    DisposableEffect(Unit) { onDispose {
        val w = activity.window; WindowCompat.getInsetsController(w, w.decorView).show(WindowInsetsCompat.Type.systemBars())
        w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }; w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Reader(s: ReaderState, onClose: () -> Unit, onTranslate: (Long) -> Unit, onPdfPages: (() -> Unit)?, others: List<Book>, onFormat: (Book) -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope()
    val settings by app.prefs.flow.collectAsStateWithLifecycle()
    val speech by TtsService.state.collectAsStateWithLifecycle()
    val quotes by remember { app.dao.quotes(s.bookId) }.collectAsStateWithLifecycle(emptyList())
    val marks by remember { app.dao.bookmarks(s.bookId) }.collectAsStateWithLifecycle(emptyList())
    val record by remember { app.dao.watch(s.bookId) }.collectAsStateWithLifecycle(null)
    var sheet by remember { mutableStateOf<String?>(null) }; var translate by remember { mutableStateOf<String?>(null) }; var note by remember { mutableStateOf<Quote?>(null) }
    val theme = settings.theme; val bg = parseColor(theme.bg); val fg = parseColor(theme.fg)
    val mine = speech?.takeIf { it.bookId == s.bookId }
    val marked = marks.any { it.chapter == s.chapter && it.block == s.block && kotlin.math.abs(it.offset - s.offset) < 40 }

    ReaderWindow(s.menu || sheet != null, if (s.running) settings.copy(keepScreen = true) else settings)
    LaunchedEffect(s.auto, s.running, settings.autoText) { s.pushAuto() }
    LaunchedEffect(quotes, s.ready) { s.quotes = quotes; s.paintQuotes() }
    LaunchedEffect(mine) { if (mine != null) s.follow(mine) else if (s.ready) s.web.js("R.speak(-1,0,0)") }
    LaunchedEffect(Unit) { Keys.page.collect { d -> if (app.prefs.now.volumeKeys) { if (s.auto) app.prefs.update { it.copy(autoText = (it.autoText - d).coerceIn(AutoScroll.levels)) } else s.web.js("R.turn($d)") } } }
    DisposableEffect(settings.volumeKeys, mine?.playing) { Keys.active = settings.volumeKeys && mine?.playing != true; onDispose { Keys.active = false } }
    BackHandler { when { s.selection != null -> s.web.js("R.unselect()"); s.auto -> { s.auto = false; s.running = false }; s.menu -> s.menu = false; s.back.isNotEmpty() -> s.goBack(); else -> onClose() } }

    Box(Modifier.fillMaxSize().background(bg)) {
        val style = remember(settings, s.auto) { listOf(settings.theme, settings.fontSize, settings.lineHeight, settings.margin, settings.font, settings.justify, settings.hyphens, settings.scroll || s.auto) }
        var applied by remember { mutableStateOf(style) }; var publisher by remember { mutableStateOf(settings.publisherStyles) }
        key(s.generation) { AndroidView({ c -> ReaderWeb(c, s).also { s.web = it; it.book = s.book; s.begin() } }, Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout).padding(bottom = if (mine != null) 48.dp else 0.dp), onRelease = { it.destroy() }) }
        LaunchedEffect(style, settings.publisherStyles) {
            if (settings.publisherStyles != publisher) { publisher = settings.publisherStyles; applied = style; s.openAtCurrent() } else if (style != applied) { applied = style; s.web.restyle(s.look()) }
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(bg).padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(s.chapterTitle.orEmpty(), Modifier.weight(1f), color = fg.copy(alpha = .55f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (s.numbered) Text("${s.bookPage} / ${s.bookPages} · ${(s.progress * 100).toInt()}%", color = fg.copy(alpha = .55f), fontSize = 11.sp)
        }
        if (marked) Icon(Icons.Default.Bookmark, "Закладка", Modifier.align(Alignment.TopEnd).padding(end = 12.dp), tint = Color(0xFFE53935))
        s.error?.let { Text(it, Modifier.align(Alignment.Center).padding(32.dp), color = fg) }

        AnimatedVisibility(s.menu, Modifier.align(Alignment.TopCenter), enter = slideInVertically { -it }, exit = slideOutVertically { -it }) {
            Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
                val known by remember { app.dao.watch(s.bookId) }.collectAsStateWithLifecycle(null)
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "До бібліотеки") }
                    Column(Modifier.weight(1f)) { Text(known?.title ?: s.book.metadata.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium); Text(known?.author ?: s.book.metadata.authors.joinToString(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
                    IconButton({ sheet = "search" }) { Icon(Icons.Default.Search, "Пошук") }
                    if (s.bookId > 0) {
                        IconButton({ scope.launch { val old = marks.firstOrNull { it.chapter == s.chapter && it.block == s.block && kotlin.math.abs(it.offset - s.offset) < 40 }; if (old != null) app.dao.delete(old) else app.dao.insert(Bookmark(bookId = s.bookId, chapter = s.chapter, block = s.block, offset = s.offset, text = s.text.trim().take(120), created = System.currentTimeMillis())) } }) { Icon(if (marked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, "Закладка") }
                        IconButton({ onTranslate(s.bookId) }) { Icon(Icons.Default.Translate, "Перекласти книгу") }
                    }
                    if (onPdfPages != null) IconButton(onPdfPages) { Icon(Icons.Default.PictureAsPdf, "Сторінки книги") }
                    if (others.size == 1) TextButton({ onFormat(others[0]) }) { Text(others[0].kind) } else if (others.isNotEmpty()) Box {
                        var pick by remember { mutableStateOf(false) }; TextButton({ pick = true }) { Text("Формат") }
                        DropdownMenu(pick, { pick = false }) { others.forEach { o -> DropdownMenuItem({ Text(o.kind) }, { pick = false; onFormat(o) }) } }
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter)) {
            if (s.back.isNotEmpty() && s.selection == null && !s.auto) Surface(Modifier.padding(start = 16.dp, bottom = 28.dp).clip(CircleShape).clickable { s.goBack() }, color = MaterialTheme.colorScheme.secondaryContainer) { Row(Modifier.padding(12.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.AutoMirrored.Filled.Undo, null, Modifier.size(18.dp)); Text(" Повернутися", fontSize = 13.sp) } }
            if (s.auto && s.selection == null) AutoScrollBar(s.running, settings.autoText, setLevel = { v -> app.prefs.update { it.copy(autoText = v) } }, toggle = { s.running = !s.running }) { s.auto = false; s.running = false }
            if (mine != null) SpeechBar(s, mine) { sheet = "voice" }
            AnimatedVisibility(s.menu, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
                    Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp)) {
                        var drag by remember { mutableStateOf<Float?>(null) }
                        Text("Сторінка ${drag?.let { (it * s.bookPages).toInt().coerceAtLeast(1) } ?: s.bookPage} з ${s.bookPages}", Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                        Slider(drag ?: s.progress, { drag = it }, onValueChangeFinished = { drag?.let { s.remember(); s.openFraction(it) }; drag = null })
                        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), Arrangement.SpaceEvenly) {
                            BarButton(Icons.AutoMirrored.Filled.Toc, "Зміст") { sheet = "toc" }
                            BarButton(Icons.Default.FormatQuote, "Цитати") { sheet = "quotes" }
                            BarButton(Icons.AutoMirrored.Filled.VolumeUp, "Вголос") { if (mine == null) { TtsService.start(context, s.bookId, s.file, s.chapter, s.block, s.offset); s.menu = false } else TtsService.send(context, "stop") }
                            BarButton(Icons.Default.KeyboardDoubleArrowDown, "Прокрутка") { if (mine != null) TtsService.send(context, "stop"); s.menu = false; s.auto = true; s.running = true }
                            BarButton(Icons.Default.DarkMode, theme.title) { app.prefs.update { it.copy(theme = ReaderTheme.entries[(it.theme.ordinal + 1) % ReaderTheme.entries.size]) } }
                            BarButton(Icons.Default.TextFields, "Вигляд") { sheet = "style" }
                        }
                    }
                }
            }
            s.selection?.let { sel -> SelectionBar(s, sel, s.bookId > 0, onTranslate = { translate = sel.text }, onQuote = { color, withNote -> scope.launch {
                val q = Quote(bookId = s.bookId, chapter = s.chapter, startBlock = sel.startBlock, startOffset = sel.startOffset, endBlock = sel.endBlock, endOffset = sel.endOffset, text = sel.text, color = color, created = System.currentTimeMillis())
                val id = app.dao.insert(q); s.web.js("R.unselect()"); if (withNote) note = q.copy(id = id)
            } }) }
        }
    }
    s.image?.let { path -> ImageViewer(s.book, path) { s.image = null } }
    s.openQuote?.let { id -> quotes.firstOrNull { it.id == id }?.let { q -> QuoteDialog(q, { s.openQuote = null }) } }
    note?.let { q -> QuoteDialog(q, { note = null }) }
    translate?.let { t -> TranslateDialog(t, s.language) { translate = null } }

    if (sheet != null) Sheet({ sheet = null }, sheet != "style") {
        when (sheet) {
            "toc" -> TocSheet(s, marks, { sheet = null; s.menu = false }) 
            "quotes" -> LazyColumn(Modifier.fillMaxHeight(.8f)) {
                if (quotes.isEmpty()) item { Text("Виділіть текст, щоб додати цитату", Modifier.padding(24.dp)) }
                items(quotes, { it.id }) { q -> QuoteRow(q, null) { s.remember(); s.openAt(q.chapter, q.startBlock, q.startOffset); sheet = null; s.menu = false } }
            }
            "search" -> SearchSheet(s) { h -> s.openHit(h); sheet = null; s.menu = false }
            "style" -> StyleSheet(settings) { app.prefs.update(it) }
            "voice" -> VoiceSheet(s.language ?: record?.language)
        }
    }
}

private fun ReaderState.openAtCurrent() = open(chapter, """{"block":$block,"offset":$offset}""")

@Composable
fun BarButton(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, onClick: () -> Unit) = Column(Modifier.clip(MaterialTheme.shapes.medium).clickable(onClick = onClick).padding(4.dp, 6.dp).widthIn(min = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    // Шість кнопок мають уміститися й на вузькому екрані з великим системним шрифтом.
    val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    Icon(icon, null); Text(text, fontSize = (11 * minOf(1f, 1.15f / scale)).sp, maxLines = 1, softWrap = false)
}

@Composable
private fun SpeechBar(s: ReaderState, sp: io.github.goropai.chytanka.tts.Speech, onSettings: () -> Unit) {
    val c = LocalContext.current
    Surface(Modifier.fillMaxWidth().padding(12.dp, 0.dp, 12.dp, 26.dp), shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column {
            sp.error?.let { Text(it, Modifier.padding(16.dp, 10.dp, 16.dp, 0.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton({ TtsService.send(c, "stop") }) { Icon(Icons.Default.Close, "Завершити") }
                IconButton({ TtsService.send(c, "prev") }) { Icon(Icons.Default.SkipPrevious, "Попереднє речення") }
                FilledIconButton({ TtsService.send(c, "toggle") }) { Icon(if (sp.playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (sp.playing) "Пауза" else "Читати") }
                IconButton({ TtsService.send(c, "next") }) { Icon(Icons.Default.SkipNext, "Наступне речення") }
                IconButton(onSettings) { Icon(Icons.Default.Tune, "Голос і швидкість") }
            }
        }
    }
}

@Composable
private fun SelectionBar(s: ReaderState, sel: Selection, canQuote: Boolean, onTranslate: () -> Unit, onQuote: (Int, Boolean) -> Unit) {
    val c = LocalContext.current
    Surface(Modifier.fillMaxWidth().navigationBarsPadding(), tonalElevation = 6.dp, shadowElevation = 8.dp) {
        Column(Modifier.padding(6.dp)) {
            if (canQuote) Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) { quoteColors.forEachIndexed { i, col -> IconButton({ onQuote(i, false) }) { Box(Modifier.size(28.dp).background(col, CircleShape)) } } }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.SpaceEvenly) {
                BarButton(Icons.Default.ContentCopy, "Копіювати") { c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", sel.text)); s.web.js("R.unselect()") }
                if (canQuote) BarButton(Icons.Default.EditNote, "Нотатка") { onQuote(0, true) }
                BarButton(Icons.Default.Translate, "Переклад", onTranslate)
                BarButton(Icons.AutoMirrored.Filled.VolumeUp, "Звідси") { TtsService.start(c, s.bookId, s.file, s.chapter, sel.startBlock, sel.startOffset); s.web.js("R.unselect()") }
                BarButton(Icons.Default.Share, "Надіслати") { c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "«${sel.text}»\n${s.book.metadata.title}"), null)) }
            }
        }
    }
}

@Composable
private fun TocSheet(s: ReaderState, marks: List<Bookmark>, close: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }; val scope = rememberCoroutineScope(); val app = LocalContext.current.app
    Column(Modifier.fillMaxHeight(.9f)) {
        val screen = androidx.compose.ui.platform.LocalConfiguration.current
        // Коли три вкладки не вміщаються (вузький екран чи великий шрифт), рядок прокручується, а не обрізає написи.
        val row: @Composable (@Composable () -> Unit) -> Unit = { c -> if (screen.screenWidthDp / screen.fontScale < 350) ScrollableTabRow(tab, edgePadding = 0.dp, tabs = c) else TabRow(tab, tabs = c) }
        row { Tab(tab == 0, { tab = 0 }, text = { Text("Зміст") }); Tab(tab == 1, { tab = 1 }, text = { Text("Закладки (${marks.size})", maxLines = 1) }); Tab(tab == 2, { tab = 2 }, text = { Text("Про книгу", maxLines = 1) }) }
        if (tab == 0) {
            // Подяки, відомості про автора тощо - у вкладці «Про книгу».
            val toc = remember { s.book.toc.filter { it.spineIndex !in s.book.hidden } }; val now = toc.indexOf(s.tocAt(s.chapter))
            LazyColumn(state = rememberLazyListState((now - 3).coerceAtLeast(0))) {
                itemsIndexed(toc) { i, t -> Text(t.title, Modifier.fillMaxWidth().clickable { s.openToc(t); close() }.padding(start = (20 + t.depth * 18).dp, end = 16.dp, top = 11.dp, bottom = 11.dp), fontWeight = if (i == now) FontWeight.Bold else null, color = if (i == now) MaterialTheme.colorScheme.primary else Color.Unspecified) }
            }
        } else if (tab == 2) AboutTab(s) else LazyColumn(Modifier.fillMaxSize()) {
            if (marks.isEmpty()) item { Text("Закладок ще немає", Modifier.padding(24.dp)) }
            items(marks, { it.id }) { m -> ListItem({ Text(m.text.ifBlank { "Розділ ${m.chapter + 1}" }, maxLines = 2, overflow = TextOverflow.Ellipsis) }, Modifier.clickable { s.remember(); s.openAt(m.chapter, m.block, m.offset); close() },
                supportingContent = { Text(s.tocAt(m.chapter)?.title.orEmpty(), maxLines = 1) }, trailingContent = { IconButton({ scope.launch { app.dao.delete(m) } }) { Icon(Icons.Default.Delete, "Видалити") } }) }
        }
    }
}

private class About(val cover: androidx.compose.ui.graphics.ImageBitmap?, val facts: List<Pair<String, String>>, val pages: List<String>)

/** Обкладинка, вихідні дані й тексти службових сторінок, яких немає під час гортання. */
@Composable
private fun AboutTab(s: ReaderState) {
    val app = LocalContext.current.app; val known by remember { app.dao.watch(s.bookId) }.collectAsStateWithLifecycle(null)
    val about by produceState<About?>(null) { value = withContext(Dispatchers.IO) {
        val pages = s.book.aboutPages.sorted().map { s.book.aboutText(it) }.filter { it.any(Char::isLetter) }
        // У перетвореній книзі першим зображенням буває рисунок із тексту, тому для неї беремо знімок обкладинки з бібліотеки.
        val own = app.dao.get(s.bookId); fun saved() = runCatching { own?.cover?.let { android.graphics.BitmapFactory.decodeFile(it)?.asImageBitmap() } }.getOrNull()
        val cover = (if (own != null && (own.format != "epub" || app.library.hasChosenCover(own.id))) saved() else null) ?: runCatching { s.book.coverPath?.let { s.book.bytes(it) }?.let { d ->
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }; android.graphics.BitmapFactory.decodeByteArray(d, 0, d.size, o)
            o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / 900); o.inJustDecodeBounds = false; android.graphics.BitmapFactory.decodeByteArray(d, 0, d.size, o)?.asImageBitmap() } }.getOrNull()
            ?: saved()
        About(cover, AboutBook.facts(pages.joinToString("\n"), s.book.publisher, s.book.metadata), pages)
    } }
    val a = about ?: return
    androidx.compose.foundation.text.selection.SelectionContainer { LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp)) {
        a.cover?.let { c -> item { Image(c, "Обкладинка", Modifier.fillMaxWidth().heightIn(max = 280.dp).padding(bottom = 16.dp)) } }
        item { Column(Modifier.padding(bottom = 12.dp)) { Text(known?.title ?: s.book.metadata.title, style = MaterialTheme.typography.titleLarge); Text(known?.author ?: s.book.metadata.authors.joinToString()) } }
        items(a.facts) { (k, v) -> Row(Modifier.padding(vertical = 3.dp)) { Text(k, Modifier.width(120.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); Text(v) } }
        s.book.metadata.description?.takeIf { it.isNotBlank() }?.let { d -> item { Text(d, Modifier.padding(top = 12.dp)) } }
        items(a.pages) { t -> Column { HorizontalDivider(Modifier.padding(vertical = 14.dp)); Text(t) } }
    } }
}

@Composable
private fun SearchSheet(s: ReaderState, open: (Hit) -> Unit) {
    var q by remember { mutableStateOf("") }; val hits = remember { mutableStateListOf<Hit>() }; var busy by remember { mutableStateOf(false) }
    LaunchedEffect(q) {
        hits.clear(); if (q.trim().length < 2) return@LaunchedEffect
        delay(350); busy = true
        for (c in s.book.spine.indices) { if (c in s.book.hidden && c in s.book.contentsPages) continue
            val found = withContext(Dispatchers.IO) { runCatching { s.book.chapter(c).blocks }.getOrDefault(emptyList()).flatMapIndexed { b, t ->
                generateSequence(t.indexOf(q.trim(), 0, true)) { t.indexOf(q.trim(), it + 1, true) }.takeWhile { it >= 0 }.map { Hit(c, b, it, it + q.trim().length, t.substring((it - 50).coerceAtLeast(0), (it + 90).coerceAtMost(t.length)).replace(Regex("\\s+"), " ")) }.toList()
            } }
            hits += found; if (hits.size > 500) break
        }
        busy = false
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(150); runCatching { focus.requestFocus() } } // вікно має встигнути з'явитися
    Column(Modifier.fillMaxHeight(.9f)) {
        OutlinedTextField(q, { q = it }, Modifier.focusRequester(focus).fillMaxWidth().padding(16.dp, 0.dp), placeholder = { Text("Пошук у книзі") }, singleLine = true, leadingIcon = { Icon(Icons.Default.Search, null) })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp, 6.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            if (!busy && q.trim().length >= 2 && hits.isEmpty()) item { Text("Нічого не знайдено", Modifier.padding(24.dp)) }
            items(hits) { h -> ListItem({ Text("…${h.snippet}…") }, Modifier.clickable { open(h) }, supportingContent = { Text(s.tocAt(h.chapter)?.title.orEmpty(), maxLines = 1) }) }
        }
    }
}

@Composable
private fun StyleSheet(s: Settings, set: ((Settings) -> Settings) -> Unit) = Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 32.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { ReaderTheme.entries.forEach { t ->
        Box(Modifier.size(56.dp).background(parseColor(t.bg), CircleShape).border(if (t == s.theme) 3.dp else 1.dp, if (t == s.theme) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape).clickable { set { it.copy(theme = t) } }, Alignment.Center) { Text("Аа", color = parseColor(t.fg)) }
    } }
    Stepper("Розмір шрифту", "${s.fontSize}", { set { it.copy(fontSize = (it.fontSize - 1).coerceAtLeast(10)) } }, { set { it.copy(fontSize = (it.fontSize + 1).coerceAtMost(40)) } })
    Stepper("Міжрядковий інтервал", "${s.lineHeight}%", { set { it.copy(lineHeight = (it.lineHeight - 10).coerceAtLeast(100)) } }, { set { it.copy(lineHeight = (it.lineHeight + 10).coerceAtMost(240)) } })
    Stepper("Поля", "${s.margin}", { set { it.copy(margin = (it.margin - 4).coerceAtLeast(4)) } }, { set { it.copy(margin = (it.margin + 4).coerceAtMost(64)) } })
    Choice(listOf("serif" to "Із зарубками", "sans-serif" to "Без зарубок", "sans-serif-condensed" to "Вузький", "monospace" to "Моно"), s.font) { v -> set { it.copy(font = v) } }
    Choice(listOf("p" to "Сторінки", "s" to "Прокрутка"), if (s.scroll) "s" else "p") { v -> set { it.copy(scroll = v == "s") } }
    Choice(listOf("auto" to "Автоповорот", "portrait" to "Книжкова", "landscape" to "Альбомна"), s.orientation) { v -> set { it.copy(orientation = v) } }
    Toggle("Вирівнювати за шириною", s.justify) { v -> set { it.copy(justify = v) } }
    Toggle("Переноси слів", s.hyphens) { v -> set { it.copy(hyphens = v) } }
    Toggle("Стилі видавця", s.publisherStyles) { v -> set { it.copy(publisherStyles = v) } }
    Toggle("Гортати кнопками гучності", s.volumeKeys) { v -> set { it.copy(volumeKeys = v) } }
    Toggle("Не вимикати екран", s.keepScreen) { v -> set { it.copy(keepScreen = v) } }
    Toggle("Системна яскравість", s.brightness < 0) { v -> set { it.copy(brightness = if (v) -1 else 50) } }
    if (s.brightness >= 0) Slider(s.brightness / 100f, { v -> set { it.copy(brightness = (v * 100).toInt()) } })
}

@Composable
private fun Stepper(title: String, value: String, minus: () -> Unit, plus: () -> Unit) = Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(title, Modifier.weight(1f)); IconButton(minus) { Icon(Icons.Default.Remove, "Менше") }; Text(value, Modifier.widthIn(44.dp)); IconButton(plus) { Icon(Icons.Default.Add, "Більше") }
}

@Composable
fun Toggle(title: String, value: Boolean, note: String? = null, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().clickable { set(!value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text(title); note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }; Switch(value, set)
}

@Composable
fun Choice(options: List<Pair<String, String>>, value: String, set: (String) -> Unit) = Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) { options.forEach { (k, t) -> FilterChip(k == value, { set(k) }, { Text(t) }) } }

@Composable
fun VoiceSheet(language: String?, modifier: Modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 32.dp)) {
    val context = LocalContext.current; val prefs = context.app.prefs; val s by prefs.flow.collectAsStateWithLifecycle(); val lang = language ?: "uk"
    var voices by remember { mutableStateOf<List<android.speech.tts.Voice>>(emptyList()) }
    DisposableEffect(lang) {
        var t: android.speech.tts.TextToSpeech? = null
        t = android.speech.tts.TextToSpeech(context) { ok -> if (ok == 0) voices = runCatching { t?.voices?.filter { it.locale.language == java.util.Locale(lang).language && "notInstalled" !in it.features }?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.quality }.thenBy { it.name }) }.getOrNull().orEmpty() }
        onDispose { t?.shutdown() }
    }
    fun apply(f: (Settings) -> Settings) { prefs.update(f); TtsService.send(context, "retune") }
    Column(modifier) {
        var speed by remember { mutableFloatStateOf(s.ttsSpeed) }; var pitch by remember { mutableFloatStateOf(s.ttsPitch) }
        Text("Швидкість: %.1f×".format(speed)); Slider(speed, { speed = (it * 10).toInt() / 10f }, valueRange = .5f..3f, onValueChangeFinished = { apply { it.copy(ttsSpeed = speed) } })
        Text("Висота голосу: %.1f".format(pitch)); Slider(pitch, { pitch = (it * 10).toInt() / 10f }, valueRange = .5f..2f, onValueChangeFinished = { apply { it.copy(ttsPitch = pitch) } })
        SleepRow { TtsService.send(context, "toggle") }
        Text("Голос (${java.util.Locale(lang).getDisplayLanguage(java.util.Locale("uk"))})", Modifier.padding(top = 12.dp), fontWeight = FontWeight.Medium)
        if (voices.isEmpty()) Text("Голосів для цієї мови не знайдено", style = MaterialTheme.typography.bodySmall)
        voices.forEachIndexed { i, v -> Row(Modifier.fillMaxWidth().clickable { apply { it.copy(ttsVoices = it.ttsVoices + (v.locale.language to v.name)) } }, verticalAlignment = Alignment.CenterVertically) { RadioButton(s.ttsVoices[v.locale.language] == v.name, null, Modifier.padding(8.dp)); Text("Голос ${i + 1}" + if (v.isNetworkConnectionRequired) " · потребує інтернету" else " · офлайн") } }
        TextButton({ runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }) { Text("Налаштування синтезатора") }
    }
}

@Composable
fun SleepRow(pause: () -> Unit) {
    val c = LocalContext.current; val until by SleepTimer.until.collectAsStateWithLifecycle()
    Text(until?.let { "Таймер сну: до " + java.text.SimpleDateFormat("HH:mm", java.util.Locale("uk")).format(it) } ?: "Таймер сну", Modifier.padding(top = 8.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { listOf(null to "Вимк.", 10 to "10 хв", 20 to "20 хв", 30 to "30 хв", 45 to "45 хв", 60 to "1 год").forEach { (m, t) -> FilterChip(m == null && until == null, { SleepTimer.set(c, m, pause) }, { Text(t) }) } }
}

@Composable
fun QuoteRow(q: Quote, title: String?, open: () -> Unit) = Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(16.dp, 10.dp)) {
    Box(Modifier.width(4.dp).height(48.dp).background(quoteColors[q.color.coerceIn(0, 3)])); Spacer(Modifier.width(12.dp))
    Column { Text(q.text, maxLines = 6, overflow = TextOverflow.Ellipsis); if (q.note.isNotBlank()) Text(q.note, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall); title?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
}

@Composable
private fun QuoteDialog(q: Quote, close: () -> Unit) {
    val app = LocalContext.current.app; val scope = rememberCoroutineScope(); var note by remember { mutableStateOf(q.note) }; var color by remember { mutableIntStateOf(q.color) }
    AlertDialog(close, title = { Text("Цитата") }, text = { Column {
        Text(q.text, maxLines = 5, overflow = TextOverflow.Ellipsis)
        Row(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(10.dp)) { quoteColors.forEachIndexed { i, c -> Box(Modifier.size(30.dp).background(c, CircleShape).border(if (i == color) 3.dp else 0.dp, MaterialTheme.colorScheme.onSurface, CircleShape).clickable { color = i }) } }
        OutlinedTextField(note, { note = it }, label = { Text("Нотатка") }, minLines = 2)
    } }, confirmButton = { TextButton({ scope.launch { app.dao.update(q.copy(note = note.trim(), color = color)); close() } }) { Text("Зберегти") } }, dismissButton = { TextButton({ scope.launch { app.dao.delete(q); close() } }) { Text("Видалити") } })
}

@Composable
private fun TranslateDialog(text: String, language: String?, close: () -> Unit) {
    val c = LocalContext.current; var result by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(text) { result = try { QuickTranslate.run(c, text.take(4000), language) } catch (e: CancellationException) { throw e } catch (e: Exception) { "Не вдалося перекласти: ${e.message}" } }
    AlertDialog(close, confirmButton = { TextButton(close) { Text("Закрити") } }, text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(12.dp)); if (result == null) CircularProgressIndicator() else androidx.compose.foundation.text.selection.SelectionContainer { Text(result!!) } } })
}

@Composable
private fun ImageViewer(book: EpubBook, path: String, close: () -> Unit) {
    val bmp by produceState<android.graphics.Bitmap?>(null, path) { value = withContext(Dispatchers.IO) { runCatching { book.bytes(path)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull() } }
    var scale by remember { mutableFloatStateOf(1f) }; var x by remember { mutableFloatStateOf(0f) }; var y by remember { mutableFloatStateOf(0f) }
    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize().background(Color(0xF2FFFFFF)).transformable(rememberTransformableState { z, p, _ -> scale = (scale * z).coerceIn(1f, 8f); x += p.x; y += p.y; if (scale == 1f) { x = 0f; y = 0f } }).clickable(onClick = close), Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = x; translationY = y }, contentScale = ContentScale.Fit) }
    }
}
