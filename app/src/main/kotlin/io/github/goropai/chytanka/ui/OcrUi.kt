package io.github.goropai.chytanka.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.convert.ScanJob
import io.github.goropai.chytanka.core.translate.PageReader
import io.github.goropai.chytanka.core.translate.Prompts
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.ocr.*
import io.github.goropai.chytanka.translate.Engines
import kotlinx.coroutines.*

/** Мова за назвою. Назва латиницею нічого не доводить: так часто записують і українські книги, тож тоді питаємо. */
private fun languageOf(b: Book, target: String): String {
    val t = (b.title + b.path.substringAfterLast('/')).lowercase()
    return b.language?.takeIf { it in Prompts.languages } ?: when { t.any { it in "іїєґ" } -> "uk"; t.any { it in "ыэъё" } -> "ru"; t.any { it in 'а'..'я' } -> if (target == "ru") "ru" else "uk"; else -> "" }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OcrScreen(id: Long, back: () -> Unit, read: () -> Unit, settings: () -> Unit) {
    val context = LocalContext.current; val app = context.app; val scope = rememberCoroutineScope(); val s by app.prefs.flow.collectAsStateWithLifecycle()
    val running by OcrService.state.collectAsStateWithLifecycle(); val mine = running?.takeIf { it.bookId == id }
    var book by remember { mutableStateOf<Book?>(null) }; var job by remember { mutableStateOf<ScanJob?>(null) }; var ready by remember { mutableIntStateOf(0) }; var loaded by remember { mutableStateOf(false) }
    var pages by remember { mutableStateOf<Pair<List<Int>, Int>?>(null) }; var error by remember { mutableStateOf<String?>(null) }; var again by remember { mutableStateOf(false) }; var starting by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    val checking by app.library.converting.collectAsStateWithLifecycle()
    LaunchedEffect(id, mine == null) { val b = app.dao.get(id); book = b; if (b != null) withContext(Dispatchers.IO) { val st = OcrStore(context, b); val j = st.job; val n = j?.let(st::ready) ?: 0; withContext(Dispatchers.Main) { job = j; ready = n; loaded = true; if (mine != null || j?.message != null) starting = false } } }
    // Служба може зупинитися ще до першої сторінки, наприклад без інтернету: тоді причину видно лише у файлі завдання.
    LaunchedEffect(starting) { while (starting) { delay(1500); val b = book ?: continue; val j = withContext(Dispatchers.IO) { OcrStore(context, b).job }; if (j == null || j.done || j.message != null) { job = j; starting = false } } }
    val setup = loaded && (job == null || again)
    LaunchedEffect(setup) { if (setup && pages == null) try { pages = app.library.textless(book!!) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = "Не вдалося прочитати книгу: ${e.message}" } }
    val engines = remember { listOf(OcrRunner.DEVICE) + Engines.available(context).filter { it.startsWith("gemini") } }
    var engine by remember(job?.engine) { mutableStateOf(job?.engine?.takeIf { it in engines } ?: OcrRunner.DEVICE) }
    var language by remember(book, job) { mutableStateOf(job?.language ?: book?.let { languageOf(it, s.target) }.orEmpty()) }; var english by remember(job) { mutableStateOf(job?.english ?: true) }

    @Composable fun choices(count: Int) {
        Text("Чим розпізнавати", Modifier.padding(top = 12.dp), fontWeight = FontWeight.Medium)
        engines.forEach { e -> val m = if (e == OcrRunner.DEVICE) null else Engines.info(e)
            Row(Modifier.fillMaxWidth().clickable { engine = e }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(engine == e, null, Modifier.padding(end = 10.dp))
                Column { Text(if (m == null) "На телефоні" else Engines.title(e))
                    Text(when { m == null -> "Безкоштовно, сторінки нікуди не надсилаються. Таблиці й формули лишаються зображеннями"
                        m.outputPrice > 0 -> "Точніше, із заголовками й таблицями. Приблизно $%.2f".format(PageReader.estimateUsd(m, count)); else -> "Точніше, із заголовками й таблицями. Є денний ліміт запитів" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        if (engines.size == 1) TextButton(settings) { Text("Додати ключ Gemini для точнішого розпізнавання") }
        if (engine != OcrRunner.DEVICE) Text("Знімки сторінок буде надіслано Google." + if (engine.startsWith("geminiFree")) " На безкоштовному тарифі Google може використовувати їх для вдосконалення своїх продуктів." else "", style = MaterialTheme.typography.bodySmall)
        Text("Мова книги", Modifier.padding(top = 12.dp), fontWeight = FontWeight.Medium); Choice(Prompts.languages.map { it.key to it.value.first }, language) { language = it }
        if (language.isEmpty()) { Text("Виберіть мову, якою надруковано книгу: від неї залежить, чи буде текст правильним.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error); return }
        if (language != "en" && engine == OcrRunner.DEVICE) Toggle("Є слова англійською", english, "Терміни, назви, код. Трохи повільніше") { english = it }
        if (engine == OcrRunner.DEVICE) { val mb = TessData.missingMb(context, listOf(language, "en").take(if (english) 2 else 1).distinct()); if (mb > 0) Text("Один раз буде завантажено дані мови: $mb МБ.", style = MaterialTheme.typography.bodySmall) }
    }
    fun launch(fresh: Boolean) { val b = book ?: return; starting = true; scope.launch {
        withContext(Dispatchers.IO) { OcrService.clean(context); val st = OcrStore(context, b); val old = st.job
            if (fresh || old == null) { val list = pages!!.first; st.clear(); st.job = ScanJob(engine, language, english, list) } else st.job = old.copy(engine = engine, language = language, english = english, message = null) }
        job = OcrStore(context, b).job; again = false; OcrService.start(context, id)
    } }

    if (remove) AlertDialog({ remove = false }, title = { Text("Видалити розпізнаний текст?") }, text = { Text("Файл книги й закладки залишаться. Щоб знову читати книгу як текст, її треба буде розпізнати ще раз.") },
        confirmButton = { TextButton({ remove = false; scope.launch { book?.let { b -> withContext(Dispatchers.IO) { OcrStore(context, b).clear() }; app.dao.textMode(id, false) }; again = false; ready = 0; job = null } }) { Text("Видалити") } },
        dismissButton = { TextButton({ remove = false }) { Text("Скасувати") } })

    Scaffold(topBar = { TopAppBar({ Text("Розпізнавання тексту") }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp, 4.dp, 20.dp, 40.dp)) {
            book?.let { Text(it.title, style = MaterialTheme.typography.titleMedium) }; val j = job
            when {
                !loaded -> CircularProgressIndicator(Modifier.padding(20.dp))
                mine != null || starting -> {
                    val done = mine?.done ?: ready; val total = mine?.total ?: j?.pages?.size ?: 0
                    Text("Розпізнано сторінок: $done з $total", Modifier.padding(top = 16.dp)); LinearProgressIndicator({ if (total > 0) done.toFloat() / total else 0f }, Modifier.fillMaxWidth().padding(vertical = 12.dp))
                    Text(mine?.note ?: if (mine == null) "У черзі" else "Можна закрити цей екран: робота триватиме у фоні, а про завершення нагадає сповіщення.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton({ starting = false; OcrService.pause(context, id) }, Modifier.padding(top = 12.dp)) { Text("Пауза") }
                }
                error != null -> Text(error!!, Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.error)
                setup -> { val p = pages
                    if (p == null) { Text("Шукаю сторінки без тексту" + (checking?.let { ": ${(it * 100).toInt()}%" } ?: ""), Modifier.padding(top = 16.dp)); LinearProgressIndicator({ checking ?: 0f }, Modifier.fillMaxWidth().padding(vertical = 12.dp)) }
                    else if (p.first.isEmpty()) Text("Ця книга вже має текст на всіх сторінках, розпізнавати нічого.", Modifier.padding(top = 16.dp))
                    else {
                        Text("Сторінок без тексту: ${p.first.size} з ${p.second}. Текст, заголовки й зображення з них стануть книгою, яку можна читати, слухати, шукати в ній і перекладати. Сам файл книги не зміниться.", Modifier.padding(top = 12.dp))
                        choices(p.first.size)
                        Row(Modifier.padding(top = 16.dp), Arrangement.spacedBy(8.dp)) { Button({ launch(true) }, enabled = language.isNotEmpty()) { Text("Розпізнати") }; if (again) TextButton({ again = false }) { Text("Скасувати") } }
                        if (again) Text("Попередній результат буде замінено.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                j!!.done -> {
                    Text("Готово: розпізнано сторінок ${j.pages.size}.", Modifier.padding(top = 16.dp))
                    if (j.replaced > 0) Text("Сторінок, які ШІ відмовився читати й розпізнав сам телефон: ${j.replaced}.", style = MaterialTheme.typography.bodySmall)
                    Text("Розпізнавання може помилятися. Оригінал завжди доступний у режимі сторінок.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.padding(top = 16.dp), Arrangement.spacedBy(8.dp)) { Button({ scope.launch { app.dao.textMode(id, true); read() } }) { Text("Читати") }; OutlinedButton({ again = true }) { Text("Розпізнати наново") } }
                    TextButton({ remove = true }, Modifier.padding(top = 4.dp)) { Text("Видалити розпізнаний текст") }
                }
                else -> {
                    Text("Розпізнано сторінок: $ready з ${j.pages.size}", Modifier.padding(top = 16.dp)); LinearProgressIndicator({ ready.toFloat() / j.pages.size }, Modifier.fillMaxWidth().padding(vertical = 12.dp))
                    j.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) { Button({ launch(false) }) { Text("Продовжити") }; TextButton({ again = true }) { Text("Почати спочатку") } }
                    TextButton({ remove = true }) { Text("Видалити розпізнане") }
                    choices(j.pages.size - ready)
                }
            }
        }
    }
}
