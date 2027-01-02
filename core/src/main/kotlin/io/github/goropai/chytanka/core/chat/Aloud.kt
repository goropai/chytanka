package io.github.goropai.chytanka.core.chat

import io.github.goropai.chytanka.core.book.Spoken
import java.text.BreakIterator
import java.util.Locale

/** Ділить відповідь на речення для озвучення, поки модель її ще пише. */
class Aloud {
    private var said = ""
    private val cite = Regex("⟦\\d+⟧"); private val code = Regex("```.*?(```|$)", RegexOption.DOT_MATCHES_ALL); private val list = Regex("(?m)^\\s*(?:[-*•]|#{1,6})\\s+"); private val spaces = Regex("\\s+")

    /** Нові завершені речення з [text]; коли [done], то й останнє. Якщо відповідь почали писати заново, починаємо спочатку. */
    fun next(text: String, done: Boolean, language: String?): List<String> {
        if (!text.startsWith(said)) said = ""
        if (text.length == said.length) return emptyList()
        val it = BreakIterator.getSentenceInstance(Locale.forLanguageTag(language ?: "uk")).apply { setText(text) }
        val ends = ArrayList<Int>(); var e = it.following(said.length.coerceAtMost(text.length).let { n -> if (n == 0) 0 else n - 1 }); var from = said.length
        while (e != BreakIterator.DONE) { if (e > from && !(e < text.length && Spoken.continues(text.substring(from, e), language))) { ends += e; from = e }; e = it.next() }
        // Останнє речення ще може продовжитися, а код уголос не читають, тож чекаємо його кінця.
        if (!done) { while (ends.isNotEmpty() && (ends.last() == text.length || text.substring(0, ends.last()).split("```").size % 2 == 0)) ends.removeAt(ends.lastIndex) }
        if (ends.isEmpty()) return emptyList()
        val fresh = text.substring(said.length, ends.last()); var at = said.length; said = text.substring(0, ends.last())
        if ("```" in fresh) return clean(fresh.replace(code, " "))
        return ends.flatMap { end -> clean(text.substring(at, end)).also { at = end } }
    }

    private fun clean(raw: String): List<String> = raw.replace(cite, "").replace(list, "").lines().map { it.replace("**", "").replace("`", "").replace(spaces, " ").replace(" .", ".").trim() }.filter { l -> l.any(Char::isLetterOrDigit) }.flatMap { it.chunked(600) }
}
