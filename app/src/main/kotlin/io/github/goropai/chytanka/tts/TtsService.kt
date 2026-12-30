package io.github.goropai.chytanka.tts

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import io.github.goropai.chytanka.App
import io.github.goropai.chytanka.MainActivity
import io.github.goropai.chytanka.R
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.Chapter
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.chapter
import io.github.goropai.chytanka.core.book.Spoken
import io.github.goropai.chytanka.core.book.guessLanguage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.BreakIterator
import java.util.Locale

/** Речення, що зараз звучить: блок розділу та зміщення в ньому. */
data class Speech(val bookId: Long, val title: String, val chapter: Int, val block: Int, val start: Int, val end: Int, val playing: Boolean, val error: String? = null)

/** Читання вголос системним синтезатором. Працює з погашеним екраном і керується з навушників та шторки. */
class TtsService : Service() {
    private class Sentence(val block: Int, val start: Int, val end: Int, val text: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tts: TextToSpeech? = null
    private var ready = false
    private var book: EpubBook? = null
    private var bookId = 0L
    private var file = ""
    private var chapterIndex = 0
    private var sentences: List<Sentence> = emptyList()
    private var current = 0
    private var queued = 0
    private var generation = 0
    private var playing = false
    private var language: String? = null
    private lateinit var session: MediaSession
    private lateinit var focus: AudioFocusRequest
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val noisy = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = pause() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) scope.launch { pause() } }.build()
        session = MediaSession(this, "tts").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = stopReading()
                override fun onSkipToNext() = move(1)
                override fun onSkipToPrevious() = move(-1)
            })
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        tts = TextToSpeech(this) { status -> scope.launch { onEngine(status, attrs) } }
    }

    private fun onEngine(status: Int, attrs: AudioAttributes) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) { fail("Синтезатор мовлення недоступний. Встановіть «Служби синтезу мовлення Google»."); return }
        t.setAudioAttributes(attrs)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) = on(id) { current = it; publish(); if (it % 4 == 0) save() }
            override fun onDone(id: String) = on(id) { if (it + 1 >= sentences.size) nextChapter() else fill() }
            @Deprecated("Deprecated in Java") override fun onError(id: String) = on(id) { fail("Не вдалося озвучити фрагмент") }
            override fun onError(id: String, code: Int) = on(id) { fail(if (code == TextToSpeech.ERROR_NETWORK || code == TextToSpeech.ERROR_NETWORK_TIMEOUT) "Цей голос потребує інтернету" else "Не вдалося озвучити фрагмент") }
            // Події попередньої черги відкидаються за номером покоління.
            private fun on(id: String, f: (Int) -> Unit) { val (g, n) = id.split(':').map { it.toInt() }; scope.launch { if (g == generation) f(n) } }
        })
        ready = true
        if (playing) begin()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "start" -> {
                shown = null // кожен startForegroundService вимагає нового startForeground
                foreground()
                scope.launch { open(intent.getLongExtra("book", 0), intent.getStringExtra("file")!!, intent.getIntExtra("chapter", 0), intent.getIntExtra("block", 0), intent.getIntExtra("offset", 0)) }
            }
            "toggle" -> if (playing) pause() else play()
            "next" -> move(1)
            "prev" -> move(-1)
            "nextChapter" -> skipChapter(1)
            "prevChapter" -> skipChapter(-1)
            "retune" -> if (playing) begin()
            "stop" -> stopReading()
        }
        if (book == null && intent?.action != "start") stopSelf()
        return START_NOT_STICKY
    }

    private suspend fun open(id: Long, path: String, chapter: Int, block: Int, offset: Int) {
        generation++; tts?.stop(); playing = true
        try {
            if (path != file || book == null) {
                book?.close(); book = null
                book = withContext(Dispatchers.IO) { EpubBook(File(path)).also { it.showAll = app.prefs.now.servicePages; it.hidden } }; file = path
            }
            bookId = id
            load(chapter); current = sentences.indexOfFirst { it.block > block || it.block == block && it.end > offset }.coerceAtLeast(0)
            if (sentences.isEmpty()) { nextChapter(); return }
            begin()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e.message ?: "Не вдалося відкрити книгу") }
    }

    private suspend fun load(index: Int) {
        val b = book ?: return
        chapterIndex = index
        val ch: Chapter = withContext(Dispatchers.IO) { b.chapter(index) }
        language = b.metadata.language?.takeIf { it.length == 2 } ?: language ?: guessLanguage(ch.blocks.joinToString(" "))
        val it = BreakIterator.getSentenceInstance(Locale(language ?: "uk"))
        sentences = ch.blocks.flatMapIndexed { n, text ->
            val out = ArrayList<Sentence>(); it.setText(text)
            var s = it.first(); var e = it.next()
            while (e != BreakIterator.DONE) {
                while (e < text.length && Spoken.continues(text.substring(s, e), language)) e = it.next()
                // Синтезатор не приймає довгих рядків, тож ділимо їх на межі слова.
                var from = s
                while (from < e) {
                    var to = minOf(e, from + 600)
                    if (to < e) text.lastIndexOf(' ', to).takeIf { x -> x > from }?.let { x -> to = x + 1 }
                    val t = text.substring(from, to)
                    if (t.any { c -> c.isLetterOrDigit() }) out += Sentence(n, from, to, t.replace(Regex("\\s+"), " ").trim())
                    from = to
                }
                s = e; e = it.next()
            }
            out
        }
    }

    private fun begin() {
        if (!ready || sentences.isEmpty()) { publish(); return }
        val t = tts ?: return
        val p = app.prefs.now
        val locale = Locale(language ?: "uk")
        val voice = p.ttsVoices[locale.language]?.let { n -> runCatching { t.voices?.firstOrNull { it.name == n } }.getOrNull() }
        if (voice != null) t.voice = voice else if (t.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
            fail("Немає голосу для мови «${locale.getDisplayLanguage(Locale("uk"))}». Завантажте його в налаштуваннях синтезатора."); return
        }
        t.setSpeechRate(p.ttsSpeed); t.setPitch(p.ttsPitch)
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { fail("Звук зайнятий іншим застосунком"); return }
        playing = true; generation++; queued = current
        t.stop(); fill(); publish()
    }

    /** Тримаємо в черзі кілька речень, щоб між ними не було пауз. */
    private fun fill() {
        if (!playing) return
        while (queued < sentences.size && queued < current + 4) { tts?.speak(Spoken.text(sentences[queued].text, language), TextToSpeech.QUEUE_ADD, Bundle(), "$generation:$queued"); queued++ }
    }

    private fun nextChapter() {
        scope.launch {
            val b = book ?: return@launch
            var n = chapterIndex + 1
            while (n < b.spine.size) {
                if (n in b.hidden) { n++; continue }
                load(n); current = 0
                if (sentences.isNotEmpty()) { if (playing) begin() else publish(); return@launch }
                n++
            }
            stopReading()
        }
    }

    private fun skipChapter(d: Int) {
        scope.launch {
            val b = book ?: return@launch
            generation++; tts?.stop()
            var n = chapterIndex + d
            while (n in b.spine.indices) { if (n in b.hidden) { n += d; continue }; load(n); current = 0; if (sentences.isNotEmpty()) break; n += d }
            if (playing) begin() else publish()
        }
    }

    private fun play() { if (book != null) { playing = true; foreground(); begin() } }
    private fun pause() { if (!playing) return; playing = false; generation++; tts?.stop(); save(); publish(); audio.abandonAudioFocusRequest(focus) }
    private fun move(d: Int) {
        if (sentences.isEmpty()) return
        if (current + d >= sentences.size) { nextChapter(); return }
        current = (current + d).coerceAtLeast(0); if (playing) begin() else publish()
    }
    private fun fail(message: String) { playing = false; generation++; tts?.stop(); publish(message) }

    private fun save() {
        val s = sentences.getOrNull(current) ?: return; val b = book ?: return
        if (bookId <= 0) return
        val p = (chapterIndex + current.toFloat() / sentences.size) / b.spine.size; val c = chapterIndex; val id = bookId
        app.scope.launch { app.dao.position(id, c, s.block, s.start, p, System.currentTimeMillis()) }
    }

    private fun publish(error: String? = null) {
        val s = sentences.getOrNull(current)
        val title = book?.metadata?.title.orEmpty()
        state.value = Speech(bookId, title, chapterIndex, s?.block ?: 0, s?.start ?: 0, s?.end ?: 0, playing, error)
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).putString(MediaMetadata.METADATA_KEY_ARTIST, book?.metadata?.authors?.joinToString()).build())
        session.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        foreground()
    }

    private var shown: Pair<Boolean, String>? = null
    private fun foreground() {
        val title = book?.metadata?.title ?: "Читання вголос"
        if (shown == playing to title) return
        shown = playing to title
        fun act(a: String, n: Int) = PendingIntent.getService(this, n, Intent(this, TtsService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        fun button(icon: Int, text: String, a: String, n: Int) = Notification.Action.Builder(Icon.createWithResource(this, icon), text, act(a, n)).build()
        val n = Notification.Builder(this, App.CHANNEL_TTS).setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText("Читання вголос")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra("open", bookId).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setDeleteIntent(act("stop", 5)).setOngoing(playing).setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(button(android.R.drawable.ic_media_previous, "Назад", "prev", 1))
            .addAction(if (playing) button(android.R.drawable.ic_media_pause, "Пауза", "toggle", 2) else button(android.R.drawable.ic_media_play, "Читати", "toggle", 2))
            .addAction(button(android.R.drawable.ic_media_next, "Далі", "next", 3))
            .addAction(button(android.R.drawable.ic_menu_close_clear_cancel, "Закрити", "stop", 4))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2)).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(1, n)
    }

    private fun stopReading() { save(); playing = false; generation++; tts?.stop(); state.value = null; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    override fun onDestroy() {
        state.value = null; scope.cancel(); unregisterReceiver(noisy); tts?.shutdown(); tts = null; session.release(); book?.close(); audio.abandonAudioFocusRequest(focus)
        super.onDestroy()
    }

    companion object {
        val state = MutableStateFlow<Speech?>(null)
        fun start(c: Context, bookId: Long, epub: File, chapter: Int, block: Int, offset: Int) = c.startForegroundService(
            Intent(c, TtsService::class.java).setAction("start").putExtra("book", bookId).putExtra("file", epub.path).putExtra("chapter", chapter).putExtra("block", block).putExtra("offset", offset)).let { }
        fun send(c: Context, action: String) { if (state.value != null) c.startService(Intent(c, TtsService::class.java).setAction(action)) }
    }
}
