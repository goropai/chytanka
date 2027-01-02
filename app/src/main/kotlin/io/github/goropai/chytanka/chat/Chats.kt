package io.github.goropai.chytanka.chat

import android.content.Context
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.chat.*
import io.github.goropai.chytanka.core.translate.EngineException
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.data.Chat
import io.github.goropai.chytanka.data.Message
import io.github.goropai.chytanka.data.Settings
import io.github.goropai.chytanka.data.Title
import io.github.goropai.chytanka.translate.Engines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Розмови «Співрозмовника». Відповідь готується поза екраном, тож її можна дочекатися, читаючи книгу. */
class Chats(private val context: Context) {
    /** Що зараз відбувається в розмові або чим закінчилася невдала спроба. */
    class Now(val text: String, val failed: Boolean = false, /** Ліміт вибраної моделі вичерпано, а інші безкоштовні є. */ val limit: Boolean = false, val hint: String? = null, /** Відповідь, яку модель ще пише. */ val partial: String = "")
    val now = MutableStateFlow<Map<Long, Now>>(emptyMap())
    val index = BookIndex(context)
    private val jobs = HashMap<Long, Job>(); private val dao get() = context.app.dao

    /** Книги, про які йдеться: «all», «shelf:3» або «book:12». */
    suspend fun books(scope: String): List<Title> = withContext(Dispatchers.Default) {
        val all = Title.of(dao.list().filter { it.shown }); val id = scope.substringAfter(':', "").toLongOrNull()
        when { scope.startsWith("book:") -> all.filter { t -> t.forms.any { it.id == id } }
            scope.startsWith("shelf:") -> { val inside = dao.shelfBooks().first().filter { it.shelfId == id }.mapTo(HashSet()) { it.bookId }; all.filter { t -> t.forms.any { it.id in inside } } }
            else -> all }
    }

    suspend fun send(chat: Long, scope: String, text: String, preset: String? = null, aloud: Boolean = false): Long {
        val time = System.currentTimeMillis()
        val id = if (chat > 0) chat else dao.insert(Chat(title = text.replace(Regex("\\s+"), " ").take(80), scope = scope, updated = time))
        dao.insert(Message(chatId = id, mine = true, text = text, created = time, preset = preset)); dao.touch(id, time); answer(id, aloud = aloud); return id
    }

    fun stop(chat: Long) { jobs.remove(chat)?.cancel(); now.update { it - chat } }

    /** Відповідь на останнє запитання; так само повторюємо спробу після помилки. */
    fun answer(chat: Long, model: String? = null, /** Відповідь слухатимуть, а не читатимуть. */ aloud: Boolean = false) {
        if (jobs[chat]?.isActive == true) return
        jobs[chat] = context.app.scope.launch {
            var last = ""; var hint: String? = null; var chosen: String? = null
            fun say(t: String) { last = t; now.update { it + (chat to Now(t, hint = hint)) } }
            // Частини приходять з іншого потоку, тож можуть запізнитися після зупинки чи збою.
            fun write(t: String) = now.update { if (it[chat]?.failed == false) it + (chat to Now(last, hint = hint, partial = t)) else it }
            try {
                say("Думаю…"); val s = context.app.prefs.now; chosen = model ?: spec(context, s); val spec = chosen ?: throw EngineException.Unavailable("Виберіть модель ШІ для розмови")
                val talk = dao.chat(chat) ?: return@launch; val all = dao.messages(chat).first(); val question = all.lastOrNull() ?: return@launch; if (!question.mine) return@launch
                val preset = question.preset
                fun engine(m: String) = Engines.forSpec(context, m, "low", true) ?: throw EngineException.Unavailable("Для вибраної моделі не додано ключ API")
                val race = if (spec != AUTO) null else Race(free(context).map { it to engine(it) }, bad, if (preset != null) 60_000 else if (aloud) 5_000 else 12_000, if (preset != null) 30_000 else if (aloud) 3_000 else 6_000) { m, before -> hint = before?.let { "${Engines.info(it).title} не відповідає, пробую ${Engines.info(m).title}" }; say(last) }
                val engine = race ?: engine(spec)
                suspend fun save(r: Answer, note: String?) {
                    val answered = race?.winner ?: spec; val m = Engines.info(answered); val time = System.currentTimeMillis()
                    dao.insert(Message(chatId = chat, mine = false, text = r.text, sources = Json.encodeToString(r.sources), basis = r.basis, engine = answered, note = note, input = r.usage.inputTokens, output = r.usage.outputTokens,
                        cost = (r.usage.inputTokens * m.inputPrice + r.usage.outputTokens * m.outputPrice) / 1e6, created = time, preset = preset)); dao.touch(chat, time)
                    now.update { it - chat }
                }
                if (preset != null) {
                    val m = material(preset, ::say); val language = java.util.Locale.forLanguageTag(s.target).getDisplayLanguage(java.util.Locale.ENGLISH)
                    val r = withContext(Dispatchers.Default) { Digest(engine, TalkOptions(s.chatLength, instruction = s.chatInstruction)).run(m.kind, BookRef(m.book.id, m.book.title, m.book.author, m.book.language), m.section, m.text, language,
                        { i, n -> say(if (n == 1) "Читаю текст…" else if (i == 0) "Зводжу прочитане…" else "Читаю частину $i з $n…") }, ::write) { say("Ліміт запитів, чекаю $it с") } }
                    save(r, if (m.rough) "Місце зупинки визначено приблизно, за сторінкою." else null); return@launch
                }
                val books = books(talk.scope).map { BookIndex.text(it) }; if (books.isEmpty()) throw EngineException.BadOutput("Тут немає жодної книги. Виберіть, де шукати.")
                index.start(books.mapTo(HashSet()) { it.id })
                if (books.size == 1) waitFor(books[0], ::say)
                val states = index.states.value; val ready = books.filter { states[it.id] == BookIndex.State.READY }; val titles = ready.associate { it.id to it.title }
                val outline = if (ready.size == 1) outline(ready[0]) else emptyList()
                var read = ""
                val r = withContext(Dispatchers.Default) {
                    Talk(engine, TalkOptions(if (aloud) "short" else s.chatLength, s.chatGeneral, s.chatInstruction, aloud, s.chatExcerpts)) { q, n -> index.search(q.text, if (q.book in titles) mapOf(q.book to titles.getValue(q.book)) else titles, n) }
                        .ask(question.text, all.dropLast(1).map { Turn(it.mine, it.text) }, ready.map { BookRef(it.id, it.title, it.author, it.language) }, outline, ::write) { step ->
                            say(when (step) { is Step.Search -> { read = step.queries.joinToString(", "); "Шукаю: $read" }; Step.Think -> if (read.isEmpty()) "Думаю, що шукати…" else "Читаю знайдене: $read"; is Step.Wait -> "Ліміт запитів, чекаю ${step.seconds} с" }) }
                }
                val waiting = books.count { (states[it.id] ?: BookIndex.State.WAITING) == BookIndex.State.WAITING }
                val note = if (waiting > 0) "Ще готуються книги: $waiting. У них пошуку не було." else null
                save(r, note)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { now.update { it + (chat to Now(e.message ?: "Не вдалося отримати відповідь", true, limited(e, chosen))) } }
        }
    }

    /** Текст для готового запиту. [rough] - місце читання відоме лише за сторінкою. */
    class Material(val kind: Digest.Kind, val book: Book, val section: String, val text: List<Found>, val rough: Boolean = false)

    /** Розбирає ключ готового запиту; книга спершу має потрапити в індекс. */
    suspend fun material(preset: String, say: (String) -> Unit = {}): Material {
        val p = preset.split(':'); val b = books("book:${p[1]}").firstOrNull()?.let { BookIndex.text(it) } ?: throw EngineException.BadOutput("Цієї книги вже немає в бібліотеці.")
        index.start(setOf(b.id)); waitFor(b, say); val text = index.all(b.id, b.title)
        return when (p[0]) {
            "chapter" -> withContext(Dispatchers.IO) { EpubBook(context.app.library.epub(b)).use { e -> val i = p[2].toInt(); if (i !in e.toc.indices) throw EngineException.BadOutput("Цього розділу вже немає в змісті."); Material(Digest.Kind.CHAPTER, b, e.toc[i].title, Digest.section(e, i, text)) } }
            "recap" -> if (p[2] == "p") { val limit = text.sumOf { it.text.length.toLong() } * p[3].toLong() / 1000; var sum = 0L; Material(Digest.Kind.RECAP, b, "", text.takeWhile { f -> sum += f.text.length; sum <= limit }.ifEmpty { text.take(1) }, true) }
                else { val c = p[2].toInt(); val at = p[3].toInt(); Material(Digest.Kind.RECAP, b, "", text.takeWhile { it.chapter < c || it.chapter == c && it.block <= at }.ifEmpty { text.take(1) }) }
            else -> Material(Digest.Kind.BOOK, b, "", text)
        }
    }

    /** Ключ «на чому я зупинився» або null, якщо книгу ще не почато. Сторінки PDF не мають точного відповідника в тексті, тож беремо частку. */
    suspend fun recap(book: Long): String? {
        val t = books("book:$book").firstOrNull() ?: return null; val b = BookIndex.text(t); val read = t.forms.filter { it.progress > 0 }.maxByOrNull { it.opened } ?: return null
        return if (read.id == b.id && (!b.paged || b.textMode)) "recap:${b.id}:${read.chapter}:${read.block}" else "recap:${b.id}:p:${(read.progress * 1000).toInt()}"
    }

    /** Розділи для вибору: номер у змісті, назва й рівень; другий - той, де зупинився читач. */
    suspend fun chapters(book: Long): Pair<List<Triple<Int, String, Int>>, Int> = withContext(Dispatchers.IO) {
        val t = books("book:$book").firstOrNull() ?: return@withContext emptyList<Triple<Int, String, Int>>() to -1; val b = BookIndex.text(t)
        EpubBook(context.app.library.epub(b)).use { e -> val list = e.toc.withIndex().filter { (_, x) -> x.spineIndex >= 0 && x.spineIndex !in e.hidden }
            list.map { (i, x) -> Triple(i, x.title, x.depth) } to if (b.progress > 0 && (!b.paged || b.textMode)) list.lastOrNull { (_, x) -> x.spineIndex < b.chapter || x.spineIndex == b.chapter && Digest.block(e, x.spineIndex, x.fragment) <= b.block }?.index ?: -1 else -1 }
    }

    /** До якого часу модель краще не брати першою: вона мовчала, дала збій або вичерпала ліміт. */
    private val bad = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Вибрану модель чекаємо скільки треба; іншу пропонуємо, лише коли вичерпано ліміт. */
    private fun limited(e: Exception, spec: String?): Boolean {
        if (spec == null || spec == AUTO || !(e is EngineException.RateLimited || e is EngineException.Unavailable && e.resetAt != null)) return false
        bad[spec] = Race.until(e as EngineException, System.currentTimeMillis()); return free(context).any { it != spec }
    }

    /** Розмова про одну книгу не має сенсу, доки її не прочитано. */
    private suspend fun waitFor(b: Book, say: (String) -> Unit) {
        say("Готую книгу до пошуку…")
        when (index.states.first { (it[b.id] ?: BookIndex.State.WAITING) != BookIndex.State.WAITING }[b.id]) {
            BookIndex.State.SCAN -> throw EngineException.BadOutput("У цій книзі немає тексту, лише знімки сторінок. Спершу розпізнайте текст.")
            BookIndex.State.FAILED -> throw EngineException.BadOutput("Не вдалося прочитати текст цієї книги.")
            else -> say("Думаю…")
        }
    }

    private suspend fun outline(b: Book) = withContext(Dispatchers.IO) { runCatching { EpubBook(context.app.library.epub(b)).use { e -> e.toc.map { "  ".repeat(it.depth.coerceIn(0, 4)) + it.title } } }.getOrDefault(emptyList()) }

    companion object {
        /** Перебір безкоштовних моделей замість однієї вибраної. */
        const val AUTO = "auto"
        private fun free(c: Context) = available(c).filter { it.startsWith("geminiFree") }
        fun title(spec: String) = if (spec == AUTO) "Автоматично" else Engines.title(spec)
        /** Моделі для розмови. Flex відповідає надто довго, тож його тут немає. */
        fun available(c: Context) = Engines.available(c).filter { !it.startsWith("geminiFlex") }
        /** Доки модель не вибрано, перебираємо безкоштовні. Платну беремо, лише коли її вибрав користувач. */
        fun spec(c: Context, s: Settings): String? = available(c).let { a -> if (s.chatModel.isNotEmpty()) s.chatModel.takeIf { it in a } else AUTO.takeIf { a.any { it.startsWith("geminiFree") } } }
    }
}
