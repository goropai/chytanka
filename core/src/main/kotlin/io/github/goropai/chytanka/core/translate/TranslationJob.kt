package io.github.goropai.chytanka.core.translate

import io.github.goropai.chytanka.core.book.Blocks
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.byLocal
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.book.local
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class DoneUnit(val key: String, val text: String, val engine: String)

@Serializable
private data class Notes(val style: String = "", val terms: Map<String, String> = emptyMap())

data class Progress(
    val done: Int, val total: Int, val engine: String?, val message: String?,
    val inputTokens: Long, val outputTokens: Long, val offlineUnits: Int,
)

class TranslationOptions(
    val target: String = "uk",
    val source: String? = null,
    /** Другий прохід: редактор звіряє переклад з оригіналом. */
    val review: Boolean = false,
    /** Перекласти заново фрагменти, зроблені офлайн-перекладачем. */
    val improveOffline: Boolean = false,
)

/**
 * Переклад однієї книги в тимчасовій теці [dir]: source.epub, units.jsonl (готові фрагменти), notes.json, result.epub.
 * Кожна порція одразу пишеться на диск, тож після перерви робота продовжується з того самого місця.
 */
class TranslationJob(private val dir: File, private val options: TranslationOptions) {
    val source = File(dir, "source.epub")
    val result = File(dir, "result.epub")
    private val unitsFile = File(dir, "units.jsonl")
    private val notesFile = File(dir, "notes.json")
    private val json = Json { ignoreUnknownKeys = true }

    // Розділи перекладаються в кількох потоках: змінюємо стан і звітуємо про поступ лише під lock.
    private val lock = Any()
    private val done = ConcurrentHashMap<String, DoneUnit>()
    @Volatile private var notes = Notes()
    private var inputTokens = 0L
    private var outputTokens = 0L

    init {
        dir.mkdirs()
        if (unitsFile.exists()) unitsFile.forEachLine { l ->
            // Останній рядок може бути обірваний, якщо процес завершився під час запису.
            runCatching { json.decodeFromString<DoneUnit>(l) }.getOrNull()?.let { done[it.key] = it }
        }
        if (notesFile.exists()) notes = runCatching { json.decodeFromString<Notes>(notesFile.readText()) }.getOrDefault(Notes())
    }

    private class DocUnits(val path: String, val doc: Document, val units: List<Pair<String, Segment>>)

    private fun documents(book: EpubBook): List<String> =
        (book.spine.map { it.path } + listOfNotNull(book.navPath, book.ncxPath, book.opfPath)).distinct()

    private fun load(book: EpubBook, path: String): DocUnits {
        val doc = book.xml(path)
        val leaves: List<Element> = when {
            path == book.opfPath -> listOf("title", "description").mapNotNull { doc.byLocal(it).firstOrNull() }
            path == book.ncxPath -> doc.byLocal("text")
            else -> Blocks.leaves(doc) + listOfNotNull(doc.byLocal("title").firstOrNull { it.parent()?.local() == "head" })
        }
        return DocUnits(path, doc, leaves.mapIndexedNotNull { i, e -> Segment.of(e)?.let { "$path#$i" to it } })
    }

    /** Кількість фрагментів і символів для оцінки обсягу. */
    fun measure(): Pair<Int, Long> = EpubBook(source).use { b ->
        var n = 0; var chars = 0L
        for (p in documents(b)) load(b, p).units.forEach { n++; chars += it.second.source.length }
        n to chars
    }

    val offlineUnits get() = done.values.count { it.engine.startsWith("offline") }

    /**
     * [llm] перекладає всю книгу; якщо він недоступний, робота зупиняється винятком [EngineException.Unavailable], а рушій сам не змінюється.
     * [plain] працює, коли [llm] немає, а інакше лише для окремих фрагментів, які модель відмовилася перекладати.
     */
    suspend fun run(llm: LlmEngine?, plain: PlainEngine?, onProgress: (Progress) -> Unit) {
        EpubBook(source).use { book ->
            val info = BookInfo(book.metadata.title, book.metadata.authors, options.source ?: book.metadata.language ?: detect(book))
            val docs = documents(book)
            val total = docs.sumOf { load(book, it).units.size }
            val improve = options.improveOffline && llm != null
            val chain = Chain(llm, plain)
            var message: String? = null
            fun report() = synchronized(lock) { onProgress(Progress((done.size - if (improve) offlineUnits else 0).coerceIn(0, total), total, chain.current, message, inputTokens, outputTokens, offlineUnits)) }
            chain.onMessage = { synchronized(lock) { message = it; report() } }
            report()

            if (notes.style.isEmpty() && llm != null) analyse(book, info, chain)
            val style = notes.style.ifBlank { null }
            val gate = Semaphore(llm?.parallelism ?: 1)

            val headings by lazy { translatedHeadings(book) }

            suspend fun doc(path: String) {
                val units = load(book, path).units
                val todo = units.filter { (k, _) -> done[k].let { it == null || improve && it.engine.startsWith("offline") } }.toMutableList()
                if (book.spineIndexOf(path) < 0) reuse(units, todo, headings)
                val order = units.withIndex().associate { it.value.first to it.index }
                for (batch in batches(todo, llm?.maxChars ?: 4_000)) {
                    val at = order.getValue(batch.first().first)
                    val before = units.subList((at - 4).coerceAtLeast(0), at).mapNotNull { (k, s) -> done[k]?.let { s.source.take(600) to it.text.take(900) } }
                    val out = chain.translate(info, style, batch, before)
                    synchronized(lock) { save(out.units); out.terms.forEach { (s, t) -> addTerm(s, t) }; saveNotes() }
                    report()
                }
            }
            coroutineScope {
                // Розділи йдуть паралельно (якщо дозволяє рушій), порції в розділі - послідовно, заради контексту.
                val (body, service) = docs.partition { p -> book.spineIndexOf(p) >= 0 }
                val jobs = body.map { p -> launch { gate.withPermit { doc(p) } } }
                jobs.forEach { it.join() }
                service.forEach { doc(it) }
            }
            message = null
            build()
            report()
        }
    }

    /** Пункти змісту зазвичай повторюють заголовки: беремо готовий переклад, щоб вони збігалися. */
    private fun translatedHeadings(book: EpubBook): Map<String, DoneUnit> {
        val out = HashMap<String, DoneUnit>()
        for (p in book.spine) if (p.path != book.navPath) load(book, p.path).units.forEach { (k, s) -> if (s.plain.length < 200) done[k]?.let { out.putIfAbsent(s.plain.lowercase(), it) } }
        return out
    }

    private fun reuse(units: List<Pair<String, Segment>>, todo: MutableList<Pair<String, Segment>>, memory: Map<String, DoneUnit>) {
        val ready = todo.mapNotNull { (k, s) ->
            val hit = memory[s.plain.lowercase()] ?: return@mapNotNull null
            val text = hit.text.replace(Regex("</?[gcx]\\d+/?>"), " ").replace(Regex("\\s+"), " ").trim()
            // Якщо в пункті змісту є власні мітки, переклад без них не підійде.
            DoneUnit(k, text, hit.engine).takeIf { s.problem(text) == null }
        }
        if (ready.isEmpty()) return
        synchronized(lock) { save(ready) }
        val keys = ready.mapTo(HashSet()) { it.key }
        todo.removeAll { it.first in keys }
    }

    private fun batches(units: List<Pair<String, Segment>>, max: Int): List<List<Pair<String, Segment>>> {
        val out = ArrayList<List<Pair<String, Segment>>>(); var cur = ArrayList<Pair<String, Segment>>(); var size = 0
        for (u in units) {
            if (cur.isNotEmpty() && (size + u.second.source.length > max || cur.size >= 120)) { out += cur; cur = ArrayList(); size = 0 }
            cur += u; size += u.second.source.length
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun save(units: List<DoneUnit>) {
        FileOutputStream(unitsFile, true).bufferedWriter().use { w -> units.forEach { done[it.key] = it; w.write(json.encodeToString(DoneUnit.serializer(), it)); w.newLine() } }
    }

    private fun addTerm(s: String, t: String) {
        if (s.length in 2..80 && t.isNotBlank() && t.length < 120 && notes.terms.size < 1500 && notes.terms.keys.none { it.equals(s, true) }) notes = notes.copy(terms = notes.terms + (s to t))
    }

    private fun saveNotes() {
        val tmp = File(dir, "notes.tmp"); tmp.writeText(json.encodeToString(Notes.serializer(), notes)); notesFile.delete(); tmp.renameTo(notesFile)
    }

    private fun detect(book: EpubBook): String? = guessLanguage(book.spine.asSequence().map { runCatching { book.xml(it.path).text() }.getOrDefault("") }.filter { it.length > 500 }.take(3).joinToString(" "))

    private suspend fun analyse(book: EpubBook, info: BookInfo, chain: Chain) {
        val headings = book.toc.map { it.title }
        val texts = book.spine.map { runCatching { book.xml(it.path).byLocal("body").firstOrNull()?.text() }.getOrNull().orEmpty() }.filter { it.length > 1500 }
        val sample = listOf(0.05, 0.3, 0.6, 0.85).mapNotNull { texts.getOrNull((texts.size * it).toInt()) }.distinct().joinToString("\n\n---\n\n") { it.take(5000) }
        val (system, user) = Prompts.analysis(info, options.target, headings, sample)
        val reply = try { chain.llm { it.complete(system, user, Prompts.analysisSchema) } } catch (_: EngineException.BadOutput) { return }
        val o = runCatching { json.parseToJsonElement(reply.json).jsonObject }.getOrNull() ?: return
        notes = notes.copy(style = o["style"]?.jsonPrimitive?.contentOrNull.orEmpty())
        terms(o).forEach { (s, t) -> addTerm(s, t) }
        saveNotes()
    }

    private fun terms(o: JsonObject) = o["terms"]?.let { it as? JsonArray }.orEmpty().mapNotNull { t ->
        val x = t as? JsonObject ?: return@mapNotNull null
        (x["source"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) to (x["target"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null)
    }

    private class Out(val units: List<DoneUnit>, val terms: List<Pair<String, String>>)

    private inner class Chain(private val engine: LlmEngine?, private val plain: PlainEngine?) {
        @Volatile private var dead: EngineException.Unavailable? = null
        var onMessage: (String?) -> Unit = {}
        @Volatile var current: String? = engine?.id ?: plain?.let { "offline:${it.id}" }

        /** Повторює тимчасові збої. Якщо рушій недоступний, кидає [EngineException.Unavailable]. */
        suspend fun llm(call: suspend (LlmEngine) -> LlmReply): LlmReply {
            val e = engine ?: throw EngineException.Unavailable("Не вибрано рушій перекладу")
            fun stop(x: EngineException): Nothing { throw (x as? EngineException.Unavailable ?: EngineException.Unavailable(x.message.orEmpty())).also { dead = it } }
            var attempt = 0
            while (true) {
                dead?.let { throw it }
                try {
                    val r = call(e)
                    synchronized(lock) { inputTokens += r.usage.inputTokens; outputTokens += r.usage.outputTokens }
                    onMessage(null)
                    return r
                } catch (x: EngineException) {
                    attempt++
                    when (x) {
                        is EngineException.Unavailable -> stop(x)
                        is EngineException.BadOutput -> throw x
                        is EngineException.RateLimited -> {
                            if (attempt > 6) stop(x)
                            val wait = (x.retryAfterMs ?: (15_000L shl (attempt - 1).coerceAtMost(3))).coerceIn(500, 180_000) + 500
                            onMessage("Ліміт запитів, пауза ${wait / 1000} с"); delay(wait)
                        }
                        // Коротка втрата мережі не має зупиняти багатогодинний переклад: чекаємо близько десяти хвилин.
                        is EngineException.Offline -> { if (attempt > 20) stop(x); onMessage("Немає зв'язку, повторюю"); delay((3_000L * attempt).coerceAtMost(45_000)) }
                        // Разом близько двох годин, далі питаємо користувача.
                        is EngineException.Busy -> { if (attempt > 28) stop(x); onMessage("Дешевий тариф зайнятий, повторюю"); delay((20_000L * attempt).coerceAtMost(300_000)) }
                        is EngineException.Transient -> { if (attempt > 7) stop(x); onMessage("Збій сервера, повторюю"); delay((3_000L shl attempt).coerceAtMost(60_000)) }
                    }
                }
            }
        }

        suspend fun translate(info: BookInfo, style: String?, batch: List<Pair<String, Segment>>, before: List<Pair<String, String>>): Out {
            if (engine == null) return offline(batch)
            val sys = Prompts.system(info, options.target, style)
            val user = request(batch.map { it.second.source }, before)
            val parsed = try { parse(llm { it.complete(sys, user, Prompts.translationSchema) }.json, batch.size) } catch (e: EngineException.BadOutput) { onMessage(e.message); null to emptyList() }
            val texts = parsed.first?.toMutableList() ?: return if (batch.size == 1) refused(batch) else split(info, style, batch, before)
            val terms = parsed.second
            if (options.review) review(info, style, batch, texts)
            val good = ArrayList<DoneUnit>(); val bad = ArrayList<Pair<String, Segment>>()
            batch.forEachIndexed { i, u ->
                val t = texts[i]
                if (t != null && u.second.problem(t) == null) good += DoneUnit(u.first, t, engine.id) else bad += u
            }
            if (bad.isEmpty()) return Out(good, terms)
            if (bad.size == batch.size && batch.size > 1) return split(info, style, batch, before)
            for (u in bad) {
                // Повторюємо поодинці; якщо мітки знову порушено, беремо текст і відновлюємо об'єкти в кінці абзацу.
                val fix = try { parse(llm { it.complete(sys, request(listOf(u.second.source), before), Prompts.translationSchema) }.json, 1).first?.get(0) } catch (_: EngineException.BadOutput) { null }
                val text = fix ?: texts[batch.indexOf(u)]
                if (text.isNullOrBlank()) good += refused(listOf(u)).units else good += DoneUnit(u.first, text, engine.id)
            }
            return Out(good, terms)
        }

        /** Модель відмовилася від фрагмента: перекладає телефон, а якщо не може, лишається оригінал. Обидва випадки можна покращити згодом. */
        private suspend fun refused(batch: List<Pair<String, Segment>>): Out {
            if (plain != null) try { return Out(batch.map { (k, s) -> DoneUnit(k, OfflineText.translate(s, plain), "offline:${plain.id}") }, emptyList()) }
            catch (x: CancellationException) { throw x } catch (_: Exception) { }
            return Out(batch.map { (k, s) -> DoneUnit(k, s.source, "offline:none") }, emptyList())
        }

        private suspend fun split(info: BookInfo, style: String?, batch: List<Pair<String, Segment>>, before: List<Pair<String, String>>): Out {
            val half = batch.size / 2
            val a = translate(info, style, batch.subList(0, half), before)
            val b = translate(info, style, batch.subList(half, batch.size), before)
            return Out(a.units + b.units, a.terms + b.terms)
        }

        private suspend fun review(info: BookInfo, style: String?, batch: List<Pair<String, Segment>>, texts: MutableList<String?>) {
            val user = buildJsonObject {
                put("glossary", glossary(batch.map { it.second.source }))
                // Редактор повертає лише виправлене, решта чернетки лишається без змін.
                putJsonArray("segments") { batch.forEachIndexed { i, u -> texts[i]?.let { t -> addJsonObject { put("id", i + 1); put("source", u.second.source); put("draft", t) } } } }
            }.toString()
            val r = try { llm { it.complete(Prompts.reviewSystem(info, options.target, style), user, Prompts.translationSchema) } } catch (_: EngineException.BadOutput) { return }
            parse(r.json, batch.size).first?.forEachIndexed { i, t -> if (t != null && batch[i].second.problem(t) == null) texts[i] = t }
        }

        private suspend fun offline(batch: List<Pair<String, Segment>>): Out {
            val p = plain ?: throw EngineException.Unavailable("Немає доступного перекладача")
            return Out(batch.map { (k, s) -> DoneUnit(k, OfflineText.translate(s, p), "offline:${p.id}") }, emptyList())
        }
    }

    private fun glossary(sources: List<String>): JsonObject {
        val text = sources.joinToString("\n").lowercase()
        return buildJsonObject { notes.terms.entries.filter { it.key.lowercase() in text }.take(150).forEach { put(it.key, it.value) } }
    }

    private fun request(sources: List<String>, before: List<Pair<String, String>>) = buildJsonObject {
        put("glossary", glossary(sources))
        putJsonArray("context_before") { before.forEach { (s, t) -> addJsonObject { put("source", s); put("translation", t) } } }
        putJsonArray("segments") { sources.forEachIndexed { i, s -> addJsonObject { put("id", i + 1); put("text", s) } } }
    }.toString()

    private fun parse(text: String, count: Int): Pair<List<String?>?, List<Pair<String, String>>> {
        val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null to emptyList()
        val out = arrayOfNulls<String>(count)
        for (s in (o["segments"] as? JsonArray).orEmpty()) {
            val x = s as? JsonObject ?: continue
            val id = x["id"]?.jsonPrimitive?.intOrNull ?: continue
            if (id in 1..count) out[id - 1] = x["text"]?.jsonPrimitive?.contentOrNull
        }
        return out.toList().takeIf { l -> l.any { it != null } } to terms(o)
    }

    /** Збирає EPUB; ще не перекладені фрагменти лишаються мовою оригіналу, тож переглянути можна будь-коли. */
    fun build(): File {
        EpubBook(source).use { book ->
            val replace = HashMap<String, ByteArray>()
            for (path in documents(book)) {
                val d = load(book, path)
                var changed = path == book.opfPath
                for ((k, s) in d.units) done[k]?.let { s.apply(it.text); changed = true }
                if (!changed) continue
                if (path == book.opfPath) d.doc.byLocal("language").firstOrNull()?.text(options.target)
                d.doc.byLocal("html").firstOrNull()?.let { h -> h.attr("lang", options.target); h.attr("xml:lang", options.target) }
                Blocks.unwrap(d.doc)
                d.doc.outputSettings().prettyPrint(false).syntax(Document.OutputSettings.Syntax.xml).escapeMode(Entities.EscapeMode.xhtml).charset(Charsets.UTF_8)
                replace[path] = d.doc.outerHtml().toByteArray()
            }
            EpubWriter.rewrite(source, result, replace)
        }
        return result
    }
}

/** Офлайн-перекладач не розуміє міток: перекладаємо текст між об'єктами, а форматування зберігаємо, лише коли це безпечно. */
internal object OfflineText {
    private val objects = Regex("<c(\\d+)>.*?</c\\1>|<x\\d+/>", RegexOption.DOT_MATCHES_ALL)
    private val format = Regex("</?g\\d+>")

    suspend fun translate(s: Segment, engine: PlainEngine): String {
        val out = StringBuilder(); var pos = 0
        suspend fun piece(t: String) {
            val clean = format.replace(t, "").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            if (clean.none { it.isLetter() }) { out.append(format.replace(t, "")); return }
            val tr = engine.translate(clean.trim()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            if (clean.first().isWhitespace()) out.append(' ')
            out.append(tr)
            if (clean.last().isWhitespace()) out.append(' ')
        }
        for (m in objects.findAll(s.source)) {
            if (m.range.first > pos) piece(s.source.substring(pos, m.range.first))
            out.append(m.value); pos = m.range.last + 1
        }
        if (pos < s.source.length) piece(s.source.substring(pos))
        return out.toString()
    }
}
