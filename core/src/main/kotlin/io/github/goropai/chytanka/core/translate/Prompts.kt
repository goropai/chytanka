package io.github.goropai.chytanka.core.translate

import kotlinx.serialization.json.*

object Prompts {
    val languages = linkedMapOf(
        "uk" to ("українська" to "Ukrainian"), "en" to ("англійська" to "English"), "pl" to ("польська" to "Polish"),
        "de" to ("німецька" to "German"), "fr" to ("французька" to "French"), "es" to ("іспанська" to "Spanish"),
        "it" to ("італійська" to "Italian"), "cs" to ("чеська" to "Czech"), "ru" to ("російська" to "Russian"),
    )
    fun name(code: String) = languages[code]?.first ?: code
    private fun english(code: String) = languages[code]?.second ?: code

    private val ukrainian = """
Ukrainian specifics:
- Follow the current (2019) Ukrainian orthography. Quotation marks are «…», nested ones „…“. Apostrophe is ’. Use an em dash with spaces for dialogue and asides.
- Write idiomatic Ukrainian. Avoid Russian calques and English word order: prefer active voice, verbs over chains of verbal nouns, and natural cases over strings of prepositions.
- Use the vocative case when characters address each other, and pick «ти» or «Ви» from the relationship, consistently.
- For technical books use terms established among Ukrainian specialists. If a term is commonly used in English, give the Ukrainian term and, at its first appearance only, the English original in parentheses.
"""

    fun system(book: BookInfo, target: String, style: String?): String = """
You are an experienced literary and technical translator who translates books into ${english(target)} for publication. You are translating the book "${book.title}"${if (book.authors.isEmpty()) "" else " by " + book.authors.joinToString()}${book.language?.let { " from " + english(it) } ?: ""}.

The reader should feel that the book was written in ${english(target)}. Convey meaning, tone, register, humour and rhythm rather than individual words, and leave nothing out: no summaries, no additions, no translator's comments.

Input is JSON. "segments" are consecutive paragraphs, headings, list items or table cells of one chapter; translate each one and return it under the same id. Do not merge or split segments. "context_before" is preceding text with its finished translation; use it for continuity and do not return it. "glossary" lists translations already used in this book: follow them, inflecting as grammar requires.

Inline markers stand for formatting and objects:
- <g1>text</g1> wraps formatted text or a link: translate the text and keep the markers around the matching words, even if word order changes.
- <c2>code</c2> is code, a command or an identifier: copy it unchanged.
- <x3/> is an image, formula or line break: keep it where it belongs.
Every marker from the source must appear exactly once in the translation. Keep &lt; &gt; &amp; escaped.

Leave unchanged: program code, commands, file names, URLs, identifiers, and names of products and companies. If an entire segment is code or program output, return it as is. In bibliography entries keep titles, authors and publishers in the original language. Transliterate names of people according to the rules of ${english(target)}.

In "terms" return names and domain terms that will probably recur in the book and are not in the glossary yet, in their base form, with the translation you chose. Return an empty list if there are none.
${if (target == "uk") ukrainian else ""}${style?.let { "\nNotes on this book, prepared before translation:\n$it\n" } ?: ""}""".trim()

    fun reviewSystem(book: BookInfo, target: String, style: String?): String = """
You are a demanding ${english(target)} editor preparing a translation of "${book.title}" for print. Input is JSON with "segments": each has the original ("source") and a draft ("draft").

Check every segment against its original. Correct mistranslations, omissions, calques, unnatural phrasing, inconsistent terms (follow "glossary"), grammar and punctuation. Return only the segments you changed, each with its complete final text under the same id, and leave out those that are already good; if all are good, return an empty list. Do not add or drop content.

Markers such as <g1>…</g1>, <c2>…</c2> and <x3/> stand for formatting, code and objects: every marker from the source must appear exactly once, and text inside <c> stays unchanged. Return an empty "terms" list.
${if (target == "uk") ukrainian else ""}${style?.let { "\nNotes on this book:\n$it\n" } ?: ""}""".trim()

    fun analysis(book: BookInfo, target: String, headings: List<String>, sample: String): Pair<String, String> =
        """You prepare a book for translation into ${english(target)}. From the title, the headings and the excerpts, write a short brief for the translators and a starting glossary.
"style": up to 120 words in English about genre, audience, tone, narrator, how characters address each other, and typical difficulties.
"terms": up to 60 entries with recurring names of people and places and key domain terms, in base form, with the ${english(target)} translation to use throughout. Do not include product names that stay in the original.""" to
            buildJsonObject {
                put("title", book.title); put("authors", book.authors.joinToString())
                putJsonArray("headings") { headings.take(150).forEach { add(it.take(150)) } }
                put("excerpts", sample)
            }.toString()

    private fun obj(vararg props: Pair<String, JsonElement>) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { props.forEach { (k, v) -> put(k, v) } }
        putJsonArray("required") { props.forEach { add(it.first) } }
        put("additionalProperties", false)
    }
    private fun list(item: JsonObject) = buildJsonObject { put("type", "array"); put("items", item) }
    private val string = buildJsonObject { put("type", "string") }
    private val integer = buildJsonObject { put("type", "integer") }
    private val terms = list(obj("source" to string, "target" to string))
    val translationSchema = obj("segments" to list(obj("id" to integer, "text" to string)), "terms" to terms)
    val analysisSchema = obj("style" to string, "terms" to terms)
}

data class BookInfo(val title: String, val authors: List<String>, val language: String?)
