package io.github.goropai.chytanka.core.translate

import io.github.goropai.chytanka.core.book.Blocks
import io.github.goropai.chytanka.core.book.local
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * Абзац із розміткою, стиснутою до коротких міток:
 *  <gN>текст</gN> - форматування або посилання, <cN>код</cN> - незмінний фрагмент, <xN/> - зображення, формула тощо.
 * Модель перекладає текст навколо міток, а справжні елементи повертаються на місце під час збирання книги.
 */
class Segment private constructor(private val host: Element, val source: String, private val items: List<Item>) {
    private class Item(val kind: Char, val nodes: List<Element>)

    val plain: String = tag.replace(source, "").let(::unescape).replace(space, " ").trim()

    /** Опис проблеми з мітками або null, якщо структура збережена. */
    fun problem(translated: String): String? {
        val seen = IntArray(items.size)
        val stack = ArrayDeque<Int>()
        for (m in tag.findAll(translated)) {
            val (close, kind, num, self) = m.destructured
            val n = num.toInt() - 1
            if (n !in items.indices || items[n].kind != kind[0]) return "зайва мітка ${m.value}"
            when {
                close.isNotEmpty() -> if (stack.removeLastOrNull() != n) return "порушена вкладеність ${m.value}"
                else -> { seen[n]++; if (self.isEmpty() && kind != "x") stack.addLast(n) }
            }
        }
        if (stack.isNotEmpty()) return "незакрита мітка"
        val bad = seen.indexOfFirst { it != 1 }
        if (bad >= 0) return "мітка ${items[bad].kind}${bad + 1} трапляється ${seen[bad]} раз(ів)"
        if (tag.replace(translated, "").isBlank() && plain.isNotBlank()) return "порожній переклад"
        return null
    }

    /** Записує переклад у документ. Загублені зображення й код додаються в кінець, тож вміст не зникає. */
    fun apply(translated: String) {
        val root = Element("x")
        val used = HashSet<Int>()
        val stack = ArrayDeque<Pair<Int, Element>>()
        fun top() = stack.lastOrNull()?.second ?: root
        var pos = 0; var skipUntil: Int? = null
        fun text(s: String) { if (s.isNotEmpty() && skipUntil == null) top().appendChild(TextNode(unescape(s))) }
        for (m in tag.findAll(translated)) {
            text(translated.substring(pos, m.range.first)); pos = m.range.last + 1
            val (close, _, num, self) = m.destructured
            val n = num.toInt() - 1
            val item = items.getOrNull(n) ?: continue
            if (skipUntil != null) { if (close.isNotEmpty() && n == skipUntil) skipUntil = null; continue }
            if (close.isNotEmpty()) { while (stack.any { it.first == n } && stack.removeLast().first != n) Unit; continue }
            if (item.kind != 'g') {
                if (used.add(n)) item.nodes.forEach { top().appendChild(it.clone()) }
                if (item.kind == 'c' && self.isEmpty() && translated.indexOf("</c${n + 1}>", pos) >= 0) skipUntil = n
            } else if (self.isEmpty()) {
                val e = item.nodes.first().shallowClone()
                if (!used.add(n)) e.removeAttr("id")
                top().appendChild(e); stack.addLast(n to e)
            }
        }
        text(translated.substring(pos))
        items.forEachIndexed { i, it -> if (it.kind != 'g' && i !in used) it.nodes.forEach { n -> root.appendChild(n.clone()) } }
        // Якорі прозорих span'ів, на які можуть вести посилання.
        val keep = root.getAllElements().mapNotNullTo(HashSet()) { it.id().ifEmpty { null } }
        val ids = host.getAllElements().drop(1).mapNotNull { it.id().ifEmpty { null } }.filter { it !in keep }
        val lead = host.childNodes().firstOrNull()?.let { it is TextNode && it.wholeText.firstOrNull()?.isWhitespace() == true } == true
        val trail = host.childNodes().lastOrNull()?.let { it is TextNode && it.wholeText.lastOrNull()?.isWhitespace() == true } == true
        host.empty()
        if (lead) host.appendChild(TextNode(" "))
        ids.forEach { host.appendChild(Element("a").attr("id", it)) }
        root.childNodes().toList().forEach { host.appendChild(it) }
        if (trail) host.appendChild(TextNode(" "))
    }

    companion object {
        private val tag = Regex("<(/?)\\s*([gcx])(\\d{1,4})\\s*(/?)>")
        private val space = Regex("[\\s\\u00A0]+")
        private val codeTags = setOf("code", "kbd", "samp", "tt", "var")
        private val transparent = setOf("span", "font", "bdi")
        private val codeClass = Regex("(?i)^(program|source|fixed|inline|block|listing)?[_-]?(code|listing|programlisting|verbatim|console|terminal|line)[_-]?(block|line|para|text)?[_-]?\\d*[a-z]?$")

        private fun unescape(s: String) = if ('&' in s) Parser.unescapeEntities(s, false) else s
        private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** Ознаки коду: <pre>, характерний клас або весь абзац у <code>. */
        fun isCode(leaf: Element): Boolean {
            var e: Element? = leaf
            while (e != null && e.local() != "body") {
                if (e.local() == "pre") return true
                if (e.classNames().any { c -> codeClass.matches(c) && !c.equals("line", true) }) return true
                e = e.parent()
            }
            fun outside(n: Node): Boolean = when (n) {
                is TextNode -> n.wholeText.any { it.isLetterOrDigit() }
                is Element -> n.local() !in codeTags && n.local() !in Blocks.opaqueTags && n.childNodes().any(::outside)
                else -> false
            }
            return !outside(leaf)
        }

        fun of(leaf: Element): Segment? {
            if (isCode(leaf)) return null
            // Якщо весь абзац загорнутий в один елемент, мітка для нього не потрібна.
            var host = leaf
            while (true) {
                val kids = host.childNodes().filterNot { it is TextNode && it.isBlank }
                val only = kids.singleOrNull() as? Element ?: break
                if (only.local() in codeTags || only.local() in Blocks.opaqueTags) break
                host = only
            }
            val items = ArrayList<Item>()
            val sb = StringBuilder()
            fun key(e: Element) = e.tagName() + e.attributes().filter { it.key != "id" }.sortedBy { it.key }.joinToString { "${it.key}=${it.value}" }
            fun isTransparent(e: Element) = e.local() in transparent &&
                e.attributes().all { a -> a.key in setOf("id", "lang", "xml:lang", "dir") || a.key == "class" && a.value.trim().lowercase() in setOf("", "kobospan") }
            fun walk(nodes: List<Node>) {
                var i = 0
                while (i < nodes.size) {
                    val n = nodes[i++]
                    if (n is TextNode) { sb.append(escape(n.wholeText.replace(Regex("[\\r\\n\\t ]+"), " "))); continue }
                    if (n !is Element) continue
                    val text = Blocks.hasText(n)
                    when {
                        n.local() in Blocks.opaqueTags || !text -> {
                            if (n.local() == "span" && n.childNodeSize() == 0) continue // якір збережеться за id
                            if (!text && n.local() !in Blocks.opaqueTags && n.local() != "br" && n.childNodes().all { it is TextNode }) {
                                if (Blocks.textContent(n).isNotEmpty()) sb.append(' ')
                                if (n.id().isEmpty() && n.local() != "a") continue
                                if (n.local() == "a" && n.attr("href").isEmpty()) continue
                            }
                            items += Item('x', listOf(n.clone())); sb.append("<x${items.size}/>")
                        }
                        isTransparent(n) -> walk(n.childNodes())
                        n.local() in codeTags -> {
                            items += Item('c', listOf(n.clone()))
                            sb.append("<c${items.size}>").append(escape(Blocks.textContent(n))).append("</c${items.size}>")
                        }
                        else -> {
                            items += Item('g', listOf(n)); val id = items.size
                            sb.append("<g$id>"); walk(n.childNodes())
                            // Сусідні однакові фрагменти (типово для верстки з PDF) об'єднуємо.
                            while (i < nodes.size && (nodes[i] as? Element)?.let { key(it) == key(n) && it.local() != "a" && Blocks.hasText(it) } == true) walk(nodes[i++].childNodes())
                            sb.append("</g$id>")
                        }
                    }
                }
            }
            walk(host.childNodes())
            return Segment(host, sb.toString().trim(), items).takeIf { worthTranslating(it.plain) }
        }

        private val url = Regex("^(https?://|www\\.|[\\w.+-]+@[\\w-]+\\.)\\S+$")
        private fun worthTranslating(s: String) = Regex("\\p{L}{2,}").containsMatchIn(s) && !url.matches(s)
    }
}
