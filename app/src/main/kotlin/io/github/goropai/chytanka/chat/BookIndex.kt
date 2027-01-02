package io.github.goropai.chytanka.chat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.chat.Found
import io.github.goropai.chytanka.core.chat.Passages
import io.github.goropai.chytanka.core.chat.Rank
import io.github.goropai.chytanka.core.chat.Words
import io.github.goropai.chytanka.core.convert.NoTextLayer
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.data.Title
import io.github.goropai.chytanka.ocr.OcrStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Повнотекстовий індекс бібліотеки для «Співрозмовника»: будується на телефоні й нікуди не надсилається.
 * Окремий файл бази: його можна стерти й побудувати знову, не зачепивши закладок і цитат.
 */
class BookIndex(private val context: Context) {
    /** READY - можна шукати, SCAN - немає тексту, FAILED - прочитати не вдалося; решта ще чекає. */
    enum class State { WAITING, READY, SCAN, FAILED }
    class Progress(val title: String, val left: Int)

    val progress = MutableStateFlow<Progress?>(null)
    /** Стан кожної книги за номером формату, з якого взято текст. */
    val states = MutableStateFlow<Map<Long, State>>(emptyMap())
    @Volatile private var first: Set<Long> = emptySet(); private var job: Job? = null

    private val helper = object : SQLiteOpenHelper(context, "index.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE source(book INTEGER PRIMARY KEY, stamp TEXT NOT NULL, state TEXT NOT NULL, tries INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE passage(id INTEGER PRIMARY KEY, book INTEGER NOT NULL, chapter INTEGER NOT NULL, block INTEGER NOT NULL, offset INTEGER NOT NULL, section TEXT NOT NULL, text TEXT NOT NULL)")
            db.execSQL("CREATE INDEX passage_book ON passage(book)")
            db.execSQL("CREATE VIRTUAL TABLE words USING fts4(content=\"passage\", text, tokenize=unicode61 \"remove_diacritics=0\")")
        }
        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) { listOf("words", "passage", "source").forEach { db.execSQL("DROP TABLE IF EXISTS $it") }; onCreate(db) }
    }

    private fun stamp(b: Book) = "$VERSION|${b.size}|${b.modified}|${if (b.paged) OcrStore(context, b).stamp else ""}"

    /** Готує всі книги бібліотеки; [want] - ті, що потрібні зараз, тож ідуть першими. */
    fun start(want: Set<Long> = emptySet()) {
        first = want; if (job?.isActive == true) return
        job = context.app.scope.launch { try { withContext(Dispatchers.IO) { run() } } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("BookIndex", "Індекс не оновлено", e) } finally { progress.value = null } }
    }

    private suspend fun run() {
        val db = helper.writableDatabase; val tried = HashSet<String>()
        while (true) {
            val books = Title.of(context.app.dao.list().filter { it.shown }).map { text(it) }
            val stored = HashMap<Long, Triple<String, String, Int>>()
            db.rawQuery("SELECT book, stamp, state, tries FROM source", null).use { c -> while (c.moveToNext()) stored[c.getLong(0)] = Triple(c.getString(1), c.getString(2), c.getInt(3)) }
            val alive = books.mapTo(HashSet()) { it.id }; stored.keys.filter { it !in alive }.forEach { id -> clear(db, id); stored -= id }
            val stamps = books.associate { it.id to stamp(it) }
            states.value = books.associate { b -> b.id to (stored[b.id]?.takeIf { it.first == stamps[b.id] }?.let { s -> State.entries.firstOrNull { it.name == s.second } } ?: State.WAITING) }
            val todo = books.filter { states.value[it.id] == State.WAITING && "${it.id}|${stamps[it.id]}" !in tried }
            val b = todo.sortedWith(compareBy({ it.id !in first }, { it.size })).firstOrNull() ?: return
            val s = stamps.getValue(b.id); tried += "${b.id}|$s"; progress.value = Progress(b.title, todo.size)
            // Книгу, на якій застосунок уже тричі закрився, більше не чіпаємо, доки файл не зміниться.
            val tries = (stored[b.id]?.takeIf { it.first == s }?.third ?: 0) + 1
            if (tries > 3) { mark(db, b.id, s, State.FAILED, tries); continue }
            mark(db, b.id, s, State.WAITING, tries)
            val state = try { fill(db, b); State.READY } catch (e: CancellationException) { throw e } catch (_: NoTextLayer) { State.SCAN } catch (e: Throwable) { Log.w("BookIndex", "Книгу не прочитано: ${b.id}", e); State.FAILED }
            mark(db, b.id, s, state, tries)
        }
    }

    private fun mark(db: SQLiteDatabase, id: Long, stamp: String, state: State, tries: Int) { db.replace("source", null, ContentValues().apply { put("book", id); put("stamp", stamp); put("state", state.name); put("tries", tries) }) }

    private fun clear(db: SQLiteDatabase, id: Long) { db.beginTransactionNonExclusive(); try {
        // Спершу слова: під час видалення FTS читає текст уривка, щоб знати, що прибрати.
        db.execSQL("DELETE FROM words WHERE docid IN (SELECT id FROM passage WHERE book = $id)"); db.execSQL("DELETE FROM passage WHERE book = $id"); db.execSQL("DELETE FROM source WHERE book = $id"); db.setTransactionSuccessful()
    } finally { db.endTransaction() } }

    private suspend fun fill(db: SQLiteDatabase, b: Book) {
        val file = context.app.library.epub(b); val all = EpubBook(file).use { book -> val out = ArrayList<io.github.goropai.chytanka.core.chat.Passage>(); for (p in Passages.of(book)) { kotlinx.coroutines.currentCoroutineContext().ensureActive(); out += p }; out }
        if (all.isEmpty()) throw NoTextLayer()
        clear(db, b.id); db.beginTransactionNonExclusive()
        try {
            val row = db.compileStatement("INSERT INTO passage(book, chapter, block, offset, section, text) VALUES(${b.id},?,?,?,?,?)"); val word = db.compileStatement("INSERT INTO words(docid, text) VALUES(?,?)")
            for (p in all) { row.bindLong(1, p.chapter.toLong()); row.bindLong(2, p.block.toLong()); row.bindLong(3, p.offset.toLong()); row.bindString(4, p.section); row.bindString(5, p.text); word.bindLong(1, row.executeInsert()); word.bindString(2, p.text); word.executeInsert() }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Найкращі уривки за словами запиту. Якщо книг кілька, одна не займає весь список. */
    suspend fun search(query: String, titles: Map<Long, String>, limit: Int): List<Found> = withContext(Dispatchers.IO) {
        val terms = Words.terms(query); if (terms.isEmpty() || titles.isEmpty()) return@withContext emptyList()
        val db = helper.readableDatabase; val scores = ArrayList<Triple<Long, Long, Double>>()
        db.rawQuery("SELECT passage.id, passage.book, matchinfo(words, 'pcnalx') FROM words JOIN passage ON passage.id = words.docid WHERE words MATCH ?", arrayOf(Words.match(terms))).use { c ->
            while (c.moveToNext()) { val book = c.getLong(1); if (book !in titles) continue
                val raw = ByteBuffer.wrap(c.getBlob(2)).order(ByteOrder.nativeOrder()).asIntBuffer(); scores += Triple(c.getLong(0), book, Rank.bm25(IntArray(raw.remaining()).also { raw.get(it) })) }
        }
        val most = if (titles.size == 1) limit else (limit / 2).coerceAtLeast(2); val per = HashMap<Long, Int>()
        scores.sortedByDescending { it.third }.asSequence().filter { s -> ((per[s.second] ?: 0) + 1).let { n -> per[s.second] = n; n <= most } }.take(limit).toList().mapNotNull { (id, book, _) ->
            db.rawQuery("SELECT chapter, block, offset, section, text FROM passage WHERE id = $id", null).use { c -> if (c.moveToNext()) Found(book, titles.getValue(book), c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3), c.getString(4)) else null }
        }
    }

    /** Увесь текст книги за порядком. */
    suspend fun all(book: Long, title: String): List<Found> = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery("SELECT chapter, block, offset, section, text FROM passage WHERE book = $book ORDER BY chapter, block, offset", null).use { c -> buildList { while (c.moveToNext()) add(Found(book, title, c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3), c.getString(4))) } }
    }

    companion object {
        /** Збільшити після змін у нарізці тексту. */
        private const val VERSION = 1
        /** Формат, з якого беремо текст: PDF і DjVu - лише коли нічого зручнішого немає. */
        fun text(t: Title): Book = t.forms.first().let { f -> f.copy(title = t.lead.title, author = t.lead.author, language = f.language ?: t.lead.language) }
    }
}
