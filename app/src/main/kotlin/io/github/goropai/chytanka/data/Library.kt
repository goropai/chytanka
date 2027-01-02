package io.github.goropai.chytanka.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.BookName
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.Place
import io.github.goropai.chytanka.core.book.Relocator
import io.github.goropai.chytanka.core.book.TitlePage
import io.github.goropai.chytanka.core.convert.Archives
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.core.convert.FolderBook
import io.github.goropai.chytanka.core.translate.GeminiEngine
import io.github.goropai.chytanka.core.translate.NameFinder
import io.github.goropai.chytanka.ocr.OcrHead
import io.github.goropai.chytanka.ocr.OcrStore
import io.github.goropai.chytanka.translate.Engines
import io.github.goropai.chytanka.djvu.DjvuExtract
import io.github.goropai.chytanka.pdf.PdfExtract
import io.github.goropai.chytanka.pdf.Pages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class Library(private val context: Context, private val dao: Books) {
    val scanning = MutableStateFlow<String?>(null)
    /** Перебіг перетворення сторінок на текст: 0..1 або null. */
    val converting = MutableStateFlow<Float?>(null)
    private val scanLock = Mutex()
    private val convertLock = Mutex()
    private val covers = File(context.filesDir, "covers").apply { mkdirs() }
    private val epubs = File(context.cacheDir, "epub").apply { mkdirs() }
    private val unpacked = File(context.cacheDir, "archives").apply { mkdirs() }
    private val archiveLock = Mutex()
    /** Розпаковані лише задля обкладинки й назви: після перегляду файлів їх прибираємо. */
    private val brief = java.util.Collections.synchronizedSet(HashSet<Long>())
    /** Вміст архівів: перелік великого суцільного архіву вимагає розпакувати його весь, тож читаємо його раз. */
    private val lists = context.getSharedPreferences("archives", Context.MODE_PRIVATE)

    /** Книги в архіві. Непрочитаний архів теж запам'ятовуємо, доки він не зміниться. */
    private suspend fun inArchive(f: File): List<Archives.Item> {
        val stamp = "${f.length()}|${f.lastModified()}"
        lists.getString(f.path, null)?.split('\n')?.let { l -> if (l[0] == stamp) return l.drop(1).mapNotNull { x -> x.split('|', limit = 3).takeIf { it.size == 3 }?.let { Archives.Item(it[2], it[0].toLong(), it[1] == "1") } } }
        val books = try { Archives.books(runInterruptible(Dispatchers.IO) { ArchiveReader.list(f) }, formats).filter { '\n' !in it.name } } catch (e: IOException) { android.util.Log.w("Library", "Архів не прочитано", e); emptyList() }
        lists.edit().putString(f.path, (listOf(stamp) + books.map { "${it.size}|${if (it.locked) 1 else 0}|${it.name}" }).joinToString("\n")).apply()
        return books
    }

    private fun place(b: Book, name: String) = File(unpacked, "${b.id}-${b.size}-${b.modified}/${Archives.fileName(name)}")

    /** Файл книги для читання. Книгу з архіву розпаковуємо в тимчасову теку; давно не відкривані звідти зникають. */
    suspend fun file(b: Book): File { if (b.archive != null) brief.remove(b.id); return unpack(b, emptyList()) }

    private suspend fun unpack(b: Book, more: List<Book>): File {
        val (path, name) = Archives.split(b.path) ?: return File(b.path); val out = place(b, name)
        archiveLock.withLock { withContext(Dispatchers.IO) {
            if (out.exists()) { out.parentFile!!.setLastModified(System.currentTimeMillis()); return@withContext }
            val all = listOf(b) + more; val mine = all.mapTo(HashSet()) { place(it, "").parentFile!!.name }
            var total = all.sumOf { it.size }
            unpacked.listFiles().orEmpty().sortedByDescending { it.lastModified() }.forEach { d -> if (d.name !in mine) { total += d.walk().filter { it.isFile }.sumOf { it.length() }; if (total > KEEP) d.deleteRecursively() } }
            if (unpacked.usableSpace < all.sumOf { it.size } + 50_000_000) throw IOException("Замало вільного місця, щоб розпакувати книгу (${b.size / 1_000_000} МБ)")
            runInterruptible { ArchiveReader.extract(File(path), all.associate { x -> Archives.split(x.path)!!.second.let { it to place(x, it) } }) }
        } }
        return out
    }

    fun hasAccess() = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun roots(): List<File> = (listOf(Environment.getExternalStorageDirectory()) +
        context.getExternalFilesDirs(null).filterNotNull().map { File(it.path.substringBefore("/Android/data")) }).distinctBy { it.absolutePath }.filter { it.isDirectory }

    suspend fun scan(force: Boolean = false) {
        if (!hasAccess() || !force && scanLock.isLocked) return
        scanLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    scanning.value = "Пошук файлів"
                    val found = ArrayList<File>(); val folders = HashMap<File, List<File>>(); val audio = HashMap<File, MutableList<File>>(); val archives = ArrayList<File>()
                    for (r in roots()) { val texts = ArrayList<File>(); r.walkTopDown().onEnter { d -> !d.name.startsWith(".") && !(d.name == "Android" && d.parentFile == r) && !File(d, ".nomedia").exists() || d == r }.forEach { f ->
                        currentCoroutineContext().ensureActive()
                        if (!f.isFile) return@forEach
                        val ext = Converters.formatOf(f.name); if (ext in formats) texts += f
                        when {
                            ext in audioFormats -> audio.getOrPut(f.parentFile!!) { ArrayList() } += f
                            ext in formats && Archives.enough(ext, f.length()) -> found += f
                            Archives.isArchive(f.name) -> archives += f
                        }
                    }; folders += FolderBook.find(r, texts, standard.mapTo(hashSetOf(r)) { File(r, it) }) }
                    // Сторінки теки-книги окремими книгами не показуємо.
                    val inside = folders.values.flatten().mapTo(HashSet()) { it.path }; found.removeAll { it.path in inside }
                    val packed = archives.flatMapIndexed { i, a -> currentCoroutineContext().ensureActive(); scanning.value = "Архіви: ${i + 1} з ${archives.size}"; inArchive(a).map { a to it } }
                    (lists.all.keys - archives.mapTo(HashSet()) { it.path }).let { old -> if (old.isNotEmpty()) lists.edit().apply { old.forEach { remove(it) } }.apply() }
                    val known = dao.list().associateBy { it.path }
                    val present = found.mapTo(HashSet()) { it.path }; packed.forEach { (a, i) -> present += Archives.join(a.path, i.name) }; folders.keys.forEach { present += it.path }
                    known.values.forEach { b -> val gone = b.path !in present && (b.isFolder || b.path in inside || !File(b.path).exists()); if (gone != b.missing) dao.missing(b.id, gone) }
                    for (f in found) {
                        val old = known[f.path]
                        if (old == null) dao.insert(Book(path = f.path, format = Converters.formatOf(f.name), size = f.length(), modified = f.lastModified(), added = System.currentTimeMillis(), title = f.name.substringBeforeLast('.')))
                        else if (old.size != f.length() || old.modified != f.lastModified()) dao.update(old.copy(size = f.length(), modified = f.lastModified(), scanned = false))
                    }
                    for ((a, i) in packed) {
                        val path = Archives.join(a.path, i.name); val old = known[path]
                        if (old == null) dao.insert(Book(path = path, format = Converters.formatOf(i.name), size = i.size, modified = a.lastModified(), added = System.currentTimeMillis(), title = i.name.substringAfterLast('/').substringBeforeLast('.')))
                        else if (old.size != i.size || old.modified != a.lastModified()) dao.update(old.copy(size = i.size, modified = a.lastModified(), scanned = false, missing = false))
                    }
                    for ((dir, parts) in folders) {
                        val old = known[dir.path]; val (size, modified) = sum(parts)
                        if (old == null) dao.insert(Book(path = dir.path, format = Book.FOLDER, size = size, modified = modified, added = System.currentTimeMillis(), title = dir.name))
                        else if (old.size != size || old.modified != modified) dao.update(old.copy(size = size, modified = modified, scanned = false, missing = false))
                    }
                    scanAudio(audio)
                    val fresh = dao.list().filter { !it.scanned && !it.missing && !it.excluded }
                    fresh.forEachIndexed { i, b -> currentCoroutineContext().ensureActive(); scanning.value = "Опис книг: ${i + 1} з ${fresh.size}"
                        if (b.archive != null && !place(b, Archives.split(b.path)!!.second).exists()) {
                            var sum = b.size; val more = fresh.drop(i + 1).filter { x -> x.archive == b.archive && (sum + x.size < BATCH).also { if (it) sum += x.size } }
                            brief += b.id; more.forEach { brief += it.id }; try { unpack(b, more) } catch (e: IOException) { android.util.Log.w("Library", "Не розпаковано", e) }
                        }
                        describe(b) }
                } finally { scanning.value = null; synchronized(brief) { brief.toList() }.forEach { id -> unpacked.listFiles { d -> d.name.startsWith("$id-") }?.forEach { it.deleteRecursively() } }; brief.clear() }
            }
        }
    }

    private val standard = listOf("Download", "Downloads", "Documents", "Books", "Music", "Pictures", "DCIM", "Movies", "Podcasts", "Audiobooks", "Recordings", "Android")
    private fun sum(parts: List<File>) = parts.sumOf { it.length() } to (parts.maxOfOrNull { it.lastModified() } ?: 0)
    private fun parts(dir: File) = FolderBook.find(dir.parentFile!!, dir.walkTopDown().onEnter { !it.name.startsWith(".") }.filter { it.isFile }.toList(), setOf(dir.parentFile!!))[dir] ?: throw IOException("У теці немає сторінок книги: ${dir.path}")

    private suspend fun describe(b: Book) {
        val cover = File(covers, "${b.id}.jpg")
        runCatching {
            val f = unpack(b, emptyList())
            if (b.paged) {
                pageCover(f, cover)
                val n = runCatching { pdfName(b) }.getOrElse { if (it is CancellationException) throw it; TitlePage.parse(f.nameWithoutExtension) }
                dao.meta(b.id, n.title, n.authors.joinToString(", "), null, null, b.language, null, coverOf(b.id))
            } else if (b.isFolder) {
                // Сотні сторінок збираємо лише під час відкриття, а не під час перегляду файлів.
                val n = TitlePage.parse(f.name); dao.meta(b.id, n.title, n.authors.joinToString(", "), null, null, FolderBook.language(parts(f)), null, coverOf(b.id))
            } else if (b.format in setOf("txt", "html", "htm", "md", "docx", "rtf") && f.length() > 3_000_000) dao.meta(b.id, b.title, "", null, null, null, null, coverOf(b.id))
            else EpubBook(epubOf(b)).use { e ->
                e.coverPath?.let { e.bytes(it) }?.let { saveCover(it, cover) }
                val m = e.metadata
                // Коли назви в книзі немає, перетворювач ставить туди ім'я файлу; тоді розбираємо його самі.
                val named = TitlePage.parse(f.nameWithoutExtension)
                val title = m.title.takeIf { t -> t.length > 1 && t.lowercase() !in setOf("unknown", "book title", "untitled", "title") && t != f.nameWithoutExtension } ?: named.title
                dao.meta(b.id, title, m.authors.filter { it.lowercase() !in setOf("unknown", "python-docx") }.ifEmpty { named.authors }.joinToString(", "), m.series, m.seriesIndex, m.language, m.description, coverOf(b.id))
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; dao.meta(b.id, b.title, b.author, b.series, b.seriesIndex, b.language, b.description, chosen(b.id).firstOrNull()?.path) }
    }

    /** Обкладинка, яку вибрав користувач, лежить окремо: перегляд файлів її не змінює. Ім'я щоразу нове, щоб список не показував стару з кешу. */
    private fun chosen(id: Long) = covers.listFiles { f -> f.name.startsWith("u$id-") }.orEmpty().sortedByDescending { it.name }
    private fun coverOf(id: Long) = (chosen(id).firstOrNull() ?: File(covers, "$id.jpg").takeIf { it.exists() })?.path
    fun hasChosenCover(id: Long) = chosen(id).isNotEmpty()

    /** Ставить вибрану обкладинку; null - повернути ту, що в самій книзі. */
    suspend fun setCover(id: Long, data: ByteArray?) = withContext(Dispatchers.IO) {
        val old = chosen(id)
        if (data != null) { val f = File(covers, "u$id-${System.currentTimeMillis()}.jpg"); saveCover(data, f); if (!f.exists()) throw IOException("Не вдалося прочитати зображення") }
        old.forEach { it.delete() }; dao.cover(id, coverOf(id))
    }

    /** Назва й автори PDF чи DjVu: з розпізнаного тексту, текстового шару або обкладинки, а якщо їх там немає - з імені файлу. */
    private suspend fun pdfName(b: Book): BookName {
        val f = unpack(b, emptyList()); val head = pdfHead(b); val store = OcrStore(context, b)
        val scans = if (store.stamp != null) store.head(8) else emptyMap()
        var pages = head.pages.mapIndexed { n, p -> scans[n] ?: p }
        val bare = pages.take(4).indices.filter { n -> pages[n].lines.sumOf { l -> l.text.count(Char::isLetter) } < 4 }
        val file = f.nameWithoutExtension; val first = TitlePage.find(pages, head.title, head.author, file)
        if (first.fromBook && first.authors.isNotEmpty() || bare.isEmpty()) return first
        val read = runCatching { OcrHead.read(context, f, bare) }.getOrElse { if (it is CancellationException) throw it; emptyMap() }; if (read.isEmpty()) return first
        pages = pages.mapIndexed { n, p -> read[n] ?: p }
        return TitlePage.find(pages, head.title, head.author, file)
    }

    private suspend fun pdfHead(b: Book) = unpack(b, emptyList()).let { f -> convertLock.withLock { runInterruptible(Dispatchers.IO) {
        if (b.format != "pdf") return@runInterruptible DjvuExtract.head(f)
        PDFBoxResourceLoader.init(context); val tmp = File(context.cacheDir, "pdf").apply { mkdirs() }
        try { PdfExtract.head(f, tmp) } finally { tmp.listFiles()?.forEach { it.delete() } }
    } } }

    /** Усі формати книги [id], від найзручнішого. */
    suspend fun forms(id: Long): List<Book> = withContext(Dispatchers.Default) { val l = dao.list(); l.firstOrNull { it.id == id }?.let { b -> Title.of(l.filter { it.id == id || it.shown }).first { t -> t.forms.any { it.id == b.id } }.forms }.orEmpty() }

    /** Частка книги, з якої відкрити її після перемикання формату; забирає той екран, що відкриває. */
    val shares = java.util.concurrent.ConcurrentHashMap<Long, Float>()
    /** Перемикання з [from] на [to]: якщо в іншому форматі вже те саме місце, лишаємо його точним. */
    suspend fun carry(from: Long, to: Long) {
        val a = dao.get(from)?.progress ?: return; val b = dao.get(to)?.progress ?: return
        if (kotlin.math.abs(a - b) > .01f) shares[to] = a
    }

    /** Після розпізнавання в книзі з'явився текст титулу. */
    suspend fun refresh(id: Long) { dao.get(id)?.takeIf { !it.named }?.let { withContext(Dispatchers.IO) { describe(it) } } }

    /** Знову визначає назву за самою книгою, забувши вказану вручну. */
    suspend fun rename(id: Long) { val b = dao.get(id) ?: return; dao.name(id, b.title, b.author, false); withContext(Dispatchers.IO) { describe(b.copy(named = false)) } }

    /** Питає модель: їй надсилаємо текст перших сторінок, а якщо тексту немає - знімок обкладинки. */
    suspend fun askName(id: Long, spec: String): BookName = withContext(Dispatchers.IO) {
        val b = dao.get(id) ?: throw IOException("Книгу не знайдено"); val f = file(b); val engine = Engines.forSpec(context, spec, "low") ?: throw IOException("Не додано ключ API")
        val text = if (b.paged) { val scans = OcrStore(context, b).let { if (it.stamp != null) it.head(8) else emptyMap() }
            pdfHead(b).pages.mapIndexed { n, p -> (scans[n] ?: p).lines.joinToString("\n") { it.text } }.joinToString("\n\n")
        } else EpubBook(epub(b)).use { e -> (0 until minOf(6, e.spine.size)).joinToString("\n\n") { n -> runCatching { org.jsoup.Jsoup.parse(e.bytes(e.spine[n].path)!!.decodeToString()).body().wholeText() }.getOrDefault("").take(2500) } }
        val request = NameFinder.request(f.nameWithoutExtension, text, b.title, b.author)
        val reply = if (text.count(Char::isLetter) < 40 && b.paged && engine is GeminiEngine) engine.look(NameFinder.system, request, OcrHead.cover(f), NameFinder.schema) else engine.complete(NameFinder.system, request, NameFinder.schema)
        NameFinder.parse(reply.json)
    }

    private fun saveCover(data: ByteArray, to: File) {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth <= 0) return
        var s = 1; while (o.outWidth / (s * 2) >= 360) s *= 2
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return
        to.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }; bmp.recycle()
    }

    private fun pageCover(f: File, to: File) = Pages.open(f).use { p ->
        val bmp = p.render(0) { w, h -> 400 to (400f * h / w).toInt().coerceIn(1, 1200) }
        to.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }; bmp.recycle()
    }

    private val audioBookDir = Regex("audio ?-?_?books?|аудіо ?-?книг|аудио ?-?книг")
    private fun spoken(f: File): Boolean {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(f.path); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE).orEmpty().lowercase().let { g -> listOf("audiobook", "audio book", "speech", "spoken", "аудіокниг", "аудиокниг").any { it in g } } } catch (_: Exception) { false } finally { runCatching { r.release() } }
    }

    private suspend fun scanAudio(folders: Map<File, List<File>>) {
        val known = dao.audioList().associateBy { it.path }
        // Музику від аудіокниг відрізняємо за форматом m4b, назвою теки або жанром; решту теки показуємо лише на прохання.
        val all = context.app.prefs.now.allAudio
        val books = folders.filter { (d, l) ->
            val parts = d.path.lowercase().split('/')
            parts.none { it in setOf("ringtones", "notifications", "alarms", "recordings", "call", "callrecordings", "whatsapp", "telegram") } &&
                (l.any { it.extension.lowercase() == "m4b" } || parts.any { p -> audioBookDir.containsMatchIn(p) } || all && l.sumOf { it.length() } > 15_000_000 || spoken(l.first()))
        }
        known.values.forEach { a -> if (books.keys.none { it.path == a.path } != a.missing) dao.update(a.copy(missing = !a.missing)) }
        var n = 0
        for ((dir, files) in books) {
            scanning.value = "Аудіокниги: ${++n} з ${books.size}"
            if (known[dir.path]?.tracks == files.size) continue
            var title: String? = null; var author: String? = null; var art: ByteArray? = null; var duration = 0L
            val sorted = tracks(dir)
            sorted.forEachIndexed { i, f ->
                val r = MediaMetadataRetriever()
                runCatching {
                    r.setDataSource(f.path)
                    duration += r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                    if (i == 0) { title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM); author = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST); art = r.embeddedPicture }
                }
                runCatching { r.release() }
            }
            val cover = File(covers, "a${dir.path.hashCode().toUInt()}.jpg")
            (art ?: dir.listFiles()?.firstOrNull { it.extension.lowercase() in setOf("jpg", "jpeg", "png") }?.readBytes())?.let { runCatching { saveCover(it, cover) } }
            val clean = title?.trim()?.takeIf { it.length > 1 && !it.contains('\uFFFD') && it.none { c -> c in 'À'..'ÿ' } } ?: dir.name
            val a = AudioBook(path = dir.path, title = clean, author = author?.takeIf { s -> s.none { it in 'À'..'ÿ' || it == '\uFFFD' } }.orEmpty(), cover = cover.takeIf { it.exists() }?.path, tracks = files.size, duration = duration)
            val old = known[dir.path]
            if (old == null) dao.insert(a) else dao.update(old.copy(tracks = a.tracks, duration = a.duration, cover = a.cover, missing = false))
        }
    }

    /** EPUB для читання: оригінал або результат перетворення з кешу. */
    suspend fun epub(b: Book): File { brief.remove(b.id); return epubOf(b) }

    private suspend fun epubOf(b: Book): File {
        val f = unpack(b, emptyList())
        if (!f.exists()) throw IOException("Файл не знайдено: ${b.path}")
        if (b.format == "epub") return f
        val ocr = if (b.paged) OcrStore(context, b).stamp else null
        val parts = if (b.isFolder) withContext(Dispatchers.IO) { parts(f) } else emptyList()
        val (size, modified) = if (b.isFolder) sum(parts) else if (b.archive != null) b.size to b.modified else f.length() to f.lastModified()
        val out = File(epubs, "${b.id}-$size-$modified-v${if (b.isFolder) FOLDERS else CONVERTER}${ocr?.let { "-o$it" }.orEmpty()}.epub")
        // Готова книга відкривається одразу, навіть якщо саме перетворюється інша.
        if (out.exists()) { out.setLastModified(System.currentTimeMillis()); return out }
        return convertLock.withLock {
            if (!out.exists()) {
                runInterruptible(Dispatchers.IO) { if (b.paged) pdf(f, out, b) else { val part = File(out.path + ".part"); try { if (b.isFolder) folder(f, parts, part, b) else Converters.toEpub(f, part); part.renameTo(out) } finally { part.delete() } } }
                val old = epubs.listFiles()?.filter { it.name.startsWith("${b.id}-") && it != out }.orEmpty()
                old.maxByOrNull { it.lastModified() }?.let { relocate(b.id, it, out) }
                old.forEach { it.delete() }
            } else out.setLastModified(System.currentTimeMillis())
            out
        }
    }

    /** Після нового перетворення місце читання, закладки й цитати лишаються на тому самому тексті. */
    private suspend fun relocate(id: Long, old: File, new: File) = withContext(Dispatchers.IO) { try {
        EpubBook(old).use { a -> EpubBook(new).use { n ->
            val r = Relocator(a, n)
            dao.get(id)?.let { b -> if (b.chapter + b.block + b.offset > 0) r.move(Place(b.chapter, b.block, b.offset))?.let { dao.place(id, it.chapter, it.block, it.offset) } }
            dao.bookmarks(id).first().forEach { m -> r.move(Place(m.chapter, m.block, m.offset))?.let { dao.update(m.copy(chapter = it.chapter, block = it.block, offset = it.offset)) } }
            dao.quotes(id).first().forEach { q -> r.move(Place(q.chapter, q.startBlock, q.startOffset), Place(q.chapter, q.endBlock, q.endOffset))?.let { (s, e) -> if (s.chapter == e.chapter) dao.update(q.copy(chapter = s.chapter, startBlock = s.block, startOffset = s.offset, endBlock = e.block, endOffset = e.offset)) } }
        } }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w("Library", "Місця не перенесено", e) } }

    /** Номери сторінок без текстового шару та кількість усіх сторінок. */
    suspend fun textless(b: Book): Pair<List<Int>, Int> = file(b).let { f -> convertLock.withLock { runInterruptible(Dispatchers.IO) {
        PDFBoxResourceLoader.init(context); val tmp = File(context.cacheDir, "pdf").apply { mkdirs() }
        try { if (b.format == "pdf") PdfExtract.textless(f, tmp, ::converted) else DjvuExtract.textless(f, ::converted) }
        finally { converting.value = null; tmp.listFiles()?.forEach { it.delete() } }
    } } }

    private fun folder(f: File, parts: List<File>, out: File, b: Book) = try {
        FolderBook.convert(f, parts, b.title, b.author.split(", ").filter { it.isNotBlank() }, out) { n, total -> if (Thread.interrupted()) throw InterruptedException(); converting.value = n.toFloat() / total }
    } finally { converting.value = null }

    private fun converted(n: Int, total: Int) { if (Thread.interrupted()) throw InterruptedException(); converting.value = n.toFloat() / total }

    private fun pdf(f: File, out: File, b: Book) {
        PDFBoxResourceLoader.init(context)
        val tmp = File(context.cacheDir, "pdf").apply { mkdirs() }; val part = File(out.path + ".part")
        val scans = OcrStore(context, b).let { if (it.stamp != null) it.pages() else emptyMap() }; val name = b.title to b.author.split(", ").filter { it.isNotBlank() }
        try {
            if (b.format != "pdf") DjvuExtract.toEpub(f, part, scans, name, ::converted) else PdfExtract.toEpub(f, part, tmp, { img ->
                runCatching {
                    val o = ByteArrayOutputStream()
                    val scale = maxOf(1, maxOf(img.width, img.height) / 1600)
                    val bmp = img.getImage(null, scale)
                    if (img.suffix == "jpg") bmp.compress(Bitmap.CompressFormat.JPEG, 88, o) else bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                    bmp.recycle(); o.toByteArray()
                }.getOrNull()
            }, scans, name, ::converted)
            part.renameTo(out)
        } finally { converting.value = null; part.delete(); tmp.listFiles()?.forEach { it.delete() } }
    }

    suspend fun add(file: File): Book? {
        dao.byPath(file.path) ?: dao.insert(Book(path = file.path, format = Converters.formatOf(file.name), size = file.length(), modified = file.lastModified(), added = System.currentTimeMillis(), title = file.name.substringBeforeLast('.')))
        dao.byPath(file.path)?.let { if (!it.scanned) withContext(Dispatchers.IO) { describe(it) } }
        return dao.byPath(file.path)
    }

    companion object {
        /** Збільшити після змін у перетворенні книг, щоб раніше перетворені було оновлено. */
        private const val CONVERTER = 5; private const val FOLDERS = 2
        /** Скільки розпакованих книг тримати в кеші та скільки розпаковувати разом під час перегляду файлів. */
        private const val KEEP = 600_000_000L; private const val BATCH = 200_000_000L
        val formats = Converters.textFormats + Converters.pagedFormats
        val audioFormats = setOf("mp3", "m4a", "m4b", "ogg", "opus", "flac", "aac", "wav")

        /** Природний порядок: «2» перед «10». */
        val natural = Comparator<String> { a, b ->
            val re = Regex("\\d+|\\D+"); val x = re.findAll(a.lowercase()).map { it.value }.toList(); val y = re.findAll(b.lowercase()).map { it.value }.toList()
            for (i in 0 until minOf(x.size, y.size)) {
                val m = x[i].toBigIntegerOrNull(); val n = y[i].toBigIntegerOrNull()
                val c = if (m != null && n != null) m.compareTo(n) else x[i].compareTo(y[i])
                if (c != 0) return@Comparator c
            }
            x.size - y.size
        }
        fun tracks(dir: File): List<File> = dir.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in audioFormats }.sortedWith { a, b -> natural.compare(a.name, b.name) }
    }
}
