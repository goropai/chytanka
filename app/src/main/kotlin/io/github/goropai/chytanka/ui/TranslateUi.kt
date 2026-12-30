package io.github.goropai.chytanka.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.goropai.chytanka.BuildConfig
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.translate.*
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.data.JobState
import io.github.goropai.chytanka.data.Translation
import io.github.goropai.chytanka.translate.Engines
import io.github.goropai.chytanka.translate.TranslateService
import io.github.goropai.chytanka.update.UpdateState
import kotlinx.coroutines.*

@Composable
fun TranslateBookDialog(b: Book, close: () -> Unit, settings: () -> Unit, started: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val s by app.prefs.flow.collectAsStateWithLifecycle(); val scope = rememberCoroutineScope()
    var chars by remember { mutableStateOf<Long?>(null) }; var source by remember { mutableStateOf(b.language?.takeIf { it in Prompts.languages }) }; var error by remember { mutableStateOf<String?>(null) }; var target by remember { mutableStateOf(s.target) }; var review by remember { mutableStateOf(s.review) }
    val hasKey = remember(s.engine) { app.prefs.key(Engines.keyName(s.engine)).isNotBlank() }; var offline by remember { mutableStateOf(!hasKey) }
    LaunchedEffect(b.id) { try {
        val f = app.library.epub(b)
        withContext(Dispatchers.IO) { EpubBook(f).use { e -> var n = 0L; var sample = ""; for (i in e.spine.indices) { ensureActive(); val c = e.chapter(i); n += c.length; if (sample.length < 20_000) sample += c.blocks.joinToString(" ") }; if (source == null) source = guessLanguage(sample) ?: "en"; chars = n } }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message } }
    AlertDialog(close, title = { Text("Переклад книги") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(b.title, fontWeight = FontWeight.Medium); if (b.format == "pdf") Text("PDF буде перетворено на нову книгу EPUB з розділами й зображеннями.", style = MaterialTheme.typography.bodySmall)
        Text("Мова оригіналу", Modifier.padding(top = 10.dp)); Choice(Prompts.languages.map { it.key to it.value.first }, source.orEmpty()) { source = it }
        Text("Перекласти на", Modifier.padding(top = 6.dp)); Choice(Prompts.languages.map { it.key to it.value.first }, target) { target = it }
        if (source == target) Text("Мова оригіналу й мова перекладу однакові.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        val m = Engines.model(s)
        Choice(listOf("ai" to m.title.substringBefore(" - "), "off" to "Офлайн"), if (offline) "off" else "ai") { offline = it == "off" }
        if (offline) Text("Перекладає сам телефон: безкоштовно, але помітно грубіше. Пізніше такі фрагменти можна перекласти наново за допомогою ШІ.", style = MaterialTheme.typography.bodySmall)
        else { Toggle("Редакторська вичитка", review, "Другий прохід звіряє переклад з оригіналом: краща якість, але дорожче й довше") { review = it }
            if (!hasKey) Text("Для цього рушія ще не додано ключ API.", color = MaterialTheme.colorScheme.error) }
        when { error != null -> Text(error!!, color = MaterialTheme.colorScheme.error); chars == null -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp)); Text("  Аналізую книгу") }
            else -> Text("Обсяг: ${"%,d".format(chars)} символів." + when { offline -> ""; s.engine == "geminiFree" -> " Безкоштовний тариф має денні ліміти: велика книга може перекладатися кілька днів. Коли квота скінчиться, застосунок запитає, чи чекати, чи перейти на інший рушій. Google може використовувати надіслані тексти для вдосконалення своїх продуктів."; m.outputPrice > 0 -> " Орієнтовна вартість: $%.2f. Точна сума залежить від книги.".format(Engines.estimate(s, Engines.spec(s), chars!!, review)); else -> "" }, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall) }
    } }, confirmButton = { if (!offline && !hasKey) TextButton(settings) { Text("Додати ключ") } else TextButton({ app.prefs.update { it.copy(target = target, review = review) }; scope.launch { TranslateService.enqueue(context, b, source, target, review && !offline, offline); close(); started() } }, enabled = chars != null && source != target) { Text("Почати") } }, dismissButton = { TextButton(close) { Text("Скасувати") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranslationsScreen(back: () -> Unit, preview: (Long) -> Unit, open: (Long) -> Unit, settings: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); val jobs by remember { app.dao.translations() }.collectAsStateWithLifecycle(emptyList())
    var drop by remember { mutableStateOf<Translation?>(null) }; var keep by remember { mutableStateOf<Translation?>(null) }; var choose by remember { mutableStateOf<Long?>(null) }; val asked = remember { mutableSetOf<Long>() }; var busy by remember { mutableStateOf<Long?>(null) }; val snack = remember { SnackbarHostState() }
    fun show(j: Translation) { scope.launch { busy = j.id; val e = runCatching { withContext(Dispatchers.IO) { TranslationJob(app.jobDir(j.id), TranslationOptions(j.target, j.source)).build() } }.exceptionOrNull(); busy = null; if (e == null) preview(j.id) else snack.showSnackbar("Ще немає що показати") } }
    fun save(j: Translation) { scope.launch { runCatching { TranslateService.save(context, j) }.onSuccess { f -> if (snack.showSnackbar("Збережено: ${f.name}", "Відкрити", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) app.dao.byPath(f.path)?.let { open(it.id) } }.onFailure { snack.showSnackbar(it.message ?: "Не вдалося зберегти") } } }
    // Щойно переклад зупинився через квоту чи ключ, питаємо самі, але лише раз на зупинку.
    LaunchedEffect(jobs) { asked.retainAll { id -> jobs.any { it.id == id && it.state == JobState.ASK } }; if (choose == null) jobs.firstOrNull { it.state == JobState.ASK && it.id !in asked }?.let { asked += it.id; choose = it.id } }
    Scaffold(topBar = { TopAppBar({ Text("Переклади") }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }, actions = { IconButton(settings) { Icon(Icons.Default.Settings, "Налаштування") } }) }, snackbarHost = { SnackbarHost(snack) }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (jobs.isEmpty()) item { Text("Тут будуть переклади, які ви ще не зберегли. Щоб почати, відкрийте меню книги й виберіть «Перекласти».", Modifier.padding(20.dp)) }
            items(jobs, { it.id }) { j -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
                Text(j.title, fontWeight = FontWeight.Medium); val pct = if (j.total > 0) j.done * 100 / j.total else 0
                Text(when (j.state) { JobState.QUEUED -> "У черзі"; JobState.RUNNING -> "Перекладено $pct%"; JobState.PAUSED -> "Пауза · $pct%"; JobState.FAILED -> "Зупинено на $pct%"; JobState.DONE -> "Готово, ще не збережено"; JobState.ASK -> "Потрібне ваше рішення · $pct%"; JobState.WAITING -> "Чекає на квоту, продовжить ${moment(j.resumeAt)} · $pct%" } + (j.engine?.let { " · " + it.removePrefix("claude:").removePrefix("gemini:").replace("offline:mlkit", "офлайн") } ?: ""), style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator({ if (j.total > 0) j.done.toFloat() / j.total else 0f }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
                j.message?.let { Text(it, color = if (j.state == JobState.FAILED || j.state == JobState.ASK) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                if (j.offlineUnits > 0) Text("Без ШІ перекладено фрагментів: ${j.offlineUnits}", style = MaterialTheme.typography.bodySmall)
                if (j.inputTokens > 0) Text("Витрачено токенів: ${"%,d".format(j.inputTokens)} + ${"%,d".format(j.outputTokens)}", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (j.state == JobState.ASK) Button({ choose = j.id }) { Text("Вибрати, як продовжити") }
                    if (j.state == JobState.RUNNING || j.state == JobState.QUEUED || j.state == JobState.WAITING) OutlinedButton({ TranslateService.pause(context, j.id) }) { Text("Пауза") }
                    if (j.state == JobState.PAUSED || j.state == JobState.FAILED) Button({ scope.launch { app.dao.state(j.id, JobState.QUEUED, null); TranslateService.kick(context) } }) { Text("Продовжити") }
                    if (j.state == JobState.PAUSED || j.state == JobState.FAILED || j.state == JobState.WAITING) OutlinedButton({ choose = j.id }) { Text("Змінити рушій") }
                    if (j.done > 0) OutlinedButton({ show(j) }, enabled = busy == null) { Text(if (busy == j.id) "Готую…" else "Переглянути") }
                    if (j.state == JobState.DONE) {
                        Button({ if (j.offlineUnits > 0) keep = j else save(j) }) { Text("Зберегти") }
                        if (j.offlineUnits > 0) OutlinedButton({ choose = j.id }) { Text("Покращити за допомогою ШІ") }
                    }
                    if (j.state != JobState.RUNNING) TextButton({ drop = j }) { Text("Відмовитися") }
                }
            } } }
        }
    }
    jobs.firstOrNull { it.id == choose }?.let { j -> ContinueDialog(j, { choose = null }, { choose = null; settings() }) }
    keep?.let { j -> AlertDialog({ keep = null }, title = { Text("Частину книги перекладено без ШІ") }, text = { Text("Фрагментів, перекладених телефоном: ${j.offlineUnits} з ${j.total}. Вони помітно грубіші. Поки переклад не збережено, їх можна перекласти наново за допомогою ШІ; після збереження - вже ні.") },
        confirmButton = { TextButton({ keep = null; choose = j.id }) { Text("Покращити") } }, dismissButton = { TextButton({ keep = null; save(j) }) { Text("Зберегти як є") } }) }
    drop?.let { j -> AlertDialog({ drop = null }, title = { Text("Видалити переклад?") }, text = { Text("Незбережений переклад «${j.title}» буде втрачено. Оригінал не зміниться.") }, confirmButton = { TextButton({ scope.launch { TranslateService.discard(context, j.id) }; drop = null }) { Text("Видалити") } }, dismissButton = { TextButton({ drop = null }) { Text("Залишити") } }) }
}

private fun moment(at: Long?): String {
    if (at == null) return "згодом"
    val t = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()); val days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.now(), t.toLocalDate())
    return when { days <= 0L -> "сьогодні"; days == 1L -> "завтра"; else -> "%02d.%02d".format(t.dayOfMonth, t.monthValue) } + " о %d:%02d".format(t.hour, t.minute)
}

/** Рушій змінюється лише тут, за вибором користувача: зачекати на квоту, взяти іншу модель чи ключ або перекласти решту на телефоні. */
@Composable
private fun ContinueDialog(j: Translation, close: () -> Unit, settings: () -> Unit) {
    val context = LocalContext.current; val app = context.app
    val improve = j.state == JobState.DONE; val quota = j.resumeAt?.takeIf { it > System.currentTimeMillis() && (j.state == JobState.ASK || j.state == JobState.WAITING) }
    val current = if (j.offlineOnly) null else j.llm ?: Engines.spec(app.prefs.now)
    val options = remember(j.id, j.state) { Engines.available(context).filter { quota == null || it != current } }
    var pick by remember(j.id, j.state) { mutableStateOf(if (quota != null) "wait" else current?.takeIf { it in options } ?: options.firstOrNull() ?: "") }
    val chars by produceState<Long?>(null, j.id) { value = runCatching { withContext(Dispatchers.IO) { TranslationJob(app.jobDir(j.id), TranslationOptions(j.target, j.source)).measure().second } }.getOrNull() }
    val left = if (j.total == 0) 1.0 else (if (improve || j.improve) j.offlineUnits else j.total - j.done).toDouble() / j.total
    @Composable fun option(id: String, title: String, note: String?) = Row(Modifier.fillMaxWidth().clickable { pick = id }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(pick == id, null, Modifier.padding(end = 10.dp)); Column { Text(title); note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
    }
    AlertDialog(close, title = { Text(if (improve) "Чим покращити?" else "Як продовжити переклад?") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        if (!improve) j.message?.let { Text(it, Modifier.padding(bottom = 6.dp)) }
        if (quota != null) option("wait", "Почекати на квоту", "Продовжить ${moment(quota)} і далі чекатиме щодня, доки книга не буде готова")
        options.forEach { spec -> val m = Engines.info(spec)
            option(spec, Engines.title(spec), when { m.outputPrice > 0 -> chars?.let { "Решта книги: приблизно $%.2f".format(Engines.estimate(app.prefs.now, spec, (it * left).toLong(), j.review)) } ?: "Платно"; quota != null && spec.startsWith("geminiFree/") -> "Окрема денна квота, якість може відрізнятися"; else -> null }) }
        if (!improve) option("off", "Офлайн, на телефоні", "Безкоштовно й одразу, але помітно грубіше")
        TextButton(settings) { Text("Ключі та моделі") }
    } }, confirmButton = { TextButton({
        app.scope.launch {
            val now = app.dao.translation(j.id) ?: return@launch
            app.dao.update(when (pick) {
                "wait" -> now.copy(state = JobState.WAITING)
                "off" -> now.copy(state = JobState.QUEUED, offlineOnly = true, resumeAt = null, message = null)
                else -> now.copy(state = JobState.QUEUED, offlineOnly = false, llm = pick, resumeAt = null, message = null, improve = now.improve || improve)
            })
            if (pick == "wait") TranslateService.arm(context) else TranslateService.kick(context)
        }
        close()
    }, enabled = pick.isNotEmpty()) { Text(if (improve) "Покращити" else "Продовжити") } }, dismissButton = { TextButton(close) { Text("Пізніше") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(back: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val s by app.prefs.flow.collectAsStateWithLifecycle(); val scope = rememberCoroutineScope(); val up by app.updater.state.collectAsStateWithLifecycle()
    @Composable fun head(t: String) = Text(t, Modifier.padding(top = 22.dp, bottom = 6.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    Scaffold(topBar = { TopAppBar({ Text("Налаштування") }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 40.dp)) {
            head("Переклад")
            Choice(listOf("geminiFree" to "Gemini безкоштовний", "geminiPaid" to "Gemini платний", "claude" to "Claude"), s.engine) { v -> app.prefs.update { it.copy(engine = v) } }
            key(s.engine) {
                var value by remember { mutableStateOf(app.prefs.key(Engines.keyName(s.engine))) }; var status by remember { mutableStateOf<String?>(null) }; var found by remember { mutableStateOf<List<ModelInfo>>(emptyList()) }
                OutlinedTextField(value, { value = it; app.prefs.setKey(Engines.keyName(s.engine), it); status = null }, Modifier.fillMaxWidth(), label = { Text("Ключ API") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                Row { TextButton({ context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if (s.engine == "claude") "https://platform.claude.com/settings/keys" else "https://aistudio.google.com/apikey"))) }) { Text("Отримати ключ") }
                    TextButton({ status = "Перевіряю…"; scope.launch { status = try { withContext(Dispatchers.IO) { if (s.engine == "claude") { ClaudeEngine(value.trim(), s.claudeModel).complete("Return JSON.", "{\"segments\":[],\"glossary\":{}}", Prompts.translationSchema); "Ключ працює" } else { found = GeminiEngine.listModels(value.trim()); "Ключ працює, моделей: ${found.size}" } } } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message } } }, enabled = value.isNotBlank()) { Text("Перевірити") } }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val models = when (s.engine) { "claude" -> Models.claude; "geminiPaid" -> Models.geminiPaid + found; else -> Models.geminiFree + found }.distinctBy { it.id }
                val current = when (s.engine) { "claude" -> s.claudeModel; "geminiPaid" -> s.geminiPaidModel; else -> s.geminiFreeModel }
                models.forEach { m -> Row(Modifier.fillMaxWidth().clickable { app.prefs.update { when (it.engine) { "claude" -> it.copy(claudeModel = m.id); "geminiPaid" -> it.copy(geminiPaidModel = m.id); else -> it.copy(geminiFreeModel = m.id) } } }, verticalAlignment = Alignment.CenterVertically) { RadioButton(m.id == current, null, Modifier.padding(8.dp)); Text(m.title) } }
            }
            if (s.engine == "geminiPaid") Toggle("Тариф Flex: удвічі дешевше", s.geminiFlex, "Та сама модель, але відповіді повільніші, а коли сервери зайняті, переклад чекає. Діє для нових перекладів книг.") { v -> app.prefs.update { it.copy(geminiFlex = v) } }
            if (s.engine == "geminiPaid") {
                Text("Рівень роздумів", Modifier.padding(top = 6.dp)); Choice(listOf("low" to "Низький", "medium" to "Середній", "high" to "Високий"), s.geminiThinking) { v -> app.prefs.update { it.copy(geminiThinking = v) } }
                Text("Що вищий рівень, то природніший текст і вища ціна: середній приблизно вдвічі дорожчий за низький, високий - утричі. Роздуми оплачуються як відповідь.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("Ключі зберігаються на телефоні в зашифрованому вигляді й надсилаються лише обраному сервісу. На безкоштовному тарифі Google може використовувати надіслані тексти для вдосконалення своїх продуктів.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Toggle("Телефон перекладає те, від чого відмовився ШІ", s.offlineFallback, "Стосується лише окремих фрагментів, які модель відмовилася перекладати. Без цього вони лишаться мовою оригіналу. Коли скінчиться квота або зникне зв'язок, застосунок запитає, як продовжити.") { v -> app.prefs.update { it.copy(offlineFallback = v) } }
            head("Читання")
            Toggle("Показувати сторінки Змісту та Про книгу в тексті", s.servicePages, "Обкладинка, вихідні дані, подяки й друкований зміст. Коли вимкнено, вони доступні за кнопкою «Зміст» і не озвучуються") { v -> app.prefs.update { it.copy(servicePages = v) } }
            head("Читання вголос"); VoiceSheet(s.target, Modifier)
            head("Вигляд застосунку"); Choice(listOf("system" to "Як у системі", "light" to "Світлий", "dark" to "Темний"), s.appDark) { v -> app.prefs.update { it.copy(appDark = v) } }
            head("Оновлення"); Text("Версія ${BuildConfig.VERSION_NAME}")
            Toggle("Перевіряти автоматично", s.autoUpdate) { v -> app.prefs.update { it.copy(autoUpdate = v) } }
            Row(verticalAlignment = Alignment.CenterVertically) { OutlinedButton({ app.scope.launch { app.updater.check(true) } }, enabled = up != UpdateState.Checking) { Text("Перевірити зараз") }; Spacer(Modifier.width(12.dp)); if (up == UpdateState.Checking) CircularProgressIndicator(Modifier.size(20.dp)) else if (up == UpdateState.Latest) Text("Встановлено останню версію") }
        }
    }
}
