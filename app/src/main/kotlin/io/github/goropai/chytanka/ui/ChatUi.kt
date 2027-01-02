package io.github.goropai.chytanka.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.chat.BookIndex
import io.github.goropai.chytanka.chat.Chats
import io.github.goropai.chytanka.core.chat.Found
import io.github.goropai.chytanka.data.Chat
import io.github.goropai.chytanka.data.Message
import io.github.goropai.chytanka.translate.Engines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private fun provider(spec: String) = if (spec.startsWith("claude")) "Anthropic" else "Google"
private fun money(v: Double) = if (v < .01) "менше $0,01" else "$" + "%.2f".format(v).replace('.', ',')

/** [book] > 0 і новий [key] - почати розмову про цю книгу; інакше лишається відкрита раніше. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(book: Long, key: Long, back: () -> Unit, go: (Route) -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); val s by app.prefs.flow.collectAsStateWithLifecycle()
    var id by rememberSaveable { mutableLongStateOf(0) }; var where by rememberSaveable { mutableStateOf("all") }; var draft by rememberSaveable { mutableStateOf("") }; var used by rememberSaveable { mutableLongStateOf(0) }
    LaunchedEffect(key) { if (key != 0L && key != used) { used = key; id = 0; where = "book:$book" } }
    val messages by remember(id) { if (id > 0) app.dao.messages(id) else flowOf(emptyList()) }.collectAsStateWithLifecycle(emptyList())
    val now = app.chats.now.collectAsStateWithLifecycle().value[id]; val progress by app.chats.index.progress.collectAsStateWithLifecycle(); val states by app.chats.index.states.collectAsStateWithLifecycle()
    val all by remember { app.dao.all() }.collectAsStateWithLifecycle(emptyList()); val shelves by remember { app.dao.shelves() }.collectAsStateWithLifecycle(emptyList()); val links by remember { app.dao.shelfBooks() }.collectAsStateWithLifecycle(emptyList())
    val books by produceState(emptyList<io.github.goropai.chytanka.data.Book>(), where, all, links) { value = app.chats.books(where).map { BookIndex.text(it) } }
    LaunchedEffect(where) { app.chats.index.start(app.chats.books(where).mapTo(HashSet()) { BookIndex.text(it).id }) }
    var options by remember { mutableStateOf(false) }; var history by remember { mutableStateOf(false) }
    val spec = remember(s, options) { Chats.spec(context, s) }
    val name = when { where == "all" -> "Уся бібліотека"; where.startsWith("shelf:") -> shelves.firstOrNull { "shelf:${it.id}" == where }?.let { "Добірка «${it.name}»" } ?: "Добірка"; else -> books.firstOrNull()?.title ?: "Книга" }
    fun move(to: String) { where = to; if (id > 0) scope.launch { app.dao.scope(id, to) } }
    val busy = now != null && !now.failed; val open = { f: Found -> go(Route.Read(f.book, f)) }
    fun send() { val t = draft.trim(); if (t.isEmpty() || busy || spec == null) return; draft = ""; scope.launch { id = app.chats.send(id, where, t) } }

    if (options) ChatOptions(where, name, book = where.takeIf { it.startsWith("book:") }, ::move, { options = false }) { options = false; go(Route.Settings) }
    if (history) History(id, { history = false }) { c -> history = false; if (c == null) { id = 0 } else { id = c.id; where = c.scope } }
    Scaffold(topBar = { TopAppBar({ Text("Співрозмовник", maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }, actions = {
        IconButton({ id = 0; if (where.startsWith("book:")) where = "all" }, enabled = id > 0 || where != "all") { Icon(Icons.Default.AddComment, "Нова розмова") }
        IconButton({ history = true }) { Icon(Icons.Default.History, "Попередні розмови") }
        IconButton({ options = true }) { Icon(Icons.Default.Tune, "Налаштування розмови") }
    }) }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                AssistChip({ options = true }, { Text(name, Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.LibraryBooks, null, Modifier.size(18.dp)) })
                AssistChip({ options = true }, { Text(spec?.let(Chats::title) ?: "Вибрати модель", maxLines = 1) }, leadingIcon = { Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp)) })
            }
            progress?.let { p -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 0.dp)); Text("Готую до пошуку: ${p.title}. Лишилося книг: ${p.left}", Modifier.padding(16.dp, 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
            val list = rememberLazyListState()
            // До кінця гортаємо лише коли щось додалося, а не після повернення з книги.
            var shown by rememberSaveable { mutableStateOf("") }; val last = "$id/${messages.lastOrNull()?.id}/${now != null}/${now?.failed}/${now?.hint}"
            LaunchedEffect(last) { if (messages.isNotEmpty() && shown != last) { shown = last; val answer = messages.last().let { !it.mine } && now == null; list.animateScrollToItem(if (answer) (messages.size - 2).coerceAtLeast(0) else messages.size) } }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, PaddingValues(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (messages.isEmpty()) item { Welcome(books.size, books.count { states[it.id] == BookIndex.State.READY }, books.count { states[it.id] == BookIndex.State.SCAN }, spec, { options = true }) { go(Route.Settings) } }
                items(messages, { it.id }) { m -> if (m.mine) Mine(m.text) else Reply(m, open) }
                if (now != null) item("now") { Column { if (now.failed) Failed(now.text, { app.chats.answer(id) }) { options = true } else Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Text(now.text, Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    now.hint?.let { Text(it, Modifier.padding(start = 30.dp, top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (now.limit) TextButton({ app.chats.answer(id, Chats.AUTO) }) { Text("Відповісти іншою безкоштовною моделлю") }
                } }
                else if (messages.lastOrNull()?.mine == true) item("now") { Failed("Відповіді ще немає.", { app.chats.answer(id) }) { options = true } }
            }
            Row(Modifier.fillMaxWidth().padding(12.dp, 4.dp, 12.dp, 12.dp), verticalAlignment = Alignment.Bottom) {
                OutlinedTextField(draft, { draft = it.take(4000) }, Modifier.weight(1f), placeholder = { Text("Запитайте про книги") }, maxLines = 5, shape = RoundedCornerShape(24.dp))
                if (busy) IconButton({ app.chats.stop(id) }, Modifier.padding(start = 4.dp, bottom = 4.dp)) { Icon(Icons.Default.Stop, "Зупинити") }
                else FilledIconButton(::send, Modifier.padding(start = 8.dp, bottom = 4.dp), enabled = draft.isNotBlank() && spec != null) { Icon(Icons.AutoMirrored.Filled.Send, "Надіслати") }
            }
        }
    }
}

@Composable
private fun Welcome(total: Int, ready: Int, scans: Int, spec: String?, options: () -> Unit, settings: () -> Unit) = Column(Modifier.padding(vertical = 16.dp), Arrangement.spacedBy(12.dp)) {
    val small = MaterialTheme.typography.bodyMedium; val grey = MaterialTheme.colorScheme.onSurfaceVariant
    Text("Запитайте про свої книги", style = MaterialTheme.typography.titleLarge)
    Text("ШІ шукає в тексті ваших книг і відповідає з посиланнями. Дотик до посилання відкриває це місце в книзі, а ваше місце читання не змінюється.", style = small)
    Text("Готово до пошуку: $ready з $total." + if (scans > 0) " Без тексту: $scans - такі книги спершу треба розпізнати." else "", style = small, color = grey)
    if (spec == null) {
        val has = Chats.available(LocalContext.current).isNotEmpty()
        Text(if (has) "Виберіть модель. Платні моделі самі не вмикаються." else "Для розмови потрібен ключ Gemini або Claude.", style = small); Button(if (has) options else settings) { Text(if (has) "Вибрати модель" else "Додати ключ") }
    } else Text("Запитання й знайдені уривки надсилаються до ${provider(spec)}." + if (spec == Chats.AUTO || spec.startsWith("geminiFree")) " На безкоштовному тарифі Google може використовувати їх для вдосконалення своїх продуктів." else "", style = MaterialTheme.typography.bodySmall, color = grey)
}

@Composable
private fun Mine(text: String) = Box(Modifier.fillMaxWidth(), Alignment.CenterEnd) { Surface(Modifier.padding(start = 48.dp), RoundedCornerShape(18.dp), MaterialTheme.colorScheme.primaryContainer) { SelectionContainer { Text(text, Modifier.padding(14.dp, 10.dp)) } } }

@Composable
private fun Failed(text: String, again: () -> Unit, options: () -> Unit) = Column { Text(text, color = MaterialTheme.colorScheme.error); Row { TextButton(again) { Text("Спробувати ще раз") }; TextButton(options) { Text("Змінити модель") } } }

@Composable
private fun Reply(m: Message, open: (Found) -> Unit) {
    val context = LocalContext.current; val sources = remember(m.id) { runCatching { Json.decodeFromString<List<Found>>(m.sources) }.getOrDefault(emptyList()) }; var more by rememberSaveable(m.id) { mutableStateOf(false) }
    val grey = MaterialTheme.colorScheme.onSurfaceVariant; val small = MaterialTheme.typography.bodySmall
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        when (m.basis) { "general" -> "Без посилань на книги"; "mixed" -> "Частина відповіді - загальні знання ШІ, а не ваші книги"; "none" -> "У книгах відповіді не знайдено"; else -> null }?.let { Text(it, style = small, color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Medium) }
        SelectionContainer { Marked(m.text) { n -> sources.getOrNull(n - 1)?.let(open) } }
        sources.take(if (more) sources.size else 3).forEachIndexed { i, f ->
            Surface(Modifier.fillMaxWidth().clickable { open(f) }, RoundedCornerShape(10.dp), MaterialTheme.colorScheme.surfaceContainerHigh) { Column(Modifier.padding(12.dp, 8.dp)) {
                Text("${i + 1}. ${f.title}" + if (f.section.isNotBlank()) " · ${f.section}" else "", maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                Text(f.text.replace('\n', ' '), maxLines = 2, overflow = TextOverflow.Ellipsis, style = small, color = grey)
            } }
        }
        if (sources.size > 3) TextButton({ more = !more }) { Text(if (more) "Згорнути" else "Усі джерела: ${sources.size}") }
        m.note?.let { Text(it, style = small, color = grey) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((m.engine?.let(Engines::title) ?: "") + if (m.cost > 0) " · ${money(m.cost)}" else "", Modifier.weight(1f), style = small, color = grey)
            IconButton({ context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Відповідь", m.text.replace(Regex("⟦(\\d+)⟧"), " [$1]") + if (sources.isEmpty()) "" else "\n\n" + sources.mapIndexed { i, f -> "[${i + 1}] ${f.title}, ${f.section}".trimEnd(',', ' ') }.joinToString("\n"))) }) { Icon(Icons.Default.ContentCopy, "Копіювати відповідь", Modifier.size(18.dp)) }
        }
    }
}

/** Проста розмітка відповіді: абзаци, заголовки, списки, код і посилання ⟦1⟧. */
@Composable
private fun Marked(text: String, open: (Int) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val link = MaterialTheme.colorScheme.primary; val back = MaterialTheme.colorScheme.surfaceContainerHigh
    fun line(t: String) = inline(t, link, back, open)
    text.split("```").forEachIndexed { i, part ->
        if (i % 2 == 1) Surface(Modifier.fillMaxWidth(), RoundedCornerShape(8.dp), back) { Text(part.substringAfter('\n', part).trimEnd(), Modifier.horizontalScroll(rememberScrollState()).padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        else part.lines().filter { it.isNotBlank() }.forEach { raw ->
            val t = raw.trim(); val item = bullet.find(t); val deep = (raw.length - raw.trimStart().length) / 2 * 12
            when {
                t.startsWith("#") -> Text(line(t.trimStart('#').trim()), Modifier.padding(top = 4.dp), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                item != null -> Row(Modifier.padding(start = deep.coerceAtMost(48).dp)) { Text(item.groupValues[1].let { if (it[0].isDigit()) it else "•" }, Modifier.widthIn(min = 20.dp).padding(end = 6.dp)); Text(line(t.substring(item.value.length))) }
                else -> Text(line(t))
            }
        }
    }
}

private val bullet = Regex("^([-*•]|\\d+[.)])\\s+")
private val inlineMarks = Regex("⟦(\\d+)⟧|\\*\\*(.+?)\\*\\*|`([^`]+)`|(?<![\\p{L}\\d*])\\*([^*\\s][^*]*)\\*(?![\\p{L}\\d*])")

private fun inline(t: String, link: Color, code: Color, open: (Int) -> Unit): AnnotatedString = buildAnnotatedString {
    var at = 0
    for (m in inlineMarks.findAll(t)) {
        append(t.substring(at, m.range.first)); at = m.range.last + 1; val (n, bold, mono, italic) = m.destructured
        when {
            n.isNotEmpty() -> withLink(LinkAnnotation.Clickable(n, TextLinkStyles(SpanStyle(link, fontWeight = FontWeight.Medium))) { open(n.toInt()) }) { append("\u00A0[$n]") }
            bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(inline(bold, link, code, open)) }
            mono.isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = code)) { append(mono) }
            else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(inline(italic, link, code, open)) }
        }
    }
    append(t.substring(at))
}

/** Назва групи за часом: що давніше, то більші проміжки. */
private fun period(time: Long): String {
    val zone = java.time.ZoneId.systemDefault(); val day = java.time.Instant.ofEpochMilli(time).atZone(zone).toLocalDate(); val days = java.time.temporal.ChronoUnit.DAYS.between(day, java.time.LocalDate.now(zone))
    return when { days <= 0 -> "Сьогодні"; days == 1L -> "Учора"; days < 7 -> "Останні 7 днів"; days < 30 -> "Останні 30 днів"
        else -> day.format(java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy", java.util.Locale.forLanguageTag("uk"))).replaceFirstChar { it.uppercase() } }
}

/** Попередні розмови: за часом або за тим, про які книги йшлося, з пошуком у назвах і повідомленнях. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun History(current: Long, close: () -> Unit, pick: (Chat?) -> Unit) {
    val app = LocalContext.current.app; val scope = rememberCoroutineScope(); val s by app.prefs.flow.collectAsStateWithLifecycle(); val chats by remember { app.dao.chats() }.collectAsStateWithLifecycle(null)
    val books by remember { app.dao.all() }.collectAsStateWithLifecycle(emptyList()); val shelves by remember { app.dao.shelves() }.collectAsStateWithLifecycle(emptyList())
    var remove by remember { mutableStateOf<Chat?>(null) }; var rename by remember { mutableStateOf<Chat?>(null) }; var query by remember { mutableStateOf("") }; var found by remember { mutableStateOf<Set<Long>?>(null) }; val closed = remember { mutableStateListOf<String>() }
    LaunchedEffect(query, chats) { val q = query.trim().lowercase(); found = if (q.isEmpty()) null else withContext(Dispatchers.Default) { chats.orEmpty().filter { q in it.title.lowercase() }.mapTo(HashSet()) { it.id }.also { ids -> app.dao.allMessages().forEach { if (q in it.text.lowercase()) ids += it.chatId } } } }
    fun about(c: Chat) = when { c.scope.startsWith("book:") -> books.firstOrNull { "book:${it.id}" == c.scope }?.title ?: "Книги, яких уже немає"; c.scope.startsWith("shelf:") -> shelves.firstOrNull { "shelf:${it.id}" == c.scope }?.let { "Добірка «${it.name}»" } ?: "Добірки, яких уже немає"; else -> "Уся бібліотека" }
    remove?.let { c -> AlertDialog({ remove = null }, title = { Text("Видалити розмову?") }, text = { Text(c.title) }, confirmButton = { TextButton({ remove = null; app.chats.stop(c.id); scope.launch { app.dao.deleteChat(c.id); if (c.id == current) pick(null) } }) { Text("Видалити") } }, dismissButton = { TextButton({ remove = null }) { Text("Скасувати") } }) }
    rename?.let { c -> var name by remember(c.id) { mutableStateOf(c.title) }; AlertDialog({ rename = null }, title = { Text("Назва розмови") }, text = { OutlinedTextField(name, { name = it.take(80) }, maxLines = 3) }, confirmButton = { TextButton({ rename = null; scope.launch { app.dao.renameChat(c.id, name.trim()) } }, enabled = name.isNotBlank()) { Text("Зберегти") } }, dismissButton = { TextButton({ rename = null }) { Text("Скасувати") } }) }
    val time = s.chatGroup != "book"; val groups = chats.orEmpty().filter { c -> found?.let { c.id in it } ?: true }.groupBy { if (time) period(it.updated) else about(it) }
    Sheet(close) { LazyColumn(Modifier.fillMaxHeight(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Column(Modifier.padding(horizontal = 20.dp)) {
            Text("Розмови", style = MaterialTheme.typography.titleMedium)
            if (chats?.isEmpty() == true) Text("Тут з'являться ваші розмови", Modifier.padding(vertical = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) else {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp), placeholder = { Text("Пошук у розмовах") }, singleLine = true, leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = if (query.isEmpty()) null else { { IconButton({ query = "" }) { Icon(Icons.Default.Close, "Очистити") } } })
                Choice(listOf("time" to "За часом", "book" to "За книгами"), if (time) "time" else "book") { v -> app.prefs.update { it.copy(chatGroup = v) } }
                if (found?.isEmpty() == true) Text("Нічого не знайдено", Modifier.padding(vertical = 20.dp))
            }
        } }
        groups.forEach { (name, list) -> val open = name !in closed || found != null
            item("g$name") { Row(Modifier.fillMaxWidth().clickable { if (!closed.remove(name)) closed += name }.padding(16.dp, 12.dp, 16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) { Text("$name · ${list.size}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary); Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, if (open) "Згорнути" else "Розгорнути") } }
            if (open) items(list, { it.id }) { c -> var menu by remember { mutableStateOf(false) }
                ListItem({ Text(c.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = if (c.id == current) FontWeight.Bold else null) }, Modifier.clickable { pick(c) }, supportingContent = { Text(if (time) about(c) else android.text.format.DateUtils.getRelativeTimeSpanString(c.updated).toString(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Box { IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Дії з розмовою") }; DropdownMenu(menu, { menu = false }) { DropdownMenuItem({ Text("Перейменувати") }, { menu = false; rename = c }); DropdownMenuItem({ Text("Видалити") }, { menu = false; remove = c }) } } }, colors = ListItemDefaults.colors(containerColor = Color.Transparent)) }
        }
    } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatOptions(where: String, name: String, book: String?, move: (String) -> Unit, close: () -> Unit, settings: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val s by app.prefs.flow.collectAsStateWithLifecycle(); val shelves by remember { app.dao.shelves() }.collectAsStateWithLifecycle(emptyList())
    val models = remember { Chats.available(context) }; val spec = Chats.spec(context, s); var more by remember { mutableStateOf(false) }; val small = MaterialTheme.typography.bodySmall; val grey = MaterialTheme.colorScheme.onSurfaceVariant
    Sheet(close) { Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 32.dp)) {
        Text("Де шукати", fontWeight = FontWeight.Medium)
        Choice(listOfNotNull("all" to "Уся бібліотека", book?.let { it to name.take(40) }) + shelves.map { "shelf:${it.id}" to "Добірка «${it.name}»" }, where, move)
        Text("Щоб запитати про одну книгу, відкрийте її меню в бібліотеці й виберіть «Запитати про книгу».", style = small, color = grey)
        Text("Модель", Modifier.padding(top = 14.dp), fontWeight = FontWeight.Medium)
        (if (models.any { it.startsWith("geminiFree") }) listOf(Chats.AUTO) else emptyList<String>()).plus(models).forEach { e -> val auto = e == Chats.AUTO; val m = if (auto) null else Engines.info(e)
            Row(Modifier.fillMaxWidth().clickable { app.prefs.update { it.copy(chatModel = if (auto) "" else e) } }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(e == spec, null, Modifier.padding(end = 10.dp))
                // Орієнтир: близько 15 тис. токенів уривків та історії і 2 тис. токенів відповіді з роздумами.
                Column { Text(Chats.title(e)); Text(if (m == null) "Безкоштовні моделі по черзі: якщо одна мовчить, дала збій або вичерпала ліміт, відповідає інша" else if (m.outputPrice > 0) "Приблизно ${money((15_000 * m.inputPrice + 2_000 * m.outputPrice) / 1e6)} за запитання" else "Є денний ліміт запитів. Одне запитання - 1-3 запити", style = small, color = grey) }
            }
        }
        if (models.isEmpty()) Text("Ще не додано жодного ключа.", Modifier.padding(vertical = 6.dp), style = small); TextButton(settings) { Text("Ключі та моделі в налаштуваннях") }
        Text("Довжина відповіді", Modifier.padding(top = 8.dp), fontWeight = FontWeight.Medium)
        Choice(listOf("short" to "Коротко", "normal" to "Звичайно", "long" to "Докладно"), s.chatLength) { v -> app.prefs.update { it.copy(chatLength = v) } }
        Toggle("Загальні знання ШІ", s.chatGeneral, "Якщо в книгах відповіді немає, ШІ скаже про це й відповість сам") { v -> app.prefs.update { it.copy(chatGeneral = v) } }
        TextButton({ more = !more }) { Text(if (more) "Менше налаштувань" else "Додатково") }
        if (more) {
            Text("Уривків на один пошук", fontWeight = FontWeight.Medium); Choice(listOf("5" to "5", "8" to "8", "12" to "12", "20" to "20"), "${s.chatExcerpts}") { v -> app.prefs.update { it.copy(chatExcerpts = v.toInt()) } }
            Text("Більше уривків - повніша, але дорожча й повільніша відповідь.", style = small, color = grey)
            var own by remember { mutableStateOf(s.chatInstruction) }; OutlinedTextField(own, { v -> own = v.take(2000); app.prefs.update { it.copy(chatInstruction = own) } }, Modifier.fillMaxWidth().padding(top = 12.dp), label = { Text("Власні побажання до відповідей") }, placeholder = { Text("Наприклад: пояснюй простими словами") }, minLines = 2)
        }
    } }
}
