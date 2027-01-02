package io.github.goropai.chytanka.translate

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import io.github.goropai.chytanka.App
import io.github.goropai.chytanka.MainActivity
import io.github.goropai.chytanka.R
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.translate.*
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.data.JobState
import io.github.goropai.chytanka.data.Settings
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import io.github.goropai.chytanka.data.Translation as Job

suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnSuccessListener { if (c.isActive) c.resume(it) }; addOnFailureListener { if (c.isActive) c.resumeWithException(it) }; addOnCanceledListener { c.cancel() }
}

/** Офлайн-переклад на пристрої. Мовна модель (~30 МБ на мову) завантажується один раз. */
class MlKitEngine(source: String, target: String) : PlainEngine, AutoCloseable {
    override val id = "mlkit"
    private val client: Translator = Translation.getClient(TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.fromLanguageTag(source) ?: throw IOException("Офлайн-переклад не підтримує мову «$source»"))
        .setTargetLanguage(TranslateLanguage.fromLanguageTag(target) ?: throw IOException("Офлайн-переклад не підтримує мову «$target»")).build())
    private var prepared = false

    suspend fun prepare() {
        if (prepared) return
        try { client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw EngineException.Unavailable("Офлайн-модель перекладу ще не завантажено, а інтернету немає")
        }
        prepared = true
    }

    override suspend fun translate(text: String): String {
        prepare()
        // Модель працює на рівні речень, тож довгі абзаци подаємо частинами.
        if (text.length <= 400) return client.translate(text).await()
        val it = java.text.BreakIterator.getSentenceInstance(java.util.Locale.ENGLISH).apply { setText(text) }
        val out = StringBuilder(); var s = it.first(); var e = it.next()
        while (e != java.text.BreakIterator.DONE) { val p = text.substring(s, e); if (p.isNotBlank()) out.append(client.translate(p.trim()).await()).append(' '); s = e; e = it.next() }
        return out.toString().trim()
    }
    override fun close() = client.close()
}

object Engines {
    const val KEY_FREE = "gemini_free"; const val KEY_PAID = "gemini_paid"; const val KEY_CLAUDE = "claude"

    fun keyName(engine: String) = when (engine) { "claude" -> KEY_CLAUDE; "geminiPaid", "geminiFlex" -> KEY_PAID; else -> KEY_FREE }

    private fun create(engine: String, model: String, key: String, thinking: String? = null, chat: Boolean = false): LlmEngine = when (engine) {
        "claude" -> ClaudeEngine(key, model)
        "geminiPaid" -> GeminiEngine(key, model, false, thinking = level(model, thinking))
        "geminiFlex" -> GeminiEngine(key, model, false, flex = true, thinking = level(model, thinking))
        else -> GeminiEngine(key, model, true, thinking = if (chat) level(model, thinking) else null)
    }

    /** Старіші моделі відхиляють запит із рівнем роздумів, тому задаємо його лише тим, про які знаємо. */
    private fun level(model: String, thinking: String?) = thinking?.takeIf { Models.geminiPaid.any { it.id == model } }

    /** Орієнтовна вартість перекладу [chars] символів рушієм [spec]. */
    fun estimate(s: Settings, spec: String, chars: Long, review: Boolean) = Models.estimateUsd(info(spec), chars, review, if (spec.startsWith("gemini")) s.geminiThinking else "medium")

    private fun modelOf(engine: String, s: Settings) = when (engine) { "claude" -> s.claudeModel; "geminiPaid", "geminiFlex" -> s.geminiPaidModel; else -> s.geminiFreeModel }

    /** Рушій і модель одним рядком: «geminiFree/gemini-helium». «geminiFlex» - платний ключ за тарифом Flex. */
    fun spec(s: Settings, engine: String = if (s.engine == "geminiPaid" && s.geminiFlex) "geminiFlex" else s.engine) = "$engine/${modelOf(engine, s)}"

    fun forSpec(c: Context, spec: String, thinking: String = c.app.prefs.now.geminiThinking, chat: Boolean = false): LlmEngine? { val (e, m) = spec.split('/', limit = 2); return c.app.prefs.key(keyName(e)).takeIf { it.isNotBlank() }?.let { create(e, m, it, thinking, chat) } }

    fun title(spec: String): String {
        val (e, m) = spec.split('/', limit = 2)
        return info(spec).title.substringBefore(" - ").ifBlank { m } + when (e) { "geminiFree" -> " (безкоштовно)"; "geminiPaid" -> " (платний ключ)"; "geminiFlex" -> " (платний ключ, Flex)"; else -> "" }
    }

    fun info(spec: String): ModelInfo {
        val (e, m) = spec.split('/', limit = 2); val known = when (e) { "claude" -> Models.claude; "geminiPaid" -> Models.geminiPaid; "geminiFlex" -> Models.geminiPaid.map { it.copy(inputPrice = it.inputPrice / 2, outputPrice = it.outputPrice / 2) }; else -> Models.geminiFree }
        return known.firstOrNull { it.id == m } ?: known[0].copy(id = m, title = m)
    }

    /** Усе, чим можна перекладати з наявними ключами. У кожної безкоштовної моделі Gemini своя денна квота, тому пропонуємо їх усі. */
    fun available(c: Context): List<String> {
        val s = c.app.prefs.now; fun has(e: String) = c.app.prefs.key(keyName(e)).isNotBlank()
        return buildList {
            if (has("geminiFree")) { add(spec(s, "geminiFree")); Models.geminiFree.forEach { add("geminiFree/${it.id}") } }
            if (has("geminiPaid")) { add(spec(s, "geminiFlex")); add(spec(s, "geminiPaid")) }
            if (has("claude")) add(spec(s, "claude"))
        }.distinct()
    }

    /** Для перекладу виділеного фрагмента: обраний рушій, далі безкоштовний Gemini. На платний рушій автоматично не переходимо, щоб не витратити гроші без згоди. */
    fun chain(c: Context): List<LlmEngine> {
        val p = c.app.prefs; val s = p.now
        return listOf(s.engine, "geminiFree").distinct().mapNotNull { e -> p.key(keyName(e)).takeIf { it.isNotBlank() }?.let { create(e, modelOf(e, s), it) } }
    }

    fun model(s: Settings): ModelInfo = info(spec(s))
}

/** Черга перекладів у фоні. Кожна готова порція вже на диску, тож зупинка нічого не втрачає. */
class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: kotlinx.coroutines.Job? = null
    private var runningId = 0L
    private var shownAt = 0L
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chytanka:translate").apply { setReferenceCounted(false) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        show("Підготовка", 0, 0)
        if (intent?.action == "pause") {
            val id = intent.getLongExtra("id", 0)
            scope.launch {
                app.dao.state(id, JobState.PAUSED, null)
                if (id == runningId) { worker?.cancelAndJoin(); worker = null }
                loop()
            }
        } else loop()
        return START_STICKY
    }

    private fun loop() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            wake.acquire(12 * 3600_000L)
            try {
                while (true) { val j = app.dao.nextJob() ?: break; runningId = j.id; work(j) }
            } finally { runningId = 0; wake.release() }
            arm(this@TranslateService); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    private suspend fun work(j: Job) {
        app.dao.state(j.id, JobState.RUNNING, null)
        show(j.title, j.done, j.total)
        var offline: MlKitEngine? = null
        try {
            withContext(Dispatchers.IO) {
                val dir = app.jobDir(j.id)
                val job = TranslationJob(dir, TranslationOptions(j.target, j.source, j.review, j.improve))
                if (!job.source.exists()) {
                    val b = app.dao.get(j.bookId) ?: throw IOException("Книгу видалено з бібліотеки")
                    val tmp = File(dir, "source.part"); app.library.epub(b).copyTo(tmp, true); tmp.renameTo(job.source)
                }
                val llm = if (j.offlineOnly) null else Engines.forSpec(this@TranslateService, j.llm ?: Engines.spec(app.prefs.now)) ?: throw EngineException.Unavailable("Для вибраного рушія не додано ключ API")
                // Разом з ШІ телефон перекладає лише окремі фрагменти, від яких модель відмовилася.
                if (j.offlineOnly || app.prefs.now.offlineFallback) offline = runCatching { MlKitEngine(j.source ?: "en", j.target) }.getOrElse { if (llm == null) throw it; null }
                if (llm == null) offline?.prepare()
                var input = 0L; var output = 0L
                job.run(llm, offline) { p ->
                    val di = p.inputTokens - input; val dout = p.outputTokens - output; input = p.inputTokens; output = p.outputTokens
                    scope.launch { app.dao.progress(j.id, p.done, p.total, p.offlineUnits, p.engine, p.message, di, dout); show(j.title, p.done, p.total) }
                }
            }
            // Чекаємо, доки оновлення поступу дійдуть до бази, і лише тоді ставимо кінцевий стан.
            yield()
            app.dao.state(j.id, JobState.DONE, null)
            notifyEnd(j, "Переклад готовий: перегляньте й збережіть")
        } catch (e: CancellationException) { throw e } catch (e: EngineException.Unavailable) {
            if (e.resetAt != null && j.resumeAt != null) app.dao.stopped(j.id, JobState.WAITING, e.message, e.resetAt)
            else { app.dao.stopped(j.id, JobState.ASK, e.message, e.resetAt); notifyEnd(j, "${e.message}. Виберіть, як продовжити переклад.") }
        } catch (e: Throwable) {
            app.dao.state(j.id, JobState.FAILED, e.message ?: e.javaClass.simpleName)
            notifyEnd(j, "Зупинено: ${e.message}")
        } finally { offline?.close() }
    }

    private fun open() = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java).putExtra("translations", true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    private fun show(title: String, done: Int, total: Int) {
        val now = System.currentTimeMillis()
        if (done in 1 until total && now - shownAt < 900) return
        shownAt = now
        val n = Notification.Builder(this, App.CHANNEL_JOB).setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(if (total > 0) "Перекладено ${done * 100L / total}%" else "Переклад")
            .setProgress(total, done, total == 0).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(2, n)
    }

    private fun notifyEnd(j: Job, text: String) = getSystemService(NotificationManager::class.java).notify(1000 + j.id.toInt(),
        Notification.Builder(this, App.CHANNEL_DONE).setSmallIcon(R.drawable.ic_notification).setContentTitle(j.title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open()).build())

    override fun onDestroy() { scope.cancel(); if (wake.isHeld) wake.release(); super.onDestroy() }

    companion object {
        fun kick(c: Context) = c.startForegroundService(Intent(c, TranslateService::class.java)).let { }
        fun pause(c: Context, id: Long) = c.startForegroundService(Intent(c, TranslateService::class.java).setAction("pause").putExtra("id", id)).let { }

        /** Будильник на час відновлення квоти. Точний, бо лише він дозволяє запустити службу з фону. */
        suspend fun arm(c: Context) {
            val at = c.app.dao.nextWake() ?: return
            val alarms = c.getSystemService(AlarmManager::class.java)
            val run = PendingIntent.getForegroundService(c, 4, Intent(c, TranslateService::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, run) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, run)
        }

        suspend fun enqueue(c: Context, b: Book, source: String?, target: String, review: Boolean, offlineOnly: Boolean): Long {
            val id = c.app.dao.insert(Job(bookId = b.id, bookPath = b.path, title = b.title, source = source, target = target, review = review, offlineOnly = offlineOnly, llm = if (offlineOnly) null else Engines.spec(c.app.prefs.now), created = System.currentTimeMillis()))
            kick(c); return id
        }

        /** Зберігає переклад новим файлом поруч з оригіналом; наявні файли не перезаписуються. */
        suspend fun save(c: Context, j: Job): File = withContext(Dispatchers.IO) {
            val result = File(c.app.jobDir(j.id), "result.epub")
            if (!result.exists()) throw IOException("Переклад ще не зібрано")
            val src = io.github.goropai.chytanka.core.convert.Archives.split(j.bookPath)?.let { (a, n) -> File(File(a).parentFile, n.substringAfterLast('/')) } ?: File(j.bookPath); val base = if (src.isDirectory) src.name else src.name.substringBeforeLast('.').removeSuffix(".fb2")
            val dir = src.parentFile?.takeIf { it.canWrite() } ?: File(android.os.Environment.getExternalStorageDirectory(), "Books").apply { mkdirs() }
            var out = File(dir, "$base [${j.target}].epub"); var n = 2
            while (out.exists()) out = File(dir, "$base [${j.target}] (${n++}).epub")
            val part = File(out.path + ".part")
            try { result.copyTo(part, true); if (!part.renameTo(out)) throw IOException("Не вдалося записати ${out.path}") } finally { part.delete() }
            c.app.library.add(out)
            discard(c, j.id)
            out
        }

        suspend fun discard(c: Context, id: Long) { c.app.dao.deleteTranslation(id); withContext(Dispatchers.IO) { c.app.jobDir(id).deleteRecursively() } }
    }
}

/** Після перезавантаження телефона або оновлення застосунку система забуває будильники. */
class RearmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { val r = goAsync(); c.app.scope.launch { try { TranslateService.arm(c) } finally { r.finish() } } }
}
