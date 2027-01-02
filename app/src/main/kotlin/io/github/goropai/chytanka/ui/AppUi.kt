package io.github.goropai.chytanka.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import io.github.goropai.chytanka.core.convert.Archives
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.CoverFinder
import io.github.goropai.chytanka.core.book.CoverHit
import io.github.goropai.chytanka.core.translate.GeminiEngine
import io.github.goropai.chytanka.core.translate.Prompts
import io.github.goropai.chytanka.data.*
import io.github.goropai.chytanka.translate.Engines
import io.github.goropai.chytanka.update.UpdateState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Кнопки гучності для гортання; активні лише у відкритій книзі. */
object Keys { @Volatile var active = false; val page = MutableSharedFlow<Int>(extraBufferCapacity = 8) }

sealed interface Route {
    data object Home : Route; data object Audio : Route; data object Translations : Route; data object Settings : Route
    data class Read(val id: Long, val spot: io.github.goropai.chytanka.core.chat.Found? = null) : Route; /** [book] > 0 - нова розмова лише про цю книгу. */ data class Talk(val book: Long = 0, val key: Long = 0) : Route; data class Pdf(val id: Long) : Route; data class Preview(val job: Long) : Route; data class Player(val id: Long) : Route; data class Ocr(val id: Long) : Route
}

/** Швидкі фільтри розділу «Книги та документи»; «Читаю» збігається з розділом «Читаю зараз». */
private enum class Quick(val title: String, val fits: (Book) -> Boolean) { READING("Читаю", { it.opened > 0 && !it.finished }), DONE("Прочитано", { it.finished }), NEW("Не розпочато", { it.opened == 0L && !it.finished }) }

enum class Section(val title: String, val icon: ImageVector) {
    READING("Читаю зараз", Icons.AutoMirrored.Filled.MenuBook), ALL("Книги та документи", Icons.AutoMirrored.Filled.LibraryBooks), AUDIO("Аудіокниги", Icons.Default.Headphones), FAVORITE("Вибране", Icons.Default.Star),
    AUTHORS("Автори", Icons.Default.Person), SERIES("Серії", Icons.Default.Layers), SHELVES("Добірки", Icons.Default.CollectionsBookmark), FORMATS("Формати", Icons.Default.Description),
    FOLDERS("Теки", Icons.Default.Folder), QUOTES("Цитати", Icons.Default.FormatQuote), TRASH("Кошик", Icons.Default.Delete), EXCLUDED("Виключені", Icons.Default.VisibilityOff),
}

@Composable
fun AppUi(routes: Flow<Route>) {
    val context = LocalContext.current; val app = context.app; val s by app.prefs.flow.collectAsStateWithLifecycle()
    val stack = remember { mutableStateListOf<Route>(Route.Home) }
    fun go(r: Route) { if (stack.last() != r) stack += r }
    fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    // «Аудіокниги» - розділ головного екрана, тому перехід із сповіщення лише перемикає розділ.
    var jump by remember { mutableStateOf<Section?>(null) }
    LaunchedEffect(Unit) { routes.collect { r -> while (stack.size > 1) back(); if (r == Route.Audio) jump = Section.AUDIO else go(r) } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { app.scope.launch { app.library.scan() } }
    val dark = when (s.appDark) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val scheme = when { Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context); Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context); dark -> darkColorScheme(); else -> lightColorScheme(primary = Color(0xFF1F5F7A)) }
    MaterialTheme(scheme) {
        val top = stack.last()
        if (stack.size > 1 && top !is Route.Read && top !is Route.Preview) BackHandler { back() }
        Surface(Modifier.fillMaxSize()) {
            when (top) {
                // Головний екран лишається в композиції, щоб зберегти прокрутку й розділ.
                Route.Home, Route.Audio -> Unit
                is Route.Player -> PlayerScreen(top.id) { back() }
                Route.Translations -> TranslationsScreen({ back() }, { go(Route.Preview(it)) }, { go(Route.Read(it)) }, { go(Route.Settings) })
                Route.Settings -> SettingsScreen { back() }
                is Route.Read -> key(top) { BookGate(top.id, { back() }, { go(Route.Settings) }, { go(Route.Translations) }, { stack[stack.lastIndex] = Route.Pdf(top.id) }, { stack[stack.lastIndex] = page(it) }, { stack[stack.lastIndex] = Route.Ocr(top.id) }, top.spot) }
                is Route.Talk -> Unit
                is Route.Ocr -> key(top) { OcrScreen(top.id, { back() }, { stack[stack.lastIndex] = Route.Read(top.id) }, { go(Route.Settings) }) }
                is Route.Preview -> key(top) { ReaderScreen(0, top.job, { back() }, {}, null) }
                is Route.Pdf -> key(top) {
                    val forms by produceState<List<Book>?>(null, top) { value = app.library.forms(top.id) }
                    forms?.let { f -> PdfScreen(top.id, { back() }, f.filter { it.id != top.id && !it.paged }, { to -> app.scope.launch { app.library.carry(top.id, to.id); withContext(Dispatchers.Main) { stack[stack.lastIndex] = page(to) } } }) { stack[stack.lastIndex] = Route.Read(top.id) } }
                }
            }
            val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (top is Route.Talk) holder.SaveableStateProvider("talk") { ChatScreen(top.book, top.key, { back() }, ::go) }
            if (top == Route.Home) holder.SaveableStateProvider("home") { Home(jump, { jump = null }, ::go) }
        }
        UpdateDialog()
    }
}

@Composable
private fun BookGate(id: Long, back: () -> Unit, settings: () -> Unit, translations: () -> Unit, pages: () -> Unit, format: (Book) -> Unit, recognize: () -> Unit, spot: io.github.goropai.chytanka.core.chat.Found?) {
    val app = LocalContext.current.app; var ask by remember { mutableStateOf(false) }
    val book by remember { app.dao.watch(id) }.collectAsStateWithLifecycle(null)
    val others by produceState(emptyList<Book>(), id) { value = app.library.forms(id).filter { it.id != id } }
    ReaderScreen(id, 0, back, { ask = true }, if (book?.paged == true) { { app.scope.launch { app.dao.textMode(id, false) }; pages() } } else null, others.filter { book?.paged != true || !it.paged }, { to -> app.scope.launch { app.library.carry(id, to.id); withContext(Dispatchers.Main) { format(to) } } }, recognize, spot)
    if (ask) book?.let { TranslateBookDialog(it, { ask = false }, settings, translations) }
}

/** Вибраний формат: PDF і DjVu завжди сторінками. */
private fun page(b: Book): Route = if (b.paged) Route.Pdf(b.id) else Route.Read(b.id)
private fun open(b: Book): Route = if (b.paged && !b.textMode) Route.Pdf(b.id) else Route.Read(b.id)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun Home(jump: Section?, jumped: () -> Unit, go: (Route) -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed); val s by app.prefs.flow.collectAsStateWithLifecycle()
    val every by remember { app.dao.all() }.collectAsStateWithLifecycle(null)
    val shelves by remember { app.dao.shelves() }.collectAsStateWithLifecycle(emptyList()); val links by remember { app.dao.shelfBooks() }.collectAsStateWithLifecycle(emptyList())
    val quotes by remember { app.dao.allQuotes() }.collectAsStateWithLifecycle(emptyList()); val jobs by remember { app.dao.translations() }.collectAsStateWithLifecycle(emptyList())
    val audio by remember { app.dao.audio() }.collectAsStateWithLifecycle(null)
    val scanning by app.library.scanning.collectAsStateWithLifecycle()
    var sectionName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(Section.READING.name) }; val section = Section.entries.firstOrNull { it.name == sectionName } ?: Section.READING
    var group by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }; var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(jump) { if (jump != null) { sectionName = jump.name; group = null; query = null; jumped() } }
    var menuFor by remember { mutableStateOf<Book?>(null) }; var sortMenu by remember { mutableStateOf(false) }; var newShelf by remember { mutableStateOf(false) }
    var access by remember { mutableStateOf(app.library.hasAccess()) }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access = app.library.hasAccess(); app.scope.launch { app.library.scan() } }
    val focus = remember { FocusRequester() }; val searching = query != null
    LaunchedEffect(searching) { if (query == "") runCatching { focus.requestFocus() } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access = app.library.hasAccess() }
    BackHandler(drawer.isOpen || group != null || query != null) { when { drawer.isOpen -> scope.launch { drawer.close() }; query != null -> query = null; else -> group = null } }

    val all = every.orEmpty(); val titles = remember(all) { Title.of(all.filter { it.shown }) }; val excluded = remember(all) { Title.of(all.filter { it.excluded && !it.trashed && !it.missing }) }; val binned = remember(all) { Title.of(all.filter { it.trashed && !it.missing }) }
    val live = remember(titles) { titles.map { it.lead } }; val byLead = remember(titles, binned, excluded) { (binned + excluded + titles).associateBy { it.lead.id } }
    fun forms(b: Book) = byLead[b.id]?.forms ?: listOf(b)
    /** Відкрити книгу: у розділі «Формати» - саме в тому форматі, що вибрано. */
    fun enter(b: Book) {
        val f = forms(b); val chosen = if (section == Section.FORMATS && group != null) f.firstOrNull { it.kind == group } else null; val text = f.firstOrNull { !it.paged }
        when {
            chosen != null && chosen.id != b.id -> scope.launch { app.library.carry(b.id, chosen.id); go(page(chosen)) }
            // PDF чи DjVu читали перетвореним на текст, а тепер поруч є справжній текстовий файл.
            b.paged && b.textMode && text != null -> scope.launch { app.dao.textMode(b.id, false); if (chosen == null) app.library.carry(b.id, text.id); go(page(chosen ?: text)) }
            else -> go(open(b))
        }
    }
    fun folder(b: Book) = b.folder
    fun groups(b: Book): List<String> = when (section) {
        Section.AUTHORS -> b.author.split(", ").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("Невідомий автор") }
        Section.SERIES -> listOfNotNull(b.series); Section.FORMATS -> byLead[b.id]?.kinds ?: listOf(b.kind); Section.FOLDERS -> listOf(folder(b))
        Section.SHELVES -> shelves.filter { sh -> links.any { l -> l.shelfId == sh.id && forms(b).any { it.id == l.bookId } } }.map { it.name }; else -> emptyList()
    }
    val grouped = section in setOf(Section.AUTHORS, Section.SERIES, Section.FORMATS, Section.FOLDERS, Section.SHELVES)
    var quickName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }; val quick = Quick.entries.firstOrNull { it.name == quickName }
    val list = remember(all, section, group, query, s.sort, links, shelves, quick) {
        val q = query?.trim().orEmpty()
        val base = if (q.isNotEmpty()) live.filter { b -> (forms(b) + b).any { q.lowercase() in it.title.lowercase() || q.lowercase() in it.author.lowercase() || q.lowercase() in it.path.lowercase() } } else when (section) {
            Section.READING -> live.filter { it.opened > 0 && !it.finished }; Section.FAVORITE -> live.filter { it.favorite }
            Section.TRASH -> binned.map { it.lead }; Section.EXCLUDED -> excluded.map { it.lead }; else -> if (grouped) live.filter { group in groups(it) } else if (quick != null) live.filter(quick.fits) else live
        }
        when { section == Section.READING && q.isEmpty() -> base.sortedByDescending { it.opened }; section == Section.SERIES -> base.sortedWith(compareBy({ it.seriesIndex?.toFloatOrNull() ?: 9999f }, { it.title }))
            s.sort == "title" -> base.sortedWith { a, b -> Library.natural.compare(a.title, b.title) }; s.sort == "author" -> base.sortedBy { it.author.lowercase().ifEmpty { "яяя" } }; s.sort == "added" -> base.sortedByDescending { it.added }; s.sort == "size" -> base.sortedByDescending { it.size }
            else -> base.sortedWith(compareByDescending<Book> { it.opened }.thenByDescending { it.added }.thenBy { it.title }) }
    }

    val staged = section == Section.FAVORITE && query.isNullOrBlank()
    // У «Вибраному» книги йдуть частинами; порожні частини не показуємо.
    val parts: List<Pair<Stage?, List<Book>>> = if (staged) Stage.entries.map { st -> st to list.filter { it.stage == st } }.filter { it.second.isNotEmpty() } else listOf(null to list)

    ModalNavigationDrawer({
        ModalDrawerSheet(Modifier.widthIn(max = 320.dp)) { Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text("Читанка", Modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
            @Composable fun item(title: String, icon: ImageVector, selected: Boolean, badge: Int?, click: () -> Unit) = NavigationDrawerItem({ Text(title) }, selected, { scope.launch { drawer.close(); click() } }, icon = { Icon(icon, null) }, badge = { if (badge != null && badge > 0) Text("$badge") })
            Section.entries.filter { it != Section.TRASH && it != Section.EXCLUDED }.forEach { x ->
                item(x.title, x.icon, x == section, when (x) { Section.READING -> live.count { it.opened > 0 && !it.finished }; Section.ALL -> live.size; Section.FAVORITE -> live.count { it.favorite }; Section.QUOTES -> quotes.size; Section.AUDIO -> audio?.size; else -> null }) { sectionName = x.name; group = null; query = null }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            item("Співрозмовник", Icons.Default.Forum, false, null) { go(Route.Talk()) }
            item("Переклади", Icons.Default.Translate, false, jobs.size) { go(Route.Translations) }
            item(Section.TRASH.title, Section.TRASH.icon, section == Section.TRASH, binned.size) { sectionName = Section.TRASH.name; group = null; query = null }
            item(Section.EXCLUDED.title, Section.EXCLUDED.icon, section == Section.EXCLUDED, excluded.size) { sectionName = Section.EXCLUDED.name; group = null; query = null }
            item("Налаштування", Icons.Default.Settings, false, null) { go(Route.Settings) }
        } }
    }, drawerState = drawer) {
        Scaffold(topBar = {
            TopAppBar({ if (query != null) TextField(query!!, { query = it }, Modifier.focusRequester(focus), placeholder = { Text("Назва, автор або файл") }, singleLine = true, colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent)) else Text(group?.let { if (section == Section.FOLDERS) File(it).name else it } ?: section.title, maxLines = 1, overflow = TextOverflow.Ellipsis, autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(14.sp, 22.sp)) },
                navigationIcon = { if (group != null || query != null) IconButton({ if (query != null) query = null else group = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } else IconButton({ scope.launch { drawer.open() } }) { Icon(Icons.Default.Menu, "Меню") } },
                actions = {
                    if (query == null) IconButton({ query = "" }) { Icon(Icons.Default.Search, "Пошук") }
                    if (section == Section.SHELVES && group == null) IconButton({ newShelf = true }) { Icon(Icons.Default.Add, "Нова добірка") }
                    if (section != Section.AUDIO) IconButton({ app.prefs.update { it.copy(grid = !it.grid) } }) { Icon(if (s.grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView, "Вигляд списку") }
                    if (section != Section.AUDIO) Box { IconButton({ sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Сортування") }
                        DropdownMenu(sortMenu, { sortMenu = false }) { listOf("opened" to "За часом читання", "added" to "За часом додавання", "title" to "За назвою", "author" to "За автором", "size" to "За розміром").forEach { (k, t) -> DropdownMenuItem({ Text(t, fontWeight = if (k == s.sort) FontWeight.Bold else null) }, { app.prefs.update { it.copy(sort = k) }; sortMenu = false }) } } }
                })
        }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                if (scanning != null) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(scanning!!, Modifier.padding(16.dp, 4.dp), style = MaterialTheme.typography.bodySmall) }
                if (!access) Card(Modifier.fillMaxWidth().padding(16.dp)) { Column(Modifier.padding(16.dp)) {
                    Text("Дозвольте доступ до файлів, щоб знайти книги на телефоні."); Spacer(Modifier.height(8.dp))
                    Button({ if (Build.VERSION.SDK_INT >= 30) context.startActivity(Intent(ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))) else legacy.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }) { Text("Надати доступ") }
                } }
                // Повторне торкання вимикає фільтр. Пошук іде по всіх книгах, тому на цей час фільтри сховано.
                if (section == Section.ALL && query == null && live.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                    Quick.entries.forEach { f -> FilterChip(quick == f, { quickName = if (quick == f) null else f.name }, { Text("${f.title} · ${live.count(f.fits)}") }) }
                }
                when {
                    section == Section.AUDIO -> audio?.let { AudioList(it, query) { id -> go(Route.Player(id)) } }
                    section == Section.QUOTES && query == null -> LazyColumn { if (quotes.isEmpty()) item { Empty("Тут з'являться виділені цитати") }; items(quotes, { it.id }) { q -> val b = all.firstOrNull { it.id == q.bookId }; QuoteRow(q, b?.title) { b?.let { scope.launch { app.dao.position(it.id, q.chapter, q.startBlock, q.startOffset, it.progress, System.currentTimeMillis()); if (it.paged) app.dao.textMode(it.id, true); go(Route.Read(it.id)) } } } } }
                    grouped && group == null && query == null -> {
                        val gs = if (section == Section.SHELVES) shelves.map { sh -> sh.name to live.count { b -> links.any { l -> l.shelfId == sh.id && forms(b).any { it.id == l.bookId } } } } else live.flatMap { groups(it) }.groupingBy { it }.eachCount().toList().sortedWith { a, b -> Library.natural.compare(a.first, b.first) }
                        LazyColumn { if (gs.isEmpty()) item { Empty("Поки порожньо") }; items(gs) { (g, n) -> ListItem({ Text(if (section == Section.FOLDERS) File(g).name else g) }, Modifier.clickable { group = g }, leadingContent = { Icon(section.icon, null) }, supportingContent = if (section == Section.FOLDERS) { { Text(g, maxLines = 1, overflow = TextOverflow.StartEllipsis) } } else null,
                            trailingContent = { Row(verticalAlignment = Alignment.CenterVertically) { Text("$n"); if (section == Section.SHELVES) IconButton({ shelves.firstOrNull { it.name == g }?.let { sh -> scope.launch { app.dao.delete(sh) } } }) { Icon(Icons.Default.Delete, "Видалити добірку") } } }) } }
                    }
                    list.isEmpty() -> if (every != null) Empty(when { query != null -> "Нічого не знайдено"; section == Section.ALL && quick != null -> "Таких книг немає"; section == Section.READING -> "Відкрийте книгу, і вона з'явиться тут"; section == Section.FAVORITE -> "Щоб додати книгу, відкрийте її меню й виберіть «Вибране»"; section == Section.EXCLUDED -> "Тут з'являться документи, які ви виключите з бібліотеки через їхнє меню. Файли лишаються на телефоні."; else -> "Поки порожньо" })
                    s.grid -> LazyVerticalGrid(GridCells.Adaptive(112.dp), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { parts.forEach { (st, books) -> if (st != null) item(st.name, { GridItemSpan(maxLineSpan) }) { StageTitle(st, books.size, 0.dp) }; items(books, { it.id }) { b ->
                        Column(Modifier.combinedClickable(onLongClick = { menuFor = b }, onClick = { enter(b) })) { Cover(b, Modifier.fillMaxWidth().aspectRatio(.68f)); if (b.progress > 0) LinearProgressIndicator({ b.progress }, Modifier.fillMaxWidth()); Text(b.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) } } } }
                    else -> LazyColumn(Modifier.fillMaxSize()) { parts.forEach { (st, books) -> if (st != null) item(st.name) { StageTitle(st, books.size, 16.dp) }; items(books, { it.id }) { b -> BookRow(b, forms(b), { enter(b) }) { menuFor = b } } } }
                }
            }
        }
    }
    if (newShelf) { var name by remember { mutableStateOf("") }; AlertDialog({ newShelf = false }, title = { Text("Нова добірка") }, text = { OutlinedTextField(name, { name = it }, singleLine = true) }, confirmButton = { TextButton({ if (name.isNotBlank()) scope.launch { app.dao.insert(Shelf(name = name.trim())) }; newShelf = false }) { Text("Створити") } }) }
    menuFor?.let { m -> byLead[m.id]?.let { BookSheet(it.lead, it.forms, shelves, links, { menuFor = null }, go) } }
}

@Composable
private fun StageTitle(st: Stage, count: Int, side: androidx.compose.ui.unit.Dp) = Text("${st.title} · $count", Modifier.fillMaxWidth().padding(side, 12.dp, side, 4.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Empty(t: String) = Box(Modifier.fillMaxWidth().padding(48.dp), Alignment.Center) { Text(t, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant) }

@Composable
private fun Cover(b: Book, m: Modifier) = Box(m.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.secondaryContainer), Alignment.Center) {
    if (b.cover != null) AsyncImage(File(b.cover), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Text(b.title, Modifier.padding(6.dp), fontSize = 10.sp, lineHeight = 12.sp, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis, maxLines = 6)
}

private fun fileSize(n: Long) = if (n < 1_000_000) "${(n + 999) / 1000} КБ" else "%.1f МБ".format(n / 1e6)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookRow(b: Book, forms: List<Book>, open: () -> Unit, menu: () -> Unit) = Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = menu, onClick = open).padding(16.dp, 10.dp)) {
    Cover(b, Modifier.size(64.dp, 94.dp)); Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
        Text(b.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        if (b.author.isNotEmpty()) Text(b.author, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        b.series?.let { Text(it + (b.seriesIndex?.let { n -> " #$n" } ?: ""), maxLines = 1, style = MaterialTheme.typography.bodySmall) }
        Spacer(Modifier.height(4.dp))
        Text(listOfNotNull(forms.map { it.kind }.distinct().joinToString(", ") + (b.archive?.let { " (архів ${it.substringAfterLast('.').uppercase()})" } ?: ""), fileSize(b.size), b.language?.uppercase(), if (b.progress > 0) "${(b.progress * 100).toInt()}%" else null).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (b.progress > 0) LinearProgressIndicator({ b.progress }, Modifier.fillMaxWidth().padding(top = 4.dp))
    }
    IconButton(menu) { Icon(Icons.Default.MoreVert, "Дії з книгою") }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookSheet(b: Book, forms: List<Book>, shelves: List<Shelf>, links: List<ShelfBook>, close: () -> Unit, go: (Route) -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); var translate by remember { mutableStateOf(false) }; var confirm by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }; if (rename) { NameDialog(b, forms, close); return }
    if (translate) { TranslateBookDialog(forms.firstOrNull { !it.paged } ?: b, close, { close(); go(Route.Settings) }, { close(); go(Route.Translations) }); return }
    val packs = forms.mapNotNull { it.archive }.distinct()
    if (confirm && packs.isNotEmpty()) { DeleteArchive(b, forms, packs, close); return }
    if (confirm) { AlertDialog(close, title = { Text(if (forms.size > 1) "Видалити файли назавжди?" else "Видалити файл назавжди?") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text("${b.title}\n\n${forms.joinToString("\n") { it.path }}"); Losses(forms) } }, confirmButton = { TextButton({ app.scope.launch { forms.forEach { x -> if (File(x.path).delete() || !File(x.path).exists()) app.dao.delete(x.id) else android.widget.Toast.makeText(context, "Не вдалося видалити файл", android.widget.Toast.LENGTH_LONG).show() } }; close() }) { Text("Видалити") } }, dismissButton = { TextButton(close) { Text("Скасувати") } }); return }
    fun set(f: (Book) -> Book) { app.scope.launch { forms.forEach { x -> app.dao.get(x.id)?.let { app.dao.update(f(it)) } } } }
    Sheet(close) { Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        Text(b.title, Modifier.padding(20.dp, 0.dp), style = MaterialTheme.typography.titleMedium); Text(forms.joinToString("\n") { it.shownPath }, Modifier.padding(20.dp, 4.dp), style = MaterialTheme.typography.bodySmall)
        b.description?.let { Text(it, Modifier.padding(20.dp, 6.dp), maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) }
        @Composable fun act(t: String, i: ImageVector, on: Boolean = false, f: () -> Unit) = ListItem({ Text(t) }, Modifier.clickable(onClick = f), leadingContent = { Icon(i, null, tint = if (on) MaterialTheme.colorScheme.primary else LocalContentColor.current) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent), trailingContent = if (on) { { Icon(Icons.Default.Check, null) } } else null)
        if (b.trashed) { act("Відновити", Icons.Default.Restore) { set { it.copy(trashed = false) }; close() }; if (!b.isFolder) act(if (packs.isNotEmpty()) "Видалити архів назавжди" else if (forms.size > 1) "Видалити файли назавжди" else "Видалити файл назавжди", Icons.Default.DeleteForever) { confirm = true } } else if (b.excluded) {
            act("Повернути в бібліотеку", Icons.Default.Visibility) { app.scope.launch { forms.forEach { x -> app.dao.get(x.id)?.let { app.dao.update(it.copy(excluded = false)) } }; app.library.scan(true) }; close() }
        } else {
            act("Перекласти", Icons.Default.Translate) { translate = true }
            val text = forms.any { !it.paged }
            if (forms.size > 1) forms.filter { it.id != b.id }.forEach { x -> act("Відкрити ${x.kind}", if (x.paged) Icons.Default.PictureAsPdf else Icons.AutoMirrored.Filled.Article) { scope.launch { app.library.carry(b.id, x.id); close(); go(page(x)) } } }
            if (b.paged && !text) act("Читати як текст", Icons.AutoMirrored.Filled.Article) { scope.launch { app.dao.textMode(b.id, true); close(); go(Route.Read(b.id)) } }
            if (b.paged && !text) act("Розпізнати текст", Icons.Default.DocumentScanner) { close(); go(Route.Ocr(b.id)) }
            act("Запитати про книгу", Icons.Default.Forum) { close(); go(Route.Talk(b.id, System.currentTimeMillis())) }
            act("Назва й автор", Icons.Default.Edit) { rename = true }
            act("Вибране", Icons.Default.Star, b.favorite) { set { it.copy(favorite = !it.favorite) } }
            act("Прочитано", Icons.Default.DoneAll, b.finished) { set { if (b.finished) it.copy(haveRead = false, progress = it.progress.coerceAtMost(.99f)) else it.copy(haveRead = true) } }
            shelves.forEach { sh -> val inside = links.any { l -> l.shelfId == sh.id && forms.any { it.id == l.bookId } }; act("Добірка «${sh.name}»", Icons.Default.CollectionsBookmark, inside) { app.scope.launch { forms.forEach { x -> if (inside) app.dao.delete(ShelfBook(sh.id, x.id)) else app.dao.insert(ShelfBook(sh.id, x.id)) } } } }
            act("Виключити з бібліотеки", Icons.Default.VisibilityOff) { set { it.copy(excluded = true) }; android.widget.Toast.makeText(context, "Файл лишився на телефоні. Повернути документ можна в меню, розділ «Виключені».", android.widget.Toast.LENGTH_LONG).show(); close() }
            act("До кошика", Icons.Default.Delete) { set { it.copy(trashed = true) }; close() }
        }
    } }
}

/** Чого вже не повернути після видалення файлів: самих файлів, а також закладок і цитат. */
@Composable
private fun Losses(forms: List<Book>) {
    val app = LocalContext.current.app
    val marks by produceState(0 to 0, forms) { value = forms.sumOf { app.dao.bookmarks(it.id).first().size } to forms.sumOf { app.dao.quotes(it.id).first().size } }
    val lost = listOfNotNull("прогрес читання", marks.first.takeIf { it > 0 }?.let { "закладки ($it)" }, marks.second.takeIf { it > 0 }?.let { "цитати ($it)" })
    Text("Відновити буде неможливо. Разом із файлом " + (if (lost.size > 1) "зникнуть " else "зникне ") + lost.joinToString(", ") + ".", Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error)
}

/** Книгу з архіву окремо не видалити: зникає весь файл архіву, тому спершу показуємо, що ще в ньому є. */
@Composable
private fun DeleteArchive(b: Book, forms: List<Book>, packs: List<String>, close: () -> Unit) {
    val context = LocalContext.current; val app = context.app; var others by remember { mutableStateOf<List<Book>?>(null) }
    LaunchedEffect(b.id) { val mine = forms.map { it.id }; others = Title.of(app.dao.list().filter { it.archive in packs && !it.missing && it.id !in mine }).map { it.lead } }
    /** Скільки в архіві файлів, крім книг бібліотеки; -1 - прочитати перелік не вдалося. */
    val other by produceState<Int?>(null, b.id) { value = withContext(Dispatchers.IO) { runCatching { val books = app.dao.list().mapNotNullTo(HashSet()) { it.path.takeIf { _ -> it.archive in packs } }
        packs.sumOf { a -> ArchiveReader.list(File(a)).count { Archives.join(a, it.name) !in books } } }.getOrElse { if (it is CancellationException) throw it; -1 } } }
    val rest = others ?: return
    AlertDialog(close, title = { Text("Видалити архів назавжди?") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("${b.title}\n\n${(packs + forms.filter { it.archive == null }.map { it.path }).joinToString("\n")}")
        if (rest.isNotEmpty()) Text("В архіві є й інші книги, вони теж зникнуть (${rest.size}):\n" + rest.take(5).joinToString("\n") { "• ${it.title}" } + (if (rest.size > 5) "\n…" else ""), Modifier.padding(top = 12.dp))
        other?.let { if (it != 0) Text(if (it > 0) "Інших файлів в архіві: $it. Вони теж зникнуть." else "Не вдалося перевірити, які ще файли є в архіві. Вони теж зникнуть.", Modifier.padding(top = 12.dp)) }
        if (rest.isNotEmpty() || (other ?: 0) != 0) Text("Щоб прибрати лише цю книгу, залиште її в кошику.", Modifier.padding(top = 12.dp))
        Losses(forms)
    } }, confirmButton = { TextButton({ app.scope.launch {
        val gone = (packs + forms.filter { it.archive == null }.map { it.path }).filter { File(it).delete() || !File(it).exists() }.toSet()
        // Решту книг архіву лише позначаємо зниклими: якщо архів повернеться, їхні закладки й місце читання будуть на місці.
        app.dao.list().filter { it.archive in gone && !it.missing }.forEach { app.dao.missing(it.id, true) }
        forms.forEach { if ((it.archive ?: it.path) in gone) app.dao.delete(it.id) else android.widget.Toast.makeText(context, "Не вдалося видалити файл", android.widget.Toast.LENGTH_LONG).show() }
    }; close() }) { Text("Видалити") } }, dismissButton = { TextButton(close) { Text("Скасувати") } })
}

/** Назва й автори: виправити самому, визначити з книги або спитати модель. */
@Composable
private fun NameDialog(b: Book, forms: List<Book>, close: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(b.title) }; var author by remember { mutableStateOf(b.author) }; var busy by remember { mutableStateOf(false) }; var note by remember { mutableStateOf<String?>(null) }
    val spec = remember { Engines.available(context).let { l -> l.firstOrNull { it.startsWith("geminiFree") } ?: l.firstOrNull() } }
    var covers by remember { mutableStateOf(false) }; if (covers) { CoverDialog(forms.map { it.id }, title, author) { covers = false }; return }
    fun work(f: suspend () -> Unit) { busy = true; note = null; scope.launch { try { f() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { note = e.message ?: "Не вдалося" }; busy = false } }
    AlertDialog(close, title = { Text("Назва й автор") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("Назва") }, maxLines = 4)
        OutlinedTextField(author, { author = it }, Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("Автори через кому") }, maxLines = 4)
        Text((if (b.isFolder) "Тека: " else "Файл: ") + "${b.path.substringAfterLast('/')}", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
        TextButton({ work { forms.forEach { app.library.rename(it.id) }; Title(forms.mapNotNull { app.dao.get(it.id) }).lead.let { title = it.title; author = it.author } } }, enabled = !busy) { Text("Визначити з книги") }
        if (spec != null) { TextButton({ work { app.library.askName(b.id, spec).let { title = it.title; if (it.authors.isNotEmpty()) author = it.authors.joinToString(", ") }; note = "Перевірте відповідь і натисніть «Зберегти»." } }, enabled = !busy) { Text("Запитати ШІ") }
            Text("${Engines.title(spec)}: надішле ім'я файлу, поточну назву й автора та перші сторінки книги.", style = MaterialTheme.typography.bodySmall) }
        TextButton({ covers = true }, enabled = !busy && title.isNotBlank()) { Text("Знайти обкладинку") }
        Text("Пошук за назвою й автором в Apple Books та Open Library або своє зображення.", style = MaterialTheme.typography.bodySmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp)); note?.let { Text(it, Modifier.padding(top = 8.dp)) }
    } }, confirmButton = { TextButton({ app.scope.launch { if (title.trim() != b.title || author.trim() != b.author) Title(forms.mapNotNull { app.dao.get(it.id) }.ifEmpty { return@launch }).lead.let { now -> if (title.trim() != now.title || author.trim() != now.author) forms.forEach { app.dao.name(it.id, title.trim(), author.trim(), true) } } }; close() }, enabled = !busy && title.isNotBlank()) { Text("Зберегти") } }, dismissButton = { TextButton(close) { Text("Скасувати") } })
}

/** Обкладинки з каталогів за [title] і [author]; торкання ставить вибрану. */
@Composable
private fun CoverDialog(ids: List<Long>, title: String, author: String, close: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); val finder = remember { CoverFinder(GeminiEngine.client) }
    var hits by remember { mutableStateOf<List<CoverHit>?>(null) }; var error by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }; var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) { error = null; hits = null; try { hits = finder.find(title, author) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Не вдалося" } }
    fun put(data: suspend () -> ByteArray?) { busy = true; error = null; scope.launch { try { val d = data(); ids.forEach { app.library.setCover(it, d) }; close() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Не вдалося" }; busy = false } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) put { withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } } ?: throw java.io.IOException("Не вдалося прочитати зображення") } }
    AlertDialog(close, title = { Text("Обкладинка") }, text = { Column {
        val list = hits
        when {
            list == null && error == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
            list?.isEmpty() == true -> Text("Для «$title» обкладинок не знайдено. Спробуйте змінити назву чи автора або виберіть своє зображення.")
            list != null -> LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxWidth().heightIn(max = 380.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { items(list, { it.thumb }) { h -> CoverCell(finder, h, !busy) { put { finder.bytes(h.image) } } } }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        error?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error); if (hits == null) TextButton({ attempt++ }) { Text("Повторити") } }
        TextButton({ pick.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, enabled = !busy) { Text("Своє зображення") }
        if (remember { ids.any { app.library.hasChosenCover(it) } }) TextButton({ put { null } }, enabled = !busy) { Text("Повернути обкладинку з книги") }
    } }, confirmButton = {}, dismissButton = { TextButton(close) { Text("Закрити") } })
}

@Composable
private fun CoverCell(finder: CoverFinder, h: CoverHit, enabled: Boolean, choose: () -> Unit) {
    var bad by remember { mutableStateOf(false) }
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null) { try { val d = finder.bytes(h.thumb); value = withContext(Dispatchers.Default) { android.graphics.BitmapFactory.decodeByteArray(d, 0, d.size)?.asImageBitmap() }; bad = value == null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { bad = true } }
    Column(Modifier.clickable(enabled = enabled && image != null, onClickLabel = "Поставити обкладинку", onClick = choose)) {
        Box(Modifier.fillMaxWidth().aspectRatio(.68f).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.secondaryContainer), Alignment.Center) { image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) } ?: Text(if (bad) "Немає зображення" else "…", fontSize = 10.sp, textAlign = TextAlign.Center) }
        Text(h.title, fontSize = 11.sp, lineHeight = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis); Text(h.source, fontSize = 10.sp, lineHeight = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UpdateDialog() {
    val app = LocalContext.current.app; val st by app.updater.state.collectAsStateWithLifecycle()
    when (val u = st) {
        is UpdateState.Available -> AlertDialog({ app.updater.state.value = UpdateState.Idle }, title = { Text("Доступна версія ${u.release.version}") }, text = { Text(u.release.notes.ifBlank { "Виправлення та покращення" }, Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton({ app.scope.launch { app.updater.install(u.release) } }) { Text("Оновити") } }, dismissButton = { TextButton({ app.prefs.update { it.copy(skippedVersion = u.release.version) }; app.updater.state.value = UpdateState.Idle }) { Text("Пропустити") } })
        is UpdateState.Downloading -> AlertDialog({}, title = { Text("Завантаження оновлення") }, text = { LinearProgressIndicator({ u.progress }) }, confirmButton = {})
        is UpdateState.Error -> AlertDialog({ app.updater.state.value = UpdateState.Idle }, text = { Text(u.message) }, confirmButton = { TextButton({ app.updater.state.value = UpdateState.Idle; u.release?.let { r -> app.scope.launch { app.updater.install(r) } } }) { Text(if (u.release != null) "Оновити" else "Гаразд") } }, dismissButton = { if (u.release != null) TextButton({ app.updater.state.value = UpdateState.Idle }) { Text("Пізніше") } })
        else -> Unit
    }
}
