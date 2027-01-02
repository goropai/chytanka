package io.github.goropai.chytanka.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.Spoken
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.chat.Aloud
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/** Голос «Співрозмовника»: читає відповідь, поки її пишуть. Усі виклики - з головного потоку. */
class Talker(private val context: Context, private val failed: (String) -> Unit) {
    /** Чи звучить відповідь і скільки відповідей дослухано до кінця. */
    val speaking = MutableStateFlow(false); val finished = MutableStateFlow(0)
    private var tts: TextToSpeech? = null; private var ready = false; private var run = 0; private var left = 0; private var ended = false
    private var aloud = Aloud(); private var language: String? = null; private var late: Pair<String, Boolean>? = null
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    // Книга чи музика, що грали до розмови, поступаються голосу.
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) main { stop() } }.build()

    private fun main(f: () -> Unit) { context.app.scope.launch(kotlinx.coroutines.Dispatchers.Main) { f() } }

    /** Готується до нової відповіді. */
    fun start() {
        stop()
        if (tts == null) tts = TextToSpeech(context) { status -> main {
            val t = tts ?: return@main
            if (status != TextToSpeech.SUCCESS) { tts = null; stop(); failed("Синтезатор мовлення недоступний. Встановіть «Служби синтезу мовлення Google»."); return@main }
            t.setAudioAttributes(attrs); ready = true
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) = Unit
                override fun onDone(id: String) = over(id)
                @Deprecated("Deprecated in Java") override fun onError(id: String) = over(id)
                private fun over(id: String) = main { if (id == "$run") { left--; end() } }
            })
            late?.let { (text, done) -> late = null; feed(text, done) }
        } }
    }

    /** [text] - уся відповідь на цю мить. */
    fun feed(text: String, done: Boolean) {
        val t = tts; if (t == null || !ready) { late = text to done; return }
        if (language == null && (done || text.length > 80)) {
            language = guessLanguage(text) ?: context.app.prefs.now.target; val l = Locale.forLanguageTag(language!!); val p = context.app.prefs.now
            val voice = p.ttsVoices[l.language]?.let { n -> runCatching { t.voices?.firstOrNull { it.name == n } }.getOrNull() }
            if (voice != null) t.voice = voice else if (t.setLanguage(l) < TextToSpeech.LANG_AVAILABLE) { stop(); failed("Немає голосу для мови «${l.getDisplayLanguage(Locale.forLanguageTag("uk"))}». Завантажте його в налаштуваннях синтезатора."); return }
            t.setSpeechRate(p.ttsSpeed); t.setPitch(p.ttsPitch)
        }
        if (language == null) return
        for (s in aloud.next(text, done, language)) {
            if (!speaking.value) { if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { failed("Звук зайнятий іншим застосунком"); return }; speaking.value = true }
            if (t.speak(Spoken.text(s, language), TextToSpeech.QUEUE_ADD, Bundle(), "$run") == TextToSpeech.SUCCESS) left++
        }
        ended = done; end()
    }

    private fun end() { if (ended && left <= 0) { ended = false; val heard = speaking.value; silence(); if (heard) finished.value++ } }
    private fun silence() { speaking.value = false; audio.abandonAudioFocusRequest(focus) }

    fun stop() { run++; left = 0; ended = false; late = null; language = null; aloud = Aloud(); tts?.stop(); silence() }
    fun close() { stop(); tts?.shutdown(); tts = null; ready = false }
}
