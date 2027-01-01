package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.HtmlOut
import io.github.goropai.chytanka.core.book.byLocal
import io.github.goropai.chytanka.core.book.esc
import io.github.goropai.chytanka.core.book.openZip
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.book.local
import io.github.goropai.chytanka.core.book.percentDecode
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Зводить текстові формати до EPUB. PDF і DjVu обробляються окремо, бо потребують платформних засобів. */
object Converters {
    val textFormats = setOf("epub", "fb2", "fb2.zip", "docx", "html", "htm", "xhtml", "txt", "md", "rtf", "mobi", "azw", "azw3", "prc")

    /** Формати зі сталими сторінками: їх показуємо сторінками або перетворюємо на текст. */
    val pagedFormats = setOf("pdf", "djvu", "djv")

    fun formatOf(name: String): String {
        val n = name.lowercase()
        return if (n.endsWith(".fb2.zip")) "fb2.zip" else n.substringAfterLast('.', "")
    }

    fun toEpub(source: File, target: File) {
        val tmp = File(target.path + ".part")
        try {
            when (formatOf(source.name)) {
                "epub" -> source.copyTo(tmp, true)
                "fb2" -> Fb2.convert(source.readBytes(), source, tmp)
                "fb2.zip" -> openZip(source).use { z ->
                    val e = z.entries().asSequence().firstOrNull { it.name.endsWith(".fb2", true) } ?: throw IOException("В архіві немає FB2")
                    Fb2.convert(z.getInputStream(e).use { it.readBytes() }, source, tmp)
                }
                "docx" -> Docx.convert(source, tmp)
                "html", "htm", "xhtml" -> html(Jsoup.parse(source.readBytes().inputStream(), null, ""), source, tmp)
                "txt" -> text(decode(source.readBytes()), source, tmp)
                "md" -> markdown(decode(source.readBytes()), source, tmp)
                "rtf" -> Rtf.convert(source.readBytes(), source, tmp)
                "mobi", "azw", "azw3", "prc" -> Mobi.convert(source, tmp)
                else -> throw IOException("Формат не підтримується: ${source.name}")
            }
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("Не вдалося записати ${target.path}")
        } finally {
            tmp.delete()
        }
    }

    fun decode(data: ByteArray): String {
        if (data.size >= 3 && data[0] == 0xEF.toByte() && data[1] == 0xBB.toByte()) return String(data, 3, data.size - 3, Charsets.UTF_8)
        if (data.size >= 2 && data[0] == 0xFF.toByte() && data[1] == 0xFE.toByte()) return String(data, Charsets.UTF_16LE).drop(1)
        if (data.size >= 2 && data[0] == 0xFE.toByte() && data[1] == 0xFF.toByte()) return String(data, Charsets.UTF_16BE).drop(1)
        return runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        }.getOrElse { String(data, Charset.forName("windows-1251")) }
    }

    private val chapterLine = Regex("^(глава|розділ|частина|часть|chapter|part|пролог|епілог|эпилог|prologue|epilogue)(\\s.{0,80})?$", RegexOption.IGNORE_CASE)

    fun text(text: String, source: File, out: File) {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        // Якщо абзаци розділені порожніми рядками, рядки всередині абзацу з'єднуємо.
        val blank = lines.count { it.isBlank() }
        val joined = blank > lines.size / 8 && lines.any { it.length in 50..90 }
        val paras = ArrayList<String>()
        if (joined) {
            val cur = StringBuilder()
            for (l in lines + "") if (l.isBlank()) { if (cur.isNotEmpty()) paras += cur.toString(); cur.clear() } else {
                if (cur.isNotEmpty()) cur.append(' '); cur.append(l.trim())
            }
        } else lines.filter { it.isNotBlank() }.mapTo(paras) { it.trim() }
        EpubWriter(out.outputStream(), BookMetadata(source.nameWithoutExtension, language = guessLanguage(text))).run {
            val (listed, names) = contents(paras)
            sections(paras.mapIndexed { i, it -> if (i in listed) "toc" to esc(it) else if (chapterLine.matches(it) || ContentsFinder.norm(it) in names) "h2" to esc(it) else "p" to esc(it) })
            finish()
        }
    }

    /** Зміст на початку тексту: рядки після слова «Зміст», які далі повторюються як назви розділів. */
    private fun contents(paras: List<String>): Pair<IntRange, Set<String>> {
        val none = IntRange.EMPTY to emptySet<String>()
        val at = paras.withIndex().firstOrNull { (i, t) -> ContentsFinder.isTitle(t) && i < 200 }?.index ?: return none
        fun key(s: String) = ContentsFinder.norm(s.replace(Regex("[\\s.…·]*\\d{1,4}\\s*$"), "").ifBlank { s })
        val count = HashMap<String, Int>(); paras.drop(at + 1).forEach { if (it.length < 200) count.merge(ContentsFinder.norm(it), 1, Int::plus) }
        val names = LinkedHashSet<String>(); var last = at; var misses = 0
        for (i in at + 1 until minOf(paras.size, at + 600)) {
            val k = key(paras[i]); if (k in names) break
            val same = k == ContentsFinder.norm(paras[i])
            if (k.isNotEmpty() && paras[i].length < 200 && (count[k] ?: 0) >= (if (same) 2 else 1)) { names += k; last = i; misses = 0 } else if (++misses > 2) break
        }
        return if (names.size < 3) none else at..last to names
    }

    fun markdown(text: String, source: File, out: File) {
        val blocks = ArrayList<Pair<String, String>>()
        val para = StringBuilder(); val code = StringBuilder(); var inCode = false
        fun flush() { if (para.isNotBlank()) blocks += "p" to mdInline(para.toString().trim()); para.clear() }
        for (l in text.replace("\r\n", "\n").split('\n')) {
            val t = l.trim()
            when {
                t.startsWith("```") -> { if (inCode) { blocks += "pre" to esc(code.toString()); code.clear() } else flush(); inCode = !inCode }
                inCode -> code.append(l).append('\n')
                t.isEmpty() -> flush()
                t.startsWith("#") && t.trimStart('#').startsWith(" ") -> {
                    flush(); blocks += "h${t.takeWhile { it == '#' }.length.coerceAtMost(6)}" to mdInline(t.trimStart('#').trim())
                }
                t.matches(Regex("([-*+]|\\d+[.)])\\s+.*")) -> { flush(); blocks += "p" to "• " + mdInline(t.replace(Regex("^([-*+]|\\d+[.)])\\s+"), "")) }
                t.startsWith(">") -> { flush(); blocks += "blockquote" to mdInline(t.trimStart('>', ' ')) }
                else -> para.append(l.trim()).append(' ')
            }
        }
        flush(); if (code.isNotEmpty()) blocks += "pre" to esc(code.toString())
        val title = blocks.firstOrNull { it.first == "h1" }?.second?.let { Jsoup.parse(it).text() } ?: source.nameWithoutExtension
        EpubWriter(out.outputStream(), BookMetadata(title, language = guessLanguage(text))).run { sections(blocks); finish() }
    }

    private fun mdInline(s: String) = esc(s)
        .replace(Regex("`([^`]+)`"), "<code>$1</code>")
        .replace(Regex("\\*\\*([^*]+)\\*\\*"), "<b>$1</b>")
        .replace(Regex("(?<![\\w*])\\*([^*]+)\\*(?![\\w*])"), "<i>$1</i>")
        .replace(Regex("!?\\[([^]]*)]\\((https?:[^)\\s]+)\\)"), "<a href=\"$2\">$1</a>")

    /** Окремий HTML: локальні зображення з диска й data: вбудовуються в книгу. */
    fun html(doc: Document, source: File?, out: File, title: String? = null) {
        val name = title ?: doc.title().ifBlank { source?.nameWithoutExtension ?: "Документ" }
        EpubWriter(out.outputStream(), BookMetadata(name, language = doc.selectFirst("html")?.attr("lang")?.ifBlank { null } ?: guessLanguage(doc.text()))).run {
            doc.select("script,iframe,object,noscript,link,meta,form,button,input,style").remove()
            embed(doc, source)
            splitHtml(doc.body(), name)
            finish()
        }
    }

    /** Переносить картинки документа в книгу; недоступні прибирає. */
    fun EpubWriter.embed(doc: Element, source: File?) {
        for (img in doc.select("img[src]")) {
            val src = img.attr("src")
            val data = runCatching {
                if (src.startsWith("data:")) java.util.Base64.getMimeDecoder().decode(src.substringAfter(','))
                else if (":" in src || source == null) null
                else {
                    // Лише файли поруч із документом: «../../» назовні не виходить.
                    val root = source.absoluteFile.parentFile.canonicalFile
                    File(root, percentDecode(src.substringBefore('?'))).canonicalFile
                        .takeIf { it.isFile && it.startsWith(root) && it.length() < 40_000_000 }?.readBytes()
                }
            }.getOrNull()
            if (data == null || EpubWriter.sniffImage(data) == null) img.remove()
            else { val href = image("i${data.contentHashCode().toUInt()}", data); img.clearAttributes().attr("src", href).attr("alt", "") }
        }
    }

    /** Ділить довгий документ на розділи за h1/h2. */
    fun EpubWriter.splitHtml(body: Element, title: String) {
        var root = body
        while (root.children().size == 1 && root.ownText().isBlank() && root.child(0).local() in setOf("div", "main", "article", "section")) root = root.child(0)
        val cur = StringBuilder(); var head: String? = null; var depth = 0; var any = false
        fun flush() {
            if (cur.isNotBlank()) { chapter(head ?: title.takeIf { !any }, cur.toString(), depth); any = true }
            cur.clear()
        }
        for (n in root.childNodes().toList()) {
            val h = (n as? Element)?.takeIf { it.local() == "h1" || it.local() == "h2" }
            if (h != null && h.text().isNotBlank()) {
                if (cur.length > 200) flush()
                if (cur.isEmpty() || head == null) { head = h.text(); depth = if (h.local() == "h1") 0 else 1 }
            }
            cur.append(xhtml(n))
        }
        flush()
    }

    fun xhtml(n: Node): String {
        val d = Document("").apply { outputSettings().prettyPrint(false).syntax(Document.OutputSettings.Syntax.xml).escapeMode(org.jsoup.nodes.Entities.EscapeMode.xhtml) }
        d.appendChild(n.clone())
        return d.html()
    }

    /** Блоки (тег, внутрішній XHTML) → розділи за заголовками першого й другого рівня. */
    fun EpubWriter.sections(blocks: List<Pair<String, String>>) {
        val cur = StringBuilder(); var title: String? = null; var depth = 0; var bodies = 0
        fun flush() { if (cur.isNotEmpty()) chapter(title, cur.toString(), depth); cur.clear(); bodies = 0; title = null }
        val listed = StringBuilder()
        fun list() { if (listed.isNotEmpty()) { chapter(null, listed.toString(), 0, "toc0001.xhtml"); listed.clear() } }
        for ((tag, inner) in blocks) {
            // Друкований зміст - в окремий файл, який читалка типово не показує.
            if (tag == "toc") { flush(); listed.append("<p>$inner</p>"); continue }
            list()
            val split = tag == "h1" || tag == "h2"
            if ((split && bodies > 0) || cur.length > 400_000) flush()
            if (split && title == null) { title = Jsoup.parse(inner).text().take(200); depth = if (tag == "h1") 0 else 1 }
            if (!split) bodies++
            cur.append(if (tag.isEmpty()) inner else "<$tag>$inner</$tag>")
        }
        list()
        flush()
    }
}

internal object Fb2 {
    fun convert(data: ByteArray, source: File, out: File) {
        val doc = io.github.goropai.chytanka.core.book.parseXml(data)
        val info = doc.byLocal("title-info").firstOrNull()
        fun one(n: String) = info?.byLocal(n)?.firstOrNull()?.text()?.trim()?.ifEmpty { null }
        val seq = info?.byLocal("sequence")?.firstOrNull()
        val meta = BookMetadata(
            title = one("book-title") ?: source.name.substringBeforeLast(".fb2", source.nameWithoutExtension),
            authors = info?.children().orEmpty().filter { it.local() == "author" }.map { a ->
                listOf("first-name", "middle-name", "last-name").mapNotNull { n -> a.byLocal(n).firstOrNull()?.text()?.ifBlank { null } }
                    .joinToString(" ").ifBlank { a.text() }
            }.filter { it.isNotBlank() },
            language = one("lang") ?: guessLanguage(doc.byLocal("body").firstOrNull()?.text().orEmpty()),
            series = seq?.attr("name")?.ifBlank { null }, seriesIndex = seq?.attr("number")?.ifBlank { null },
            description = one("annotation"),
        )
        EpubWriter(out.outputStream(), meta).run {
            val hrefs = HashMap<String, String>()
            val coverId = info?.byLocal("coverpage")?.firstOrNull()?.byLocal("image")?.firstOrNull()?.let(::href)
            for (b in doc.byLocal("binary")) {
                val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(b.wholeText()) }.getOrNull() ?: continue
                if (bytes.isNotEmpty()) hrefs[b.attr("id")] = image(b.attr("id"), bytes, b.attr("id") == coverId)
                b.empty()
            }
            hrefs[coverId]?.let { chapter(null, """<p class="center"><img src="$it" alt=""/></p>""") }
            // Спершу визначаємо, у якому файлі опиниться кожен id, щоб працювали виноски.
            val parts = ArrayList<Pair<Element, Int>>()
            for (body in doc.byLocal("body")) {
                fun split(e: Element, depth: Int) {
                    val subs = e.children().filter { it.local() == "section" }
                    if (depth < 2 && subs.isNotEmpty() && (e.local() == "body" || e.text().length > 30_000)) {
                        val own = Element("section")
                        e.childNodes().filter { it !in subs }.forEach { own.appendChild(it.clone()) }
                        if (e.hasAttr("id")) own.attr("id", e.attr("id"))
                        if (own.text().isNotBlank() || own.byLocal("image").isNotEmpty()) parts += own to depth
                        subs.forEach { split(it, depth + 1) }
                    } else parts += e to depth
                }
                split(body, 0)
            }
            val base = if (hrefs[coverId] != null) 2 else 1
            val fileOf = HashMap<String, String>()
            parts.forEachIndexed { i, (e, _) -> e.getAllElements().forEach { if (it.hasAttr("id")) fileOf[it.attr("id")] = "ch%04d.xhtml".format(base + i) } }
            for ((e, depth) in parts) {
                val title = e.children().firstOrNull { it.local() == "title" }?.text()?.take(200)
                chapter(title, buildString { render(e, this, 1 + depth, hrefs, fileOf) }.ifBlank { "<p></p>" }, (depth - 1).coerceAtLeast(0))
            }
            finish()
        }
    }

    private fun href(e: Element) = e.attributes().firstOrNull { it.key.substringAfterLast(':') == "href" }?.value?.removePrefix("#")

    private fun render(n: Node, sb: StringBuilder, level: Int, images: Map<String, String>, files: Map<String, String>) {
        if (n is TextNode) { sb.append(esc(n.wholeText)); return }
        if (n !is Element) return
        val id = if (n.hasAttr("id")) " id=\"${esc(n.attr("id"))}\"" else ""
        fun kids(l: Int = level) = n.childNodes().forEach { render(it, sb, l, images, files) }
        fun wrap(tag: String, cls: String = "", l: Int = level) {
            sb.append("<$tag$id${if (cls.isEmpty()) "" else " class=\"$cls\""}>"); kids(l); sb.append("</$tag>")
        }
        when (n.local()) {
            "body" -> kids()
            "section" -> wrap("div", l = level + 1)
            "title" -> {
                val h = "h${level.coerceIn(1, 6)}"
                sb.append("<$h$id>")
                n.children().forEachIndexed { i, p -> if (i > 0) sb.append("<br/>"); p.childNodes().forEach { render(it, sb, level, images, files) } }
                sb.append("</$h>")
            }
            "subtitle" -> wrap("h${(level + 1).coerceIn(2, 6)}")
            "p" -> wrap("p")
            "v" -> wrap("p", "v")
            "empty-line" -> sb.append("<p>\u00A0</p>")
            "strong" -> wrap("strong"); "emphasis" -> wrap("em"); "strikethrough" -> wrap("s")
            "sub" -> wrap("sub"); "sup" -> wrap("sup"); "code" -> wrap("code")
            "epigraph" -> wrap("div", "epigraph"); "cite" -> wrap("blockquote"); "poem" -> wrap("div", "verse"); "stanza" -> wrap("div", "stanza")
            "text-author" -> wrap("p", "author"); "annotation" -> wrap("div")
            "table" -> wrap("table"); "tr" -> wrap("tr"); "td" -> wrap("td"); "th" -> wrap("th")
            "a" -> {
                val target = href(n).orEmpty()
                val h = files[target]?.let { "$it#$target" } ?: target.takeIf { it.startsWith("http") }
                if (h != null) { sb.append("<a href=\"${esc(h)}\"${if (n.attr("type") == "note") " epub:type=\"noteref\"" else ""}>"); kids(); sb.append("</a>") } else kids()
            }
            "image" -> images[href(n)]?.let { sb.append("<img src=\"$it\" alt=\"\"/>") }
            "binary", "stylesheet", "description" -> Unit
            else -> kids()
        }
    }
}

internal object Docx {
    fun convert(source: File, out: File) = openZip(source).use { zip ->
        fun xml(name: String) = zip.getEntry(name)?.let { e -> io.github.goropai.chytanka.core.book.parseXml(zip.getInputStream(e).use { it.readBytes() }) }
        val doc = xml("word/document.xml") ?: throw IOException("Це не DOCX: ${source.name}")
        val rels = xml("word/_rels/document.xml.rels")?.byLocal("relationship").orEmpty().associate { it.attr("Id") to it.attr("Target") }
        val core = xml("docProps/core.xml")
        val styles = xml("word/styles.xml")?.byLocal("style").orEmpty().associateBy { it.attr("w:styleId") }
        fun heading(p: Element): Int {
            fun level(e: Element?) = e?.byLocal("outlinelvl")?.firstOrNull()?.attr("w:val")?.toIntOrNull()?.takeIf { it in 0..5 }?.plus(1)
            level(p)?.let { return it }
            var id = p.byLocal("pstyle").firstOrNull()?.attr("w:val")
            repeat(6) {
                val s = styles[id] ?: return 0
                val name = s.byLocal("name").firstOrNull()?.attr("w:val").orEmpty().lowercase()
                if (name == "title") return 1
                Regex("heading (\\d)").find(name)?.let { return it.groupValues[1].toInt().coerceIn(1, 6) }
                level(s)?.let { return it }
                id = s.byLocal("basedon").firstOrNull()?.attr("w:val")
            }
            return 0
        }
        val meta = BookMetadata(
            core?.byLocal("title")?.firstOrNull()?.text()?.ifBlank { null } ?: source.nameWithoutExtension,
            listOfNotNull(core?.byLocal("creator")?.firstOrNull()?.text()?.ifBlank { null }),
            guessLanguage(doc.text()),
        )
        EpubWriter(out.outputStream(), meta).run {
            fun runs(e: Element, sb: StringBuilder) {
                for (c in e.children()) when (c.local()) {
                    "r" -> {
                        val pr = c.children().firstOrNull { it.local() == "rpr" }
                        fun on(n: String) = pr?.children()?.firstOrNull { it.local() == n }?.let { it.attr("w:val") !in setOf("0", "false", "none") } == true
                        val font = pr?.byLocal("rfonts")?.firstOrNull()?.attr("w:ascii").orEmpty()
                        val vert = pr?.byLocal("vertalign")?.firstOrNull()?.attr("w:val")
                        val tags = buildList {
                            if (on("b")) add("b"); if (on("i")) add("i"); if (on("u")) add("u"); if (on("strike")) add("s")
                            if (vert == "superscript") add("sup"); if (vert == "subscript") add("sub")
                            if (font.contains("mono", true) || font.contains("courier", true) || font.contains("consolas", true)) add("code")
                        }
                        val inner = StringBuilder()
                        for (x in c.children()) when (x.local()) {
                            "t" -> inner.append(esc(x.wholeText()))
                            "tab" -> inner.append(' ')
                            "br", "cr" -> if (x.attr("w:type") != "page") inner.append("<br/>")
                            "nobreakhyphen" -> inner.append('\u2011')
                            "drawing", "pict", "object", "alternatecontent" -> {
                                val id = x.byLocal("blip").firstOrNull()?.attr("r:embed") ?: x.byLocal("imagedata").firstOrNull()?.attr("r:id")
                                val path = rels[id]?.let { if (it.startsWith("/")) it.drop(1) else io.github.goropai.chytanka.core.book.resolve("word/document.xml", it).first }
                                val data = path?.let { zip.getEntry(it) }?.let { e2 -> zip.getInputStream(e2).use { it.readBytes() } }
                                if (data != null && EpubWriter.sniffImage(data) != null) inner.append("<img src=\"${image(path.substringAfterLast('/'), data)}\" alt=\"\"/>")
                            }
                        }
                        if (inner.isNotEmpty()) { tags.forEach { sb.append("<$it>") }; sb.append(inner); tags.asReversed().forEach { sb.append("</$it>") } }
                    }
                    "hyperlink" -> {
                        val h = rels[c.attr("r:id")]?.takeIf { it.startsWith("http") }
                        if (h != null) sb.append("<a href=\"${esc(h)}\">"); runs(c, sb); if (h != null) sb.append("</a>")
                    }
                    "ins", "smarttag", "sdt", "sdtcontent", "fldsimple" -> runs(c, sb)
                }
            }
            val blocks = ArrayList<Pair<String, String>>()
            fun para(p: Element): Pair<String, String> {
                val inner = buildString { runs(p, this) }.replace(Regex("</(b|i|u|s|code)><\\1>"), "")
                val h = heading(p)
                return when {
                    h > 0 && inner.contains(Regex("[^\\s<>]")) -> "h$h" to inner
                    p.byLocal("numpr").isNotEmpty() -> "p" to "• $inner"
                    else -> "p" to inner
                }
            }
            fun table(t: Element): String = buildString {
                append("<table>")
                for (r in t.children().filter { it.local() == "tr" }) {
                    append("<tr>")
                    for (c in r.children().filter { it.local() == "tc" }) {
                        val span = c.byLocal("gridspan").firstOrNull()?.attr("w:val")?.toIntOrNull()
                        append(if (span != null && span > 1) "<td colspan=\"$span\">" else "<td>")
                        for (x in c.children()) when (x.local()) { "p" -> append("<p>${para(x).second}</p>"); "tbl" -> append(table(x)) }
                        append("</td>")
                    }
                    append("</tr>")
                }
                append("</table>")
            }
            // Автоматичний зміст Word: у книзі його замінює розділ «Зміст», побудований із тих самих заголовків.
            fun listed(p: Element) = styles[p.byLocal("pstyle").firstOrNull()?.attr("w:val")]?.byLocal("name")?.firstOrNull()?.attr("w:val").orEmpty().lowercase().let { Regex("toc (\\d|heading)").matches(it) }
            val headed = doc.byLocal("p").count { !listed(it) && heading(it) > 0 } >= 2
            fun walk(e: Element) {
                for (c in e.children()) when (c.local()) {
                    "p" -> if (headed && listed(c)) para(c).second.let { if (it.isNotBlank()) blocks += "toc" to it } else para(c).let { if (it.second.isNotBlank()) blocks += it }
                    "tbl" -> blocks += "" to table(c)
                    "sdt", "sdtcontent", "ins" -> walk(c)
                }
            }
            walk(doc.byLocal("body").first())
            Converters.run { sections(blocks) }
            finish()
        }
    }
}
