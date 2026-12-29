package io.github.goropai.chytanka.translate

import android.content.Context
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.translate.EngineException
import io.github.goropai.chytanka.core.translate.BookInfo
import io.github.goropai.chytanka.core.translate.Prompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Переклад виділеного фрагмента тим самим рушієм, а без мережі - офлайн. */
object QuickTranslate {
    suspend fun run(c: Context, text: String, language: String?): String = withContext(Dispatchers.IO) {
        val s = c.app.prefs.now; val source = guessLanguage(text) ?: language ?: "en"
        val target = if (source == s.target) (if (s.target == "en") "uk" else "en") else s.target
        for (e in Engines.chain(c)) try {
            val user = buildJsonObject { putJsonObject("glossary") {}; putJsonArray("context_before") {}; putJsonArray("segments") { addJsonObject { put("id", 1); put("text", text) } } }.toString()
            val r = e.complete(Prompts.system(BookInfo("(excerpt)", emptyList(), source), target, null), user, Prompts.translationSchema)
            return@withContext Json.parseToJsonElement(r.json).jsonObject["segments"]!!.jsonArray.joinToString("\n") { it.jsonObject["text"]!!.jsonPrimitive.content }
        } catch (_: EngineException) { }
        MlKitEngine(source, target).use { it.translate(text) }
    }
}
