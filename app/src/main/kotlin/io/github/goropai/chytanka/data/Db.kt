package io.github.goropai.chytanka.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(indices = [Index("path", unique = true)])
data class Book(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val path: String, val format: String, val size: Long, val modified: Long, val added: Long,
    val title: String, val author: String = "", val series: String? = null, val seriesIndex: String? = null,
    val language: String? = null, val description: String? = null, val cover: String? = null,
    val opened: Long = 0, val progress: Float = 0f, val chapter: Int = 0, val block: Int = 0, val offset: Int = 0,
    val favorite: Boolean = false, val toRead: Boolean = false, val haveRead: Boolean = false,
    val missing: Boolean = false, val trashed: Boolean = false, val scanned: Boolean = false,
    /** Для PDF і DjVu: сторінка оригіналу та чи відкрито книгу в режимі тексту. */
    val page: Int = 0, val textMode: Boolean = false,
    /** Назву й авторів вказав користувач: перегляд файлів їх більше не змінює. */
    @ColumnInfo(defaultValue = "0") val named: Boolean = false,
    /** Користувач виключив документ із бібліотеки: файл лишається на телефоні, але його ніде не видно й ШІ в ньому не шукає. */
    @ColumnInfo(defaultValue = "0") val excluded: Boolean = false,
) {
    /** Чи є книга в бібліотеці. */
    val shown get() = !trashed && !missing && !excluded
    /** Дочитано до кінця або позначено вручну: у багатьох книгах після тексту йдуть примітки, які не гортають. toRead лишився від давнього розділу. */
    val finished get() = haveRead || progress >= .995f
    /** Книга з багатьох файлів в одній теці: [path] вказує на теку. */
    val isFolder get() = format == FOLDER
    val kind get() = if (isFolder) "ТЕКА" else if (format == "djv") "DJVU" else format.uppercase()
    /** Сталі сторінки: PDF або DjVu. */
    val paged get() = format in io.github.goropai.chytanka.core.convert.Converters.pagedFormats
    /** Архів, у якому лежить книга; null - звичайний файл. */
    val archive: String? get() = io.github.goropai.chytanka.core.convert.Archives.split(path)?.first
    /** Тека книги; для книги в архіві - тека самого архіву. */
    val folder: String get() = (archive ?: path).substringBeforeLast('/', "")
    val shownPath get() = archive?.let { it + " › " + path.substring(it.length + 2) } ?: path
    val stage get() = when { finished -> Stage.DONE; progress > 0 -> Stage.READING; else -> Stage.WANT }
    companion object { const val FOLDER = "folder" }
}

/**
 * Книга у списку: один запис на всі [forms] - формати тієї самої книги, від найзручнішого.
 * [lead] - формат, який читали останнім; його місце читання й показуємо, решта відомостей спільна.
 */
class Title(val forms: List<Book>) {
    val lead: Book = (forms.filter { it.opened > 0 }.maxByOrNull { it.opened } ?: forms.first()).let { l ->
        if (forms.size == 1) l else {
            val name = forms.firstOrNull { it.named } ?: forms.first()
            l.copy(
                title = name.title, author = name.author.ifEmpty { forms.firstOrNull { it.author.isNotEmpty() }?.author.orEmpty() }, named = name.named,
                cover = forms.mapNotNull { it.cover }.let { c -> c.firstOrNull { it.substringAfterLast('/').startsWith("u") } ?: c.firstOrNull() },
                series = forms.firstNotNullOfOrNull { it.series }, seriesIndex = forms.firstNotNullOfOrNull { it.seriesIndex }, language = l.language ?: forms.firstNotNullOfOrNull { it.language }, description = forms.firstNotNullOfOrNull { it.description },
                favorite = forms.any { it.favorite }, haveRead = forms.any { it.haveRead }, added = forms.minOf { it.added },
            )
        }
    }
    val kinds get() = forms.map { it.kind }.distinct()
    companion object { fun of(books: List<Book>) = io.github.goropai.chytanka.core.convert.Editions.group(books, { if (it.isFolder) it.path + "/" else it.path }, { it.format }).map { Title(it) } }
}

/** Частини «Вибраного»; визначаються самі за місцем читання. */
enum class Stage(val title: String) { WANT("Хочу прочитати"), READING("Читаю"), DONE("Прочитано") }

@Entity(foreignKeys = [ForeignKey(Book::class, ["id"], ["bookId"], ForeignKey.CASCADE)], indices = [Index("bookId")])
data class Bookmark(@PrimaryKey(autoGenerate = true) val id: Long = 0, val bookId: Long, val chapter: Int, val block: Int, val offset: Int, val text: String, val created: Long)

@Entity(foreignKeys = [ForeignKey(Book::class, ["id"], ["bookId"], ForeignKey.CASCADE)], indices = [Index("bookId")])
data class Quote(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val bookId: Long, val chapter: Int,
    val startBlock: Int, val startOffset: Int, val endBlock: Int, val endOffset: Int,
    val text: String, val color: Int = 0, val note: String = "", val created: Long,
)

@Entity data class Shelf(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String)

@Entity(
    primaryKeys = ["shelfId", "bookId"], indices = [Index("bookId")],
    foreignKeys = [ForeignKey(Shelf::class, ["id"], ["shelfId"], ForeignKey.CASCADE), ForeignKey(Book::class, ["id"], ["bookId"], ForeignKey.CASCADE)],
)
data class ShelfBook(val shelfId: Long, val bookId: Long)

/** Аудіокнига - тека з доріжками (або один великий файл). */
@Entity(indices = [Index("path", unique = true)])
data class AudioBook(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val path: String, val title: String, val author: String = "", val cover: String? = null,
    val tracks: Int, val duration: Long = 0, val track: Int = 0, val position: Long = 0, val speed: Float = 1f, val played: Long = 0, val finished: Boolean = false, val missing: Boolean = false,
)

/** ASK - рушій недоступний, користувач має вибрати, як продовжити; WAITING - вибрано чекати, доки відновиться квота. */
enum class JobState { QUEUED, RUNNING, PAUSED, FAILED, DONE, ASK, WAITING }

/** Незбережений переклад: файли лежать у тимчасовій теці, доки користувач не збереже або не відхилить їх. */
@Entity
data class Translation(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val bookId: Long, val bookPath: String, val title: String, val source: String?, val target: String,
    val review: Boolean, val offlineOnly: Boolean, val improve: Boolean = false, val state: JobState = JobState.QUEUED, val done: Int = 0, val total: Int = 0, val offlineUnits: Int = 0,
    val engine: String? = null, val message: String? = null, val inputTokens: Long = 0, val outputTokens: Long = 0, val created: Long,
    /** Рушій цієї книги: «geminiFree/gemini-helium». Сам не змінюється, доки користувач не вибере інший. */
    val llm: String? = null,
    /** Коли відновиться квота. Після вибору «чекати» зберігається, тож наступного дня книга чекатиме вже без запитання. */
    val resumeAt: Long? = null,
)

/** Розмова про книги. [scope]: «all», «shelf:3» або «book:12». */
@Entity data class Chat(@PrimaryKey(autoGenerate = true) val id: Long = 0, val title: String, val scope: String, val updated: Long)

/** [sources] - перелік Found у JSON, [basis] - на чому ґрунтується відповідь, [cost] - вартість у доларах за цінами моделі. */
@Entity(foreignKeys = [ForeignKey(Chat::class, ["id"], ["chatId"], ForeignKey.CASCADE)], indices = [Index("chatId")])
data class Message(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val chatId: Long, val mine: Boolean, val text: String, val sources: String = "[]", val basis: String = "",
    val engine: String? = null, val note: String? = null, val input: Long = 0, val output: Long = 0, val cost: Double = 0.0, val created: Long,
    /** Готовий запит до всього тексту: «book:12», «chapter:12:3» або «recap:12:5:40». */
    val preset: String? = null,
)

@Dao
interface Books {
    @Query("SELECT * FROM Book") fun all(): Flow<List<Book>>
    @Query("SELECT * FROM Book") suspend fun list(): List<Book>
    @Query("SELECT * FROM Book WHERE id = :id") suspend fun get(id: Long): Book?
    @Query("SELECT * FROM Book WHERE id = :id") fun watch(id: Long): Flow<Book?>
    @Query("SELECT * FROM Book WHERE path = :path") suspend fun byPath(path: String): Book?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(b: Book): Long
    @Update suspend fun update(b: Book)
    @Query("UPDATE Book SET missing = :missing WHERE id = :id") suspend fun missing(id: Long, missing: Boolean)
    @Query("UPDATE Book SET title=CASE WHEN named THEN title ELSE :title END, author=CASE WHEN named THEN author ELSE :author END, series=:series, seriesIndex=:index, language=:lang, description=:description, cover=:cover, scanned=1 WHERE id=:id")
    suspend fun meta(id: Long, title: String, author: String, series: String?, index: String?, lang: String?, description: String?, cover: String?)
    @Query("UPDATE Book SET cover=:cover WHERE id=:id") suspend fun cover(id: Long, cover: String?)
    @Query("UPDATE Book SET title=:title, author=:author, named=:named WHERE id=:id") suspend fun name(id: Long, title: String, author: String, named: Boolean)
    @Query("UPDATE Book SET chapter=:chapter, block=:block, offset=:offset, progress=:progress, opened=:time WHERE id=:id")
    suspend fun position(id: Long, chapter: Int, block: Int, offset: Int, progress: Float, time: Long)
    @Query("UPDATE Book SET page=:page, progress=:progress, opened=:time WHERE id=:id") suspend fun page(id: Long, page: Int, progress: Float, time: Long)
    @Query("UPDATE Book SET textMode=:on WHERE id=:id") suspend fun textMode(id: Long, on: Boolean)
    @Query("UPDATE Book SET opened=:time WHERE id=:id") suspend fun opened(id: Long, time: Long)
    @Query("DELETE FROM Book WHERE id = :id") suspend fun delete(id: Long)

    @Query("SELECT * FROM Bookmark WHERE bookId=:id ORDER BY chapter, block, offset") fun bookmarks(id: Long): Flow<List<Bookmark>>
    @Insert suspend fun insert(b: Bookmark)
    @Delete suspend fun delete(b: Bookmark)
    @Update suspend fun update(b: Bookmark)
    @Query("UPDATE Book SET chapter=:chapter, block=:block, offset=:offset WHERE id=:id") suspend fun place(id: Long, chapter: Int, block: Int, offset: Int)
    @Query("SELECT * FROM Quote WHERE bookId=:id ORDER BY chapter, startBlock, startOffset") fun quotes(id: Long): Flow<List<Quote>>
    @Query("SELECT * FROM Quote ORDER BY created DESC") fun allQuotes(): Flow<List<Quote>>
    @Insert suspend fun insert(q: Quote): Long
    @Update suspend fun update(q: Quote)
    @Delete suspend fun delete(q: Quote)

    @Query("SELECT * FROM Shelf ORDER BY name") fun shelves(): Flow<List<Shelf>>
    @Query("SELECT * FROM ShelfBook") fun shelfBooks(): Flow<List<ShelfBook>>
    @Insert suspend fun insert(s: Shelf): Long
    @Delete suspend fun delete(s: Shelf)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(s: ShelfBook)
    @Delete suspend fun delete(s: ShelfBook)

    @Query("SELECT * FROM AudioBook WHERE missing = 0 ORDER BY played DESC, title") fun audio(): Flow<List<AudioBook>>
    @Query("SELECT * FROM AudioBook") suspend fun audioList(): List<AudioBook>
    @Query("SELECT * FROM AudioBook WHERE id=:id") fun watchAudio(id: Long): Flow<AudioBook?>
    @Query("SELECT * FROM AudioBook WHERE id=:id") suspend fun getAudio(id: Long): AudioBook?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(a: AudioBook): Long
    @Update suspend fun update(a: AudioBook)
    @Query("UPDATE AudioBook SET track=:track, position=:pos, played=:time, finished=:finished WHERE id=:id") suspend fun audioPosition(id: Long, track: Int, pos: Long, time: Long, finished: Boolean)
    @Query("UPDATE AudioBook SET speed=:speed WHERE id=:id") suspend fun audioSpeed(id: Long, speed: Float)

    @Query("SELECT * FROM Translation ORDER BY created DESC") fun translations(): Flow<List<Translation>>
    @Query("SELECT * FROM Translation WHERE id=:id") suspend fun translation(id: Long): Translation?
    @Query("SELECT * FROM Translation WHERE state IN ('QUEUED','RUNNING') OR (state = 'WAITING' AND resumeAt <= :now) ORDER BY created LIMIT 1") suspend fun nextJob(now: Long = System.currentTimeMillis()): Translation?
    @Query("SELECT MIN(resumeAt) FROM Translation WHERE state = 'WAITING'") suspend fun nextWake(): Long?
    @Query("UPDATE Translation SET state=:state, message=:message, resumeAt=:resumeAt WHERE id=:id") suspend fun stopped(id: Long, state: JobState, message: String?, resumeAt: Long?)
    @Insert suspend fun insert(t: Translation): Long
    @Update suspend fun update(t: Translation)
    @Query("UPDATE Translation SET state=:state, message=:message WHERE id=:id") suspend fun state(id: Long, state: JobState, message: String?)
    @Query("UPDATE Translation SET done=:done, total=:total, offlineUnits=:offline, engine=:engine, message=:message, inputTokens=inputTokens+:input, outputTokens=outputTokens+:output WHERE id=:id")
    suspend fun progress(id: Long, done: Int, total: Int, offline: Int, engine: String?, message: String?, input: Long, output: Long)
    @Query("DELETE FROM Translation WHERE id=:id") suspend fun deleteTranslation(id: Long)

    @Query("SELECT * FROM Chat ORDER BY updated DESC") fun chats(): Flow<List<Chat>>
    @Query("SELECT * FROM Chat WHERE id=:id") suspend fun chat(id: Long): Chat?
    @Query("SELECT * FROM Message WHERE chatId=:id ORDER BY id") fun messages(id: Long): Flow<List<Message>>
    @Insert suspend fun insert(c: Chat): Long
    @Insert suspend fun insert(m: Message): Long
    @Query("SELECT * FROM Message WHERE preset=:preset AND mine=0 ORDER BY id DESC LIMIT 1") suspend fun ready(preset: String): Message?
    @Query("UPDATE Chat SET updated=:time WHERE id=:id") suspend fun touch(id: Long, time: Long)
    @Query("UPDATE Chat SET scope=:scope WHERE id=:id") suspend fun scope(id: Long, scope: String)
    @Query("UPDATE Chat SET title=:title WHERE id=:id") suspend fun renameChat(id: Long, title: String)
    @Query("SELECT * FROM Message") suspend fun allMessages(): List<Message>
    @Query("DELETE FROM Chat WHERE id=:id") suspend fun deleteChat(id: Long)
}

@Database(entities = [Book::class, Bookmark::class, Quote::class, Shelf::class, ShelfBook::class, AudioBook::class, Translation::class, Chat::class, Message::class], version = 7, exportSchema = false)
abstract class Db : RoomDatabase() {
    abstract fun books(): Books
    companion object { fun open(c: Context) = Room.databaseBuilder(c, Db::class.java, "library.db").addMigrations(object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE Translation ADD COLUMN llm TEXT"); db.execSQL("ALTER TABLE Translation ADD COLUMN resumeAt INTEGER") }
    }, object : Migration(2, 3) {
        // «Хочу прочитати» і «Прочитано» стали частинами «Вибраного»: книги з них не мають зникнути.
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("UPDATE Book SET favorite = 1, toRead = 0 WHERE toRead = 1 OR haveRead = 1") }
    }, object : Migration(3, 4) {
        // Назвою PDF раніше ставало ім'я файлу: такі книги переглядаємо ще раз.
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE Book ADD COLUMN named INTEGER NOT NULL DEFAULT 0"); db.execSQL("UPDATE Book SET scanned = 0 WHERE format = 'pdf'") }
    }, object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `Chat` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `scope` TEXT NOT NULL, `updated` INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `Message` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `chatId` INTEGER NOT NULL, `mine` INTEGER NOT NULL, `text` TEXT NOT NULL, `sources` TEXT NOT NULL, `basis` TEXT NOT NULL, `engine` TEXT, `note` TEXT, `input` INTEGER NOT NULL, `output` INTEGER NOT NULL, `cost` REAL NOT NULL, `created` INTEGER NOT NULL, FOREIGN KEY(`chatId`) REFERENCES `Chat`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_Message_chatId` ON `Message` (`chatId`)")
        }
    }, object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE Book ADD COLUMN excluded INTEGER NOT NULL DEFAULT 0") }
    }, object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE Message ADD COLUMN preset TEXT") }
    }).build() }
}
