package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.Blocks
import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.byLocal
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.book.local
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.IOException

/** Книга, розкладена по теці: пронумеровані розділи й уроки окремими файлами (збережений сайт, курс, конспект). */
object FolderBook {
    val formats = setOf("html", "htm", "xhtml", "docx", "md", "txt", "rtf")
    /** Окремі книги: коли в теці їх більшість, це добірка, а не одна книга. */
    private val whole = setOf("epub", "fb2", "fb2.zip", "pdf", "djvu", "djv", "mobi", "azw", "azw3", "prc")
    private val number = Regex("^(?:(?:урок|розділ|раздел|глава|частина|часть|модуль|крок|шаг|етап|этап|питання|вопрос|тема|лекці[яї]|лекция|тиждень|неделя|день|chapter|lesson|part|module|step|unit|section|lecture|week|day|question)[ _.-]*)?(\\d{1,3}(?:\\.\\d{1,3})*)(?!\\d)", RegexOption.IGNORE_CASE)
    private val opening = Regex("^(?:вступ|введение|передмова|предисловие|intro|preface|readme|index)", RegexOption.IGNORE_CASE)

    private class Dir(val file: File) { val dirs = LinkedHashMap<String, Dir>(); val files = ArrayList<File>(); var parts = 0; var books = 0 }

    /** Сусідня тека з картинками збереженої сторінки - не частина книги. */
    private fun assets(name: String) = name.endsWith("_files") || name.endsWith(".files")

    /** Теки-книги серед [files] під [root] і їхні частини в порядку читання. Теки з [skip] (сховище, Download, Books...) самі книгами не бувають. */
    fun find(root: File, files: Collection<File>, skip: Set<File>): Map<File, List<File>> {
        val top = Dir(root)
        for (f in files) {
            val ext = Converters.formatOf(f.name); val part = ext in formats; if (!part && ext !in whole) continue
            val names = f.relativeTo(root).path.split(File.separatorChar).dropLast(1); if (names.any(::assets)) continue
            var d = top; val way = arrayListOf(d); for (n in names) { d = d.dirs.getOrPut(n) { Dir(File(d.file, n)) }; way += d }
            if (part) { d.files += f; way.forEach { it.parts++ } } else way.forEach { it.books++ }
        }
        val out = LinkedHashMap<File, List<File>>()
        fun walk(d: Dir) { if (d.file !in skip && isBook(d)) out[d.file] = ordered(d) else d.dirs.values.filter { it.parts > 0 }.forEach(::walk) }
        walk(top); return out
    }

    private fun numbered(d: Dir): Boolean {
        val names = d.files.map { it.name } + d.dirs.values.filter { it.parts > 0 }.map { it.file.name }
        return names.count { number.containsMatchIn(it) } * 10 >= names.size * 6
    }
    private fun isBook(d: Dir): Boolean { val sub = d.dirs.values.filter { it.parts > 0 }; return d.parts >= 3 && d.parts > d.books && numbered(d) && sub.count(::numbered) * 2 >= sub.size }

    private fun ordered(d: Dir): List<File> = children(d.dirs.values.filter { it.parts > 0 }.map { it.file } + d.files) { it in d.files }.flatMap { f -> if (f in d.files) listOf(f) else ordered(d.dirs.getValue(f.name)) }

    /** «2» перед «10», урок перед своїм тестом, вступ на початку, решта без номера в кінці. */
    private fun children(list: List<File>, isFile: (File) -> Boolean): List<File> {
        fun key(f: File) = number.find(f.name)?.groupValues?.get(1)?.split('.')?.map { it.toInt() }
        fun rank(f: File) = if (key(f) != null) 1 else if (opening.containsMatchIn(f.name)) 0 else 2
        return list.sortedWith(Comparator { a, b ->
            val r = rank(a) - rank(b); if (r != 0) return@Comparator r
            val x = key(a).orEmpty(); val y = key(b).orEmpty()
            for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return@Comparator x[i] - y[i]
            if (x.size != y.size) return@Comparator x.size - y.size
            if (isFile(a) != isFile(b)) return@Comparator if (isFile(a)) -1 else 1
            a.name.compareTo(b.name, true)
        })
    }

    private fun title(f: File) = (if (Converters.formatOf(f.name) in formats) f.name.substringBeforeLast('.') else f.name).trim(' ', '_').replace(Regex("\\s+"), " ")

    fun language(parts: List<File>): String? = parts.firstOrNull()?.let { f -> runCatching {
        if (html(f)) page(f).let { d -> d.selectFirst("html")?.attr("lang")?.substringBefore('-')?.ifBlank { null } ?: guessLanguage(d.text()) } else guessLanguage(blocks(f, null).joinToString(" ") { it.text() })
    }.getOrNull() }

    /** Збирає частини в один EPUB: теки стають розділами змісту, а невеликий тест із кількох сторінок - одним розділом. */
    fun convert(dir: File, parts: List<File>, name: String, authors: List<String>, target: File, progress: (Int, Int) -> Unit = { _, _ -> }) {
        if (parts.isEmpty()) throw IOException("У теці немає сторінок книги")
        val tmp = File(target.path + ".part")
        try {
            EpubWriter(tmp.outputStream(), BookMetadata(name, authors, language(parts))).run {
                val bodies = ArrayList<Pair<File, List<Element>>>(); val seen = HashMap<String, Int>(); var pages = 0
                parts.forEachIndexed { i, f ->
                    progress(i, parts.size)
                    // Пошкоджена сторінка не повинна зупиняти всю книгу.
                    val body = try { if (html(f)) listOf(content(f, this).also { b -> pages++; b.getAllElements().mapNotNullTo(HashSet(), ::key).forEach { seen.merge(it, 1, Int::plus) } }) else blocks(f, this) }
                        catch (e: InterruptedException) { throw e } catch (e: Exception) { listOf(Element("body").appendElement("p").text("Не вдалося прочитати: ${f.name}").parent()!!) }
                    bodies += f to body
                }
                val sites = bodies.filter { html(it.first) }.map { it.second.first() }
                val ads = sites.flatMap { p -> ads(p).groupingBy { it.text() }.eachCount().filter { it.value >= 3 }.keys }.groupingBy { it }.eachCount().filter { it.value >= 3 }.keys
                for ((f, list) in bodies) if (!html(f)) list.firstOrNull()?.takeIf { it.selectFirst("h1") == null }?.let { untitle(it, f) } else clean(list.first(), title(f), seen, pages, ads)
                write(dir, bodies)
                finish()
            }
            target.delete(); if (!tmp.renameTo(target)) throw IOException("Не вдалося записати ${target.path}")
        } finally { tmp.delete() }
    }

    private fun EpubWriter.write(dir: File, bodies: List<Pair<File, List<Element>>>) {
        val perDir = bodies.groupBy { it.first.parentFile }; val parents = bodies.mapTo(HashSet()) { it.first.parentFile!!.parentFile }
        val short = perDir.filter { (d, l) -> d != dir && d.parentFile != dir && d !in parents && l.size > 1 && l.sumOf { p -> p.second.sumOf { it.text().length } } < 20_000 }.keys
        fun way(d: File): List<File> = generateSequence(d) { it.parentFile }.takeWhile { it != dir }.toList().asReversed()
        val opened = HashSet<File>(); val merged = HashSet<File>(); var count = 0
        fun next() = "ch%04d.xhtml".format(count + 1)
        fun put(t: String?, body: String, depth: Int) { val n = next(); count++; chapter(null, body, 0, n); if (t != null) navPoint(t, n, depth) }
        fun open(list: List<File>) = list.forEachIndexed { i, d -> if (opened.add(d)) navPoint(title(d), next(), i) }
        for ((f, list) in bodies) {
            val d = f.parentFile!!; val way = way(d)
            if (d in short) {
                if (!merged.add(d)) continue
                open(way.dropLast(1))
                put(title(d), "<h1>${io.github.goropai.chytanka.core.book.esc(title(d))}</h1>" + perDir.getValue(d).joinToString("") { (p, l) -> "<h2>${io.github.goropai.chytanka.core.book.esc(title(p))}</h2>" + l.joinToString("", transform = ::inner) }, way.size - 1)
            } else {
                open(way)
                val head = if (list.any { it.selectFirst("h1") != null }) "" else "<h1>${io.github.goropai.chytanka.core.book.esc(title(f))}</h1>"
                val cur = StringBuilder(head); var first = true
                for (b in list) { if (cur.length > 300_000) { put(title(f).takeIf { first }, cur.toString(), way.size); first = false; cur.clear() }; cur.append(inner(b)) }
                put(title(f).takeIf { first }, cur.toString(), way.size)
            }
        }
    }
    private fun inner(b: Element) = b.childNodes().joinToString("", transform = Converters::xhtml)

    private fun html(f: File) = Converters.formatOf(f.name) in setOf("html", "htm", "xhtml")

    /** Стилі, скрипти й шрифти збережених сторінок займають до 90% файлу, тому вирізаємо їх ще до розбору. */
    private fun page(f: File): org.jsoup.nodes.Document {
        val t = Converters.decode(f.readBytes()); val sb = StringBuilder(); var i = 0
        while (true) {
            val m = heavy.find(t, i) ?: break; sb.append(t, i, m.range.first)
            val end = t.indexOf("</" + m.groupValues[1], m.range.last, ignoreCase = true); i = if (end < 0) t.length else (t.indexOf('>', end) + 1).takeIf { it > 0 } ?: t.length
        }
        return Jsoup.parse(sb.append(t, i, t.length).toString())
    }
    private val heavy = Regex("<(style|script)\\b", RegexOption.IGNORE_CASE)

    /** Основний вміст сторінки без меню, шапки й прихованих частин. */
    private fun content(f: File, out: EpubWriter): Element {
        val doc = page(f)
        doc.select("nav,header,footer,aside,script,style,iframe,object,noscript,template,link,meta,textarea,select,[hidden],.sf-hidden,.katex-html,[role=navigation],[role=toolbar],[role=progressbar],[contenteditable=true]").remove()
        doc.getAllElements().filter { it.attr("style").replace(" ", "").contains("display:none") }.forEach { it.remove() }
        // Розв'язання завдань часто стоять поза <article>, тому беремо весь <main>: повторювані меню прибере порівняння сторінок.
        val root = doc.selectFirst("main,[role=main]") ?: doc.body()
        marks(root)
        root.select("svg").remove()
        Converters.run { out.embed(root, f) }
        return root
    }

    private val good = Regex("(?:^|[ :-])(?:emerald|green|success|correct)|check"); private val bad = Regex("(?:^|[ :-])(?:rose|red|danger|incorrect|wrong)(?:-|$)|lucide-x\\b|cross|close")
    private val tick = Regex("^M(?:9 16\\.17|20 6 ?L?9 17)"); private val blank = setOf("svg", "input")

    /** Правильну відповідь на сторінці показано лише кольором або значком, тож замінюємо їх знаком у тексті. */
    private fun marks(root: Element) {
        fun put(at: Element, s: String) { var e: Element? = at
            while (e != null && e != root) {
                var t: TextNode? = null; var n: Node? = e.nextSibling()
                while (n != null && t == null) { t = if (n is TextNode) n.takeIf { !it.isBlank } else (n as? Element)?.selectFirstText(); n = n.nextSibling() }
                if (t != null) { t.text(s + t.wholeText.trimStart()); return }; e = e.parent()
            } }
        for (i in root.select("input[type=checkbox],input[type=radio]")) put(i, if (i.hasAttr("checked")) "✓ " else "○ ")
        for (svg in root.select("svg")) {
            val icon = svg.parent()?.takeIf { it.text().isBlank() } ?: continue; val row = icon.parent() ?: continue
            // Позначка має сенс лише серед однакових варіантів: галочка біля самого запитання нічого не повідомляє.
            if (row.siblingElements().none { s -> s.local() == row.local() && s.children().firstOrNull()?.let { it.local() == icon.local() && it.text().isBlank() } == true }) continue
            val look = (icon.className() + " " + svg.attr("class")).lowercase(); val path = svg.selectFirst("path,polyline")?.attr("d").orEmpty()
            if (bad.containsMatchIn(look)) put(icon, "✗ ") else if (tick.containsMatchIn(path) || good.containsMatchIn(look)) put(icon, "✓ ")
        }
        root.select("input").remove()
        for (e in root.select("label")) e.tagName("div")
    }
    private fun Element.selectFirstText(): TextNode? { for (n in childNodes()) { if (n is TextNode && !n.isBlank) return n; if (n is Element && n.local() !in blank) n.selectFirstText()?.let { return it } }; return null }

    private val digits = Regex("\\d+"); private val sign = Regex("^[✓✗○] ")
    /** Ознака елемента з власним текстом: однакова на багатьох сторінках у меню, лічильниках, кнопках і підписах сайту. */
    private fun key(e: Element): String? = when {
        e.local() == "img" -> "img ${e.attr("src")}"
        e.local() == "button" -> "button " + e.text()
        e.ownText().isBlank() -> null
        else -> e.local() + " " + e.text().take(200).replace(sign, "").replace(digits, "#")
    }
    /** Реклама сайту: абзац із посиланням, який вставляють у сторінку знову й знову. */
    private fun ads(root: Element) = root.select("p,div").filter { e -> e.text().length in 1..200 && e.selectFirst("a") != null && e.getAllElements().none { it != e && it.local() in setOf("p", "div", "ul", "table", "pre", "button") } }

    private fun clean(root: Element, title: String, seen: Map<String, Int>, pages: Int, ads: Set<String>) {
        ads(root).filter { it.text() in ads }.forEach { it.remove() }
        // Заголовки повторюються й у самому вмісті («Що важливо запам'ятати»), а слово всередині речення - це текст: їх не чіпаємо.
        val extra = root.getAllElements().filter { e ->
            if (e == root || e.local().matches(Regex("h[1-6]|pre|code|table")) || e.parents().any { it.local() in setOf("pre", "table") } && e.local() != "button" || e.local() != "button" && e.parent()?.ownText()?.isBlank() == false) return@filter false
            val n = seen[key(e) ?: return@filter false] ?: 0; n >= 3 && n * 100 >= pages * (if (e.local() == "button") 4 else 25)
        }
        extra.forEach { it.remove() }
        val bare = ContentsFinder.norm(title)
        root.getAllElements().filter { it != root && it.childrenSize() == 0 && ContentsFinder.norm(it.text()) == bare && it.local() != "h1" }.take(1).forEach { it.remove() }
        for (b in root.select("button")) { b.tagName("div"); b.selectFirstText()?.let { n -> if (!Regex("^\\s*[✓✗○•]").containsMatchIn(n.wholeText)) n.text("• " + n.wholeText.trimStart()) } }
        // Мітки, розставлені лише стилями, без пропусків злилися б в одне слово.
        for (e in root.getAllElements()) if ("flex" in e.className() + e.attr("style") && e.ownText().isBlank() && e.childrenSize() > 1 && e.children().all { it.local() == "span" && it.text().isNotBlank() }) e.children().zipWithNext { x, y -> y.before(TextNode(if (x.text().last().isLetterOrDigit()) " · " else " ")) }
        for (e in root.getAllElements()) {
            if (Regex("whitespace-pre|pre-wrap").containsMatchIn(e.className() + e.attr("style")) && e.local() != "pre" && e.parents().none { it.local() == "pre" })
                e.textNodes().filter { "\n" in it.wholeText.trim() }.forEach { t -> t.wholeText.trim().split("\n").forEachIndexed { i, s -> if (i > 0) t.before(Element("br")); t.before(TextNode(s)) }; t.remove() }
            val keep = when (e.local()) { "a" -> listOf("href"); "img" -> listOf("src", "alt"); "td", "th" -> listOf("colspan", "rowspan"); "ol" -> listOf("start"); else -> emptyList() }
            if (e.parents().none { it.local() == "math" } && e.local() != "math") e.attributes().toList().forEach { a -> if (a.key !in keep || a.key == "href" && !a.value.startsWith("http")) e.removeAttr(a.key) }
        }
        root.getAllElements().toList().asReversed().forEach { e -> if (e != root && e.local() !in setOf("br", "hr", "img", "td", "th", "col") && e.childrenSize() == 0 && e.text().isBlank() && e.parents().none { it.local() in setOf("pre", "math") }) e.remove() }
        // Рядки, розділені на сайті лише відступами в стилях, стають абзацами.
        root.getAllElements().filter { e -> e != root && e.local() == "div" && e.text().isNotBlank() && e.parents().none { it.local() in setOf("pre", "table", "p", "li") } && e.getAllElements().none { it != e && Blocks.isBlock(it) } }.forEach { it.tagName("p") }
        while (true) { val e = root.getAllElements().firstOrNull { it != root && it.childrenSize() == 0 && (it.local() == "img" || it.text().isNotBlank() || it.local() == "hr") }?.takeIf { it.local() == "hr" } ?: break; e.remove() }
    }

    /** Документ часто починається власною назвою, яку вже показано заголовком розділу. */
    private fun untitle(b: Element, f: File) { val e = Blocks.leaves(b.ownerDocument() ?: return).firstOrNull() ?: return
        if (ContentsFinder.norm(e.text()).let { it == ContentsFinder.norm(title(f)) || it == ContentsFinder.norm(title(f).replace(number, "").trimStart('.', ')', ' ')) }) e.remove(); b.ownerDocument()?.let(Blocks::unwrap) }

    /** Інші формати проходять через свій перетворювач, а звідти беремо готові розділи й зображення. */
    private fun blocks(f: File, out: EpubWriter?): List<Element> {
        val tmp = File.createTempFile("part", ".epub")
        try {
            Converters.toEpub(f, tmp)
            return EpubBook(tmp).use { b -> b.spine.map { s ->
                val body = Jsoup.parse(b.bytes(s.path)!!.decodeToString()).body()
                for (i in body.select("img[src]")) {
                    val data = out?.let { b.bytes(b.link(s.path, i.attr("src")).first) }
                    if (data == null) i.remove() else i.attr("src", out.image("i${data.contentHashCode().toUInt()}", data))
                }
                body
            } }
        } finally { tmp.delete() }
    }
}
