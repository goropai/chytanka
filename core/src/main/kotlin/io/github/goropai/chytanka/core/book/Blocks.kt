package io.github.goropai.chytanka.core.book

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Розбиває розділ на текстові блоки: абзаци, заголовки, пункти списків, комірки.
 * Номер блока (атрибут data-b) - спільна координата для позиції читання, закладок, цитат, пошуку й озвучення.
 */
object Blocks {
    const val ATTR = "data-b"
    private const val WRAP = "data-w"

    private val blockTags = setOf(
        "address", "article", "aside", "blockquote", "body", "caption", "center", "dd", "details", "dialog", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hgroup", "hr", "li",
        "main", "nav", "ol", "p", "pre", "section", "summary", "table", "tbody", "td", "tfoot", "th", "thead", "tr", "ul",
    )
    /** Не містять тексту для читання вголос чи перекладу. */
    val opaqueTags = setOf(
        "script", "style", "head", "svg", "math", "img", "image", "object", "iframe", "video", "audio", "canvas", "template", "noscript",
    )

    fun isBlock(e: Element) = e.local() in blockTags

    private fun hasBlockChild(e: Element): Boolean =
        e.children().any { it.local() !in opaqueTags && (isBlock(it) || hasBlockChild(it)) }

    fun hasText(n: Node): Boolean = when (n) {
        is TextNode -> !n.isBlank
        is Element -> n.local() !in opaqueTags && n.childNodes().any(::hasText)
        else -> false
    }

    /** Листові блоки в порядку документа. Текст поза блоками загортається у span. */
    fun leaves(doc: Document): List<Element> {
        val body = doc.byLocal("body").firstOrNull() ?: doc.children().firstOrNull() ?: return emptyList()
        val out = ArrayList<Element>()
        fun walk(e: Element) {
            if (e.local() in opaqueTags) return
            if (!hasBlockChild(e)) {
                if (hasText(e)) out.add(e) // Element сам є Iterable, тож «+=» додав би його дітей
                return
            }
            val run = ArrayList<Node>()
            fun flush() {
                if (run.any(::hasText)) {
                    val wrap = Element("span").attr(WRAP, "")
                    run.first().before(wrap)
                    run.forEach { wrap.appendChild(it) }
                    out.add(wrap)
                }
                run.clear()
            }
            for (n in e.childNodes().toList()) {
                if (n is Element && (isBlock(n) || hasBlockChild(n))) { flush(); walk(n) } else run.add(n)
            }
            flush()
        }
        walk(body)
        return out
    }

    /** Прибирає обгортки, додані [leaves], щоб збережена книга мала початкову структуру. */
    fun unwrap(doc: Document) = doc.getAllElements().filter { it.hasAttr(WRAP) }.forEach { it.unwrap() }

    fun stamp(doc: Document): List<Element> = leaves(doc).onEachIndexed { i, e -> e.attr(ATTR, i.toString()) }

    /** Збігається з DOM textContent, тож зміщення символів однакові в Kotlin та WebView. */
    fun textContent(n: Node): String = buildString { appendText(n, this) }

    private fun appendText(n: Node, sb: StringBuilder) {
        when (n) {
            is TextNode -> sb.append(n.wholeText.replace("\r", ""))
            is Element -> n.childNodes().forEach { appendText(it, sb) }
            else -> Unit
        }
    }
}

/** Серіалізація XML-дерева в HTML, придатний для WebView, без скриптів і обробників подій. */
object HtmlOut {
    private val void = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
    private val dropped = setOf("script", "iframe", "object", "embed", "applet", "base", "meta", "form", "noscript")

    fun inner(e: Element) = buildString { e.childNodes().forEach { node(it, this) } }

    private fun node(n: Node, sb: StringBuilder) {
        when (n) {
            is TextNode -> escape(n.wholeText, sb, false)
            is Element -> element(n, sb)
            else -> Unit
        }
    }

    private fun element(e: Element, sb: StringBuilder) {
        val name = e.tagName().let { if (it.startsWith("svg:") || it.startsWith("m:") || it.startsWith("mml:")) it.substringAfter(':') else it }
        if (name.lowercase() in dropped) return
        sb.append('<').append(name)
        attributes(e, sb)
        sb.append('>')
        if (name.lowercase() in void) return
        if (name.equals("style", true)) sb.append(ascii(e.data().ifEmpty { e.wholeText() }.replace("</", "<\\/")) { "\\${Integer.toHexString(it)} " })
        else e.childNodes().forEach { node(it, sb) }
        sb.append("</").append(name).append('>')
    }

    fun attributes(e: Element, sb: StringBuilder) {
        for (a in e.attributes()) {
            val key = a.key.lowercase()
            if (key.startsWith("on") || !key.matches(attrName)) continue
            if (a.value.trim().lowercase().startsWith("javascript:")) continue
            sb.append(' ').append(a.key).append("=\"")
            escape(a.value, sb, true)
            sb.append('"')
        }
    }

    /** Сторінка передається самими символами ASCII, тож літери не можуть зіпсуватися через кодування чи поділ потоку на частини. */
    private fun ascii(s: String, code: (Int) -> String): String {
        if (s.all { it < '\u0080' }) return s
        return buildString(s.length * 4) { var i = 0; while (i < s.length) { val cp = s.codePointAt(i); if (cp < 0x80) append(s[i]) else append(code(cp)); i += Character.charCount(cp) } }
    }

    private val attrName = Regex("[a-z_:][a-z0-9_:.-]*")

    private fun escape(s: String, sb: StringBuilder, attr: Boolean) {
        for (c in ascii(s.replace('\u0000', '\uFFFD')) { "\u0000$it;" }) when {
            c == '\u0000' -> sb.append("&#")
            c == '\r' -> Unit // HTML-парсер теж прибирає їх, інакше зсунуться зміщення
            c == '&' -> sb.append("&amp;")
            c == '<' -> sb.append("&lt;")
            c == '>' -> sb.append("&gt;")
            c == '"' && attr -> sb.append("&quot;")
            else -> sb.append(c)
        }
    }
}

/** Розділ, готовий до показу та озвучення. */
class Chapter(val index: Int, val path: String, val head: String, val body: String, val bodyAttrs: String, val blocks: List<String>) {
    val length = blocks.sumOf { it.length }
}

fun EpubBook.chapter(index: Int): Chapter {
    val path = spine[index].path
    val doc = xml(path)
    val blocks = Blocks.stamp(doc).map { Blocks.textContent(it) }
    val head = doc.byLocal("head").firstOrNull()
    val headHtml = head?.children().orEmpty()
        .filter { (it.local() == "link" && it.attr("rel").contains("stylesheet", true)) || it.local() == "style" }
        .joinToString("") { val t = Element("x"); t.appendChild(it.clone()); HtmlOut.inner(t) }
    val body = doc.byLocal("body").firstOrNull() ?: doc
    return Chapter(index, path, headHtml, HtmlOut.inner(body), buildString { HtmlOut.attributes(body, this) }, blocks)
}
