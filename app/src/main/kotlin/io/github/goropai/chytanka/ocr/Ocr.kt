package io.github.goropai.chytanka.ocr

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import com.googlecode.tesseract.android.TessBaseAPI
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_WORD
import io.github.goropai.chytanka.App
import io.github.goropai.chytanka.MainActivity
import io.github.goropai.chytanka.R
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.convert.*
import io.github.goropai.chytanka.core.translate.*
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.translate.Engines
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/** Мовні дані Tesseract. Завантажуються один раз із зафіксованої версії й звіряються з її контрольною сумою. */
object TessData {
    private class Data(val name: String, val size: Long, val sha: String)
    private const val BASE = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/62367fe704461011109aafb29855b0ebb74b6f3d"
    private val files = mapOf(
        "uk" to Data("ukr", 10859081, "be88f63252a3d9e81cdac161e11e4e8498129cfa"), "en" to Data("eng", 15400601, "176dc3220de7db34d3b3aecbfa42043a6038348b"),
        "pl" to Data("pol", 11978867, "6c149bd1f9bc6da3948ebc81be1a0d9de0a597f4"), "de" to Data("deu", 8628461, "6dd654880db617f3edfa00bc2ed9c9e3107b8fd0"),
        "fr" to Data("fra", 3972885, "f73e7dec0669dbac6443d8f83054b8b2a3146729"), "es" to Data("spa", 13570187, "18ceb5679049d25f9e5486a1571359829530e7e0"),
        "it" to Data("ita", 8863635, "8a09dcab553d22307b8110af0848ed71e5560cc8"), "cs" to Data("ces", 10918912, "d762752614325b5b60733804b70b8281ab9c8543"),
        "ru" to Data("rus", 15301764, "702e3c43c863cf3325002c9d2cc38045e01314a9"),
    )

    fun dir(c: Context) = File(c.filesDir, "tessdata")
    private fun file(c: Context, l: String) = File(dir(c), files.getValue(l).name + ".traineddata")
    /** Скільки мегабайтів ще треба завантажити. */
    fun missingMb(c: Context, languages: List<String>) = languages.filter { !file(c, it).exists() }.sumOf { files.getValue(it).size }.let { (it + 999_999) / 1_000_000 }

    private val lock = Mutex()
    suspend fun prepare(c: Context, languages: List<String>): String = lock.withLock { withContext(Dispatchers.IO) {
        dir(c).mkdirs()
        for (l in languages) {
            val f = file(c, l); val d = files.getValue(l); if (f.exists()) continue
            val part = File(f.path + ".part")
            try {
                val sum = MessageDigest.getInstance("SHA-1").apply { update("blob ${d.size}\u0000".toByteArray()) }
                GeminiEngine.client.newCall(Request.Builder().url("$BASE/${d.name}.traineddata").build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    part.outputStream().use { o -> val i = r.body.byteStream(); val b = ByteArray(1 shl 16); while (true) { ensureActive(); val n = i.read(b); if (n < 0) break; o.write(b, 0, n); sum.update(b, 0, n) } }
                }
                if (sum.digest().joinToString("") { "%02x".format(it) } != d.sha) throw IOException("файл пошкоджено")
                if (!part.renameTo(f)) throw IOException("немає місця")
            } catch (e: CancellationException) { throw e } catch (e: IOException) { throw IOException("Не вдалося завантажити дані мови (${e.message}). Перевірте інтернет і продовжте.") } finally { part.delete() }
        }
        languages.joinToString("+") { files.getValue(it).name }
    } }
}

/** Файли розпізнаної книги: завдання, готові сторінки й вирізані зображення. Кожна сторінка зберігається одразу, тож зупинка нічого не втрачає. */
class OcrStore(c: Context, val book: Book) {
    val dir = File(c.filesDir, if (book.archive != null) "ocr/${book.id}-${book.size}-${book.modified}" else "ocr/${book.id}-${File(book.path).length()}-${File(book.path).lastModified()}")
    private val json = Json { ignoreUnknownKeys = true }
    private val jobFile = File(dir, "job.json")
    private fun page(n: Int) = File(dir, "p%05d.json".format(n))

    var job: ScanJob?
        get() = runCatching { json.decodeFromString(ScanJob.serializer(), jobFile.readText()) }.getOrNull()
        set(j) { dir.mkdirs(); write(jobFile, json.encodeToString(ScanJob.serializer(), j!!).toByteArray()) }

    fun has(n: Int) = page(n).exists()
    fun ready(j: ScanJob) = j.pages.count(::has)
    fun save(n: Int, p: ScanPage) = write(page(n), json.encodeToString(ScanPage.serializer(), p).toByteArray())
    fun picture(name: String, data: ByteArray) = write(File(dir, name), data)
    fun clear() { dir.deleteRecursively() }
    /** Змінюється з кожним завершеним розпізнаванням, щоб книгу перетворили наново. */
    val stamp: String? get() = if (job?.done == true) jobFile.lastModified().toString(36) else null

    fun pages(): Map<Int, PdfPageText> {
        val list = job?.pages.orEmpty().filter(::has).map { it to json.decodeFromString(ScanPage.serializer(), page(it).readText()) }
        return list.map { it.first }.zip(ScanLayout.pages(list.map { it.second }) { f -> File(dir, f).takeIf { it.exists() }?.readBytes() }).toMap()
    }

    /** Перші сторінки рядками з кеглем: блоки від ШІ теж стають рядками, заголовки - більшими. */
    fun head(count: Int): Map<Int, PdfPageText> = (0 until count).filter(::has).associateWith { n -> val p = json.decodeFromString(ScanPage.serializer(), page(n).readText())
        val rows = p.blocks?.mapIndexed { i, b -> val t = org.jsoup.Jsoup.parseBodyFragment(b.html).text(); PdfLine(t, 60f, 60f + i * 20, 400f, if (b.type == "heading") 24f - b.level * 3 else 11f, bold = false, mono = false) }
        PdfPageText(rows ?: p.lines.map { PdfLine(it.text, it.x, it.y, it.right, it.size, bold = false, mono = false) }, emptyList(), p.width, p.height) }

    private fun write(f: File, data: ByteArray) { val part = File(f.path + ".part"); part.writeBytes(data); if (!part.renameTo(f)) throw IOException("Не вдалося записати ${f.name}") }
}

/** Читає написи на обкладинці й титулі скана, коли дані мови вже є на телефоні; заради назви їх не завантажуємо. */
object OcrHead {
    private val one = Mutex()
    suspend fun read(c: Context, file: File, pages: List<Int>): Map<Int, PdfPageText> = one.withLock { withContext(Dispatchers.Default) {
        // Модель обираємо за літерами в імені файлу.
        val t = file.name.lowercase(); val order = when { t.any { it in "ыэъё" } -> listOf("ru", "en"); t.any { it in "іїєґ" } -> listOf("uk", "en"); t.any { it in 'а'..'я' } -> listOf("ru", "uk", "en"); else -> listOf("en", "uk", "ru") }
        val have = order.filter { TessData.missingMb(c, listOf(it)) == 0L }; if (have.isEmpty()) return@withContext emptyMap()
        val names = TessData.prepare(c, have.take(3)); val tess = TessBaseAPI()
        try {
            if (!tess.init(c.filesDir.path, names, TessBaseAPI.OEM_LSTM_ONLY)) return@withContext emptyMap()
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { pdf -> pages.filter { it < pdf.pageCount }.associateWith { n ->
                ensureActive(); val shot = shoot(pdf, n)
                try { PdfPageText(ScanLayout.plain(words(tess, shot.luma(), shot.bitmap.width, shot.bitmap.height, shot.scale * 72), shot.scale * 72), emptyList(), shot.width, shot.height) } finally { shot.bitmap.recycle() }
            } } }
        } finally { tess.recycle() }
    } }
    fun cover(file: File): ByteArray = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { pdf -> val s = shoot(pdf, 0); try { s.jpeg(null, 1400) } finally { s.bitmap.recycle() } } }
}

private fun shoot(pdf: PdfRenderer, n: Int) = pdf.openPage(n).use { p ->
    // 300 точок на дюйм; у деяких сканах розмір сторінки записано в пікселях, тому довший бік обмежуємо.
    val long = max(p.width, p.height).toFloat(); val points = if (long > 1300) 842f else long; val side = min(3300f, points / 72 * 300)
    val b = Bitmap.createBitmap(max(1, (p.width / long * side).toInt()), max(1, (p.height / long * side).toInt()), Bitmap.Config.ARGB_8888); b.eraseColor(-1)
    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT); Shot(b, side / points)
}

private fun words(t: TessBaseAPI, luma: ByteArray, w: Int, h: Int, dpi: Float): List<List<ScanWord>> {
    t.setImage(luma, w, h, 1, w); t.setVariable("user_defined_dpi", dpi.toInt().toString()); t.getUTF8Text()
    val out = ArrayList<ArrayList<ScanWord>>(); val i = t.resultIterator
    if (i != null) { i.begin(); do {
        if (out.isEmpty() || i.isAtBeginningOf(RIL_TEXTLINE)) out += ArrayList<ScanWord>()
        val r = i.getBoundingRect(RIL_WORD); i.getUTF8Text(RIL_WORD)?.let { out.last() += ScanWord(it, i.confidence(RIL_WORD), r.left, r.top, r.right, r.bottom) }
    } while (i.next(RIL_WORD)); i.delete() }
    return out
}

/** Сторінка у вигляді знімка: [scale] - пікселів на пункт, пункти зведено до розміру звичайного аркуша. */
private class Shot(val bitmap: Bitmap, val scale: Float) {
    val width = bitmap.width / scale; val height = bitmap.height / scale
    fun luma(): ByteArray {
        val w = bitmap.width; val out = ByteArray(w * bitmap.height); val row = IntArray(w)
        for (y in 0 until bitmap.height) { bitmap.getPixels(row, 0, w, 0, y, w, 1); for (x in 0 until w) { val p = row[x]; out[y * w + x] = (((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) shr 8).toByte() } }
        return out
    }
    fun jpeg(box: ScanBox?, side: Int, quality: Int = 85): ByteArray {
        val part = if (box == null) bitmap else Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height); val k = side / max(part.width, part.height).toFloat()
        val small = if (k < 1) Bitmap.createScaledBitmap(part, max(1, (part.width * k).toInt()), max(1, (part.height * k).toInt()), true) else part
        val o = java.io.ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, quality, o)
        if (small !== part) small.recycle(); if (part !== bitmap) part.recycle()
        return o.toByteArray()
    }
}

/** Розпізнає сторінки однієї книги. */
class OcrRunner(private val c: Context, private val store: OcrStore, private val onProgress: (String?) -> Unit) {
    private val lock = Mutex()
    private var tess: Channel<TessBaseAPI>? = null
    private val made = ArrayList<TessBaseAPI>()
    /** Друга модель, лише мови книги: перечитує сумнівні слова, прочитані латиницею. */
    private val strict = java.util.concurrent.ConcurrentHashMap<TessBaseAPI, TessBaseAPI>()

    suspend fun run(job: ScanJob) {
        val todo = job.pages.filterNot(store::has); val device = job.engine == DEVICE
        val ai = if (device) null else Engines.forSpec(c, job.engine, "low") as? GeminiEngine ?: throw EngineException.Unavailable("Для вибраного рушія не додано ключ API")
        val workers = if (ai == null) deviceWorkers() else ai.parallelism
        try {
            if (device) tools(job, workers)
            ParcelFileDescriptor.open(c.app.library.file(store.book), ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { pdf ->
                val queue = Channel<Int>(Channel.UNLIMITED); todo.forEach { queue.trySend(it) }; queue.close(); val one = Mutex()
                coroutineScope { repeat(workers) { launch(Dispatchers.Default) { for (n in queue) {
                    val shot = one.withLock { shoot(pdf, n) }
                    try { store.save(n, if (ai == null) onDevice(job, n, shot) else byModel(ai, job, n, shot)) } finally { shot.bitmap.recycle() }
                    onProgress(null)
                } } } }
            } }
            store.job = store.job!!.copy(done = true, message = null)
        } finally { withContext(NonCancellable) { made.forEach { it.recycle() } } }
    }

    private fun deviceWorkers() = if (c.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice) 1 else min(3, max(1, Runtime.getRuntime().availableProcessors() / 2))

    private suspend fun tools(job: ScanJob, count: Int): Channel<TessBaseAPI> = lock.withLock {
        tess ?: Channel<TessBaseAPI>(count).also { pool ->
            val languages = listOf(job.language, "en").take(if (job.english) 2 else 1).distinct()
            if (TessData.missingMb(c, languages) > 0) onProgress("Завантажую дані мови")
            val names = TessData.prepare(c, languages)
            fun create(names: String, mode: Int): TessBaseAPI { val t = TessBaseAPI(); made += t
                if (!t.init(c.filesDir.path, names, TessBaseAPI.OEM_LSTM_ONLY)) throw IOException("Не вдалося запустити розпізнавання")
                t.setPageSegMode(mode); return t }
            repeat(count) { val t = create(names, TessBaseAPI.PageSegMode.PSM_AUTO)
                if (languages.size > 1 && job.language in setOf("uk", "ru")) strict[t] = create(names.substringBefore('+'), TessBaseAPI.PageSegMode.PSM_SINGLE_WORD)
                pool.send(t) }
            tess = pool
        }
    }

    private suspend fun onDevice(job: ScanJob, n: Int, shot: Shot): ScanPage {
        val pool = tools(job, 1); val luma = shot.luma(); val w = shot.bitmap.width; val h = shot.bitmap.height; val dpi = shot.scale * 72; val leaders = ScanLayout.leaders(luma, w, h, dpi)
        val t = pool.receive()
        val lines = try {
            val out = words(t, luma, w, h, dpi)
            strict[t]?.let { reread(it, out, luma, w, h) } ?: out
        } finally { t.clear(); pool.trySend(t) }
        val found = ScanLayout.analyze(luma, w, h, dpi, lines, leaders)
        return ScanPage(shot.width, shot.height, found.lines, found.pictures.mapIndexed { k, b -> ScanPicture(cut(n, k, shot, b), b.top / shot.scale) })
    }

    private fun reread(t: TessBaseAPI, lines: List<List<ScanWord>>, luma: ByteArray, w: Int, h: Int): List<List<ScanWord>> {
        var ready = false
        return try { lines.mapIndexed { row, l -> val texts = l.map { it.text }; val around = (max(0, row - 1)..min(lines.lastIndex, row + 1)).flatMap { k -> lines[k].map { it.text } }; l.map { x ->
            val strange = ScanLayout.strange(x.text, x.conf, around); if (!strange && !ScanLayout.doubtful(x.text, texts)) return@map x
            if (!ready) { t.setImage(luma, w, h, 1, w); ready = true }
            val m = (x.bottom - x.top) / 6; val left = max(0, x.left - m); val top = max(0, x.top - m)
            t.setRectangle(left, top, min(w, x.right + m) - left, min(h, x.bottom + m) - top); val again = t.getUTF8Text().orEmpty().trim()
            val sure = t.meanConfidence()
            if (sure < 50 || again.any(Char::isWhitespace)) x else if (strange) { if (sure >= (if (x.text.any(Char::isLowerCase)) 88 else 70) && sure > x.conf + 10 && again.any { it in 'Ѐ'..'ӿ' }) ScanWord(again, sure.toFloat(), x.left, x.top, x.right, x.bottom) else x } else ScanWord(ScanLayout.second(x.text, again), x.conf, x.left, x.top, x.right, x.bottom)
        } } } finally { if (ready) t.clear() }
    }

    private fun cut(n: Int, k: Int, shot: Shot, box: ScanBox) = "p%05d-%d.jpg".format(n, k).also { store.picture(it, shot.jpeg(box, 1600, 88)) }

    private suspend fun byModel(ai: GeminiEngine, job: ScanJob, n: Int, shot: Shot): ScanPage {
        val image = shot.jpeg(null, 2000); var attempt = 0
        while (true) {
            attempt++
            try {
                val p = PageReader.parse(ai.look(PageReader.system, PageReader.request(job.language), image, PageReader.schema).json, shot.bitmap.width, shot.bitmap.height)
                return ScanPage(shot.width, shot.height, blocks = p.blocks.mapIndexed { k, b -> p.crops[k]?.let { b.copy(file = cut(n, k, shot, it)) } ?: b })
            } catch (e: EngineException) {
                when (e) {
                    is EngineException.RateLimited -> { if (attempt > 12) throw e; onProgress("Ліміт запитів, чекаю"); delay((e.retryAfterMs ?: (5_000L * attempt)).coerceIn(1_000, 90_000)) }
                    is EngineException.Offline -> { if (attempt > 8) throw e; onProgress("Немає зв'язку, повторюю"); delay((3_000L * attempt).coerceAtMost(30_000)) }
                    is EngineException.Busy -> { if (attempt > 28) throw e; onProgress("Дешевий тариф зайнятий, повторюю"); delay((20_000L * attempt).coerceAtMost(300_000)) }
                    is EngineException.Transient -> { if (attempt > 6) throw e; onProgress("Збій сервера, повторюю"); delay((3_000L shl attempt).coerceAtMost(60_000)) }
                    is EngineException.Unavailable -> throw e
                    // Модель може відмовитися переписувати сторінку; тоді її читає сам телефон, щоб у книзі не було пропуску.
                    is EngineException.BadOutput -> if (attempt >= 2) {
                        val page = onDevice(job, n, shot); lock.withLock { store.job = store.job!!.let { it.copy(replaced = it.replaced + 1) } }; return page
                    }
                }
            }
        }
    }

    companion object { const val DEVICE = "device" }
}

/** Перебіг розпізнавання, яке виконується зараз. */
data class OcrState(val bookId: Long, val done: Int, val total: Int, val note: String? = null)

class OcrService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = LinkedHashSet<Long>()
    private var worker: Job? = null
    private var shownAt = 0L
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chytanka:ocr").apply { setReferenceCounted(false) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running.value == null) show("Розпізнавання тексту", 0, 0, 0)
        val id = intent?.getLongExtra("id", 0) ?: 0
        if (intent?.action == "pause") { queue -= id; scope.launch { if (running.value?.bookId == id) { worker?.cancelAndJoin(); worker = null }; loop() } }
        else { if (id > 0) queue += id; loop() }
        return START_REDELIVER_INTENT
    }

    private fun loop() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            wake.acquire(12 * 3600_000L)
            try { while (true) { val id = queue.firstOrNull() ?: break; try { work(id) } finally { queue -= id } } } finally { running.value = null; wake.release() }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    private suspend fun work(id: Long) {
        val b = app.dao.get(id) ?: return; val store = OcrStore(this, b); val job = store.job?.takeIf { !it.done } ?: return
        val total = job.pages.size; running.value = OcrState(id, store.ready(job), total); show(b.title, id, store.ready(job), total)
        val text = try {
            withContext(Dispatchers.IO) { store.job = job.copy(message = null); OcrRunner(this@OcrService, store) { note -> val n = store.ready(job); running.value = OcrState(id, n, total, note); scope.launch { show(b.title, id, n, total) } }.run(job) }
            app.scope.launch { app.library.refresh(id) }
            "Текст розпізнано, книгу можна читати й перекладати"
        } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            val why = e.message ?: e.javaClass.simpleName; withContext(Dispatchers.IO) { store.job?.let { store.job = it.copy(message = why) } }; "Розпізнавання зупинено: $why"
        }
        running.value = null
        getSystemService(NotificationManager::class.java).notify(100_000 + id.toInt(), Notification.Builder(this, App.CHANNEL_DONE).setSmallIcon(R.drawable.ic_notification).setContentTitle(b.title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open(id)).build())
    }

    private fun open(id: Long) = PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java).putExtra("ocr", id).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun show(title: String, id: Long, done: Int, total: Int) {
        val now = System.currentTimeMillis(); if (done in 1 until total && now - shownAt < 900) return
        shownAt = now
        val n = Notification.Builder(this, App.CHANNEL_JOB).setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(if (total > 0) "Розпізнано сторінок: $done з $total" else "Готуюся")
            .setProgress(total, done, total == 0).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(id)).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(5, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(5, n)
    }

    override fun onDestroy() { scope.cancel(); running.value = null; if (wake.isHeld) wake.release(); super.onDestroy() }

    companion object {
        private val running = MutableStateFlow<OcrState?>(null)
        val state: StateFlow<OcrState?> = running

        fun start(c: Context, id: Long) = c.startForegroundService(Intent(c, OcrService::class.java).putExtra("id", id)).let { }
        fun pause(c: Context, id: Long) = c.startForegroundService(Intent(c, OcrService::class.java).setAction("pause").putExtra("id", id)).let { }

        /** Розпізнані сторінки видалених книг більше не потрібні. */
        suspend fun clean(c: Context) = withContext(Dispatchers.IO) { File(c.filesDir, "ocr").listFiles().orEmpty().forEach { d -> d.name.substringBefore('-').toLongOrNull()?.let { if (c.app.dao.get(it) == null) d.deleteRecursively() } } }
    }
}
