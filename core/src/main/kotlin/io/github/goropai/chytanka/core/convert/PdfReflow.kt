package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.AboutBook
import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.esc
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

class PdfLine(val text: String, val x: Float, val y: Float, val right: Float, val size: Float, val bold: Boolean, val mono: Boolean)
class PdfImage(val data: ByteArray, val y: Float)
/** Готовий блок сторінки, яку прочитав ШІ. type: heading, text, image; [open] - продовження абзацу з попередньої сторінки. */
class PdfBlock(val type: String, val html: String, val level: Int, val open: Boolean, val data: ByteArray?)
class PdfPageText(val lines: List<PdfLine>, val images: List<PdfImage>, val width: Float, val height: Float, val blocks: List<PdfBlock>? = null)
/** Сторінки - лише зображення: спершу їх треба розпізнати. */
class NoTextLayer : IOException("У книзі немає текстового шару: це скановані сторінки. Спершу розпізнайте текст: меню книги → «Розпізнати текст».")
/** Пункт закладок PDF: назва, номер сторінки з нуля, рівень і, якщо відомо, відстань від верху сторінки. */
class PdfOutline(val title: String, val page: Int, val depth: Int, val y: Float? = null)

/** Відновлює абзаци, заголовки й код із рядків PDF та складає з них EPUB. */
class PdfReflow(private val pages: List<PdfPageText>, private val outline: List<PdfOutline>, private val meta: BookMetadata, private val scanned: Boolean = false) {
    private sealed class Item {
        class Para(val sb: StringBuilder, val size: Float, var bold: Boolean, val page: Int, var last: PdfLine, var lines: Int = 1) : Item()
        class Code(val sb: StringBuilder, val left: Float, var last: PdfLine, val page: Int) : Item()
        class Image(val data: ByteArray, val page: Int) : Item()
        class PageMark(val page: Int) : Item()
        /** Рядки друкованого змісту: окремий файл, який читалка типово не показує. */
        class Printed(val html: String) : Item()
        class Ready(var html: String, val level: Int, val page: Int) : Item()
    }

    /** Розмір основного тексту. */
    private val body = pages.flatMap { it.lines }.filter { !it.mono }.groupBy { (it.size * 2).roundToInt() }.maxByOrNull { (_, l) -> l.sumOf { it.text.length } }?.key?.div(2f) ?: 10f

    fun write(out: File) {
        val chars = pages.sumOf { p -> p.lines.sumOf { it.text.length } }
        if (chars < pages.size * 20 && pages.none { it.blocks != null }) { if (scanned) throw IOException("На сторінках не знайдено тексту") else throw NoTextLayer() }
        val noise = runningHeads()
        val printed = ContentsFinder.find(pages.map { p -> p.blocks?.flatMap(::pieces) ?: p.lines.filter { it.text.isNotBlank() }.map { ContentsRow(it.text, it.x, it.size, it) } })
        val hidden = printed?.drop.orEmpty()
        val items = ArrayList<Item>()
        pages.forEachIndexed { n, page ->
            items += Item.PageMark(n)
            if (page.blocks != null) { page.blocks.forEach { if (it in hidden) items += Item.Printed(it.html) else ready(items, it, n) }; return@forEachIndexed }
            val lines = restored(page.lines.filter { it.text.isNotBlank() && it !in hidden && !isNoise(it, page, noise) }, n)
            val leading = median(lines.zipWithNext { a, b -> b.y - a.y }.filter { it > 0 && it < 40 }) ?: (body * 1.25f)
            val right = lines.filter { it.size in body * .9f..body * 1.1f }.map { it.right }.sorted().let { if (it.isEmpty()) page.width else it[(it.size * .9).toInt().coerceAtMost(it.size - 1)] }
            val columns = lines.groupBy { it.x.roundToInt() }
            // Зміст стоїть там само, де й у книзі: між рядками до нього та після нього.
            val shown = page.lines.filter { it in hidden && it.text.any(Char::isLetter) }; var listed = shown.isEmpty()
            fun list() { if (listed) return; listed = true; items += Item.Printed(shown.joinToString("") { l -> if (ContentsFinder.isTitle(l.text)) "<h1>${esc(l.text.trim())}</h1>" else "<p>${esc(dots(l.text.trim().replace('\uFFFD', '.')))}</p>" }) }
            val order = page.lines.withIndex().associate { it.value to it.index }; val start = shown.firstOrNull()?.let { order[it] } ?: 0
            val pending = page.images.filter { lines.isNotEmpty() || printed == null || n !in printed.pages }.sortedBy { it.y }.toMutableList()
            for (l in lines) {
                if ((order[l] ?: -1) > start) list()
                while (pending.isNotEmpty() && pending[0].y <= l.y) items += Item.Image(pending.removeAt(0).data, n)
                add(items, l, n, leading, right, columns)
            }
            list()
            pending.forEach { items += Item.Image(it.data, n) }
        }
        emit(items, body, out, printed?.entries.orEmpty())
    }

    /** Деякі видавництва кладуть заголовки в PDF без тексту: на сторінці їх видно, а прочитати не можна. Назву й місце беремо із закладок. */
    private fun restored(lines: List<PdfLine>, n: Int): List<PdfLine> {
        val here = outline.filter { it.page == n && it.y != null }; if (here.isEmpty() || lines.isEmpty()) return lines
        val out = lines.toMutableList(); val texts = lines.map { ContentsFinder.norm(it.text) }
        for (o in here) {
            val t = ContentsFinder.norm(o.title); val y = o.y!!; if (t.length < 3) continue
            // Із заголовка прочиталася лише частина, набрана іншим шрифтом: «BeanFactory» замість «Beans and BeanFactory».
            val bits = lines.filter { l -> l.size > body * 1.05f && ContentsFinder.norm(l.text).let { it.length > 2 && it in t } }
            val bit = bits.filter { it.y > y + 2 && it.y < y + body * 2.6f }
            if (bit.isNotEmpty() && bits.sumOf { ContentsFinder.norm(it.text).length } < t.length * .85f && bit[0] in out) {
                val b = bit[0]; out[out.indexOf(b)] = PdfLine(o.title, lines.minOf { it.x }, b.y, b.right, b.size, true, false); out.removeAll(bit.drop(1).toSet()); continue
            }
            if (texts.any { it == t || it.length > 3 && it.length >= t.length / 4 && t.startsWith(it) || t.length > 5 && it.startsWith(t) && it.length < t.length + 8 }) continue
            val near = lines.filter { it.y > y + 6 }.minByOrNull { it.y }
            // Над наступним рядком має бути порожнє місце заввишки із заголовок, а сам він не заголовок.
            if (near != null && (near.y - y < body * 1.7f || near.size > body * 1.15f && near.y - y < 60)) continue
            if (lines.any { it.y > y + 6 && it.y < y + body * 1.7f }) continue
            val at = if (near == null) out.size else out.indexOf(near); val x = near?.x ?: lines.minOf { it.x }
            out.add(at, PdfLine(o.title, x, y + body * 1.6f, x + o.title.length * body * .8f, body * 1.6f, bold = true, mono = false))
        }
        return out
    }

    /** Пункти змісту в блоці від ШІ: абзаци, рядки списку й таблиці. */
    private fun pieces(b: PdfBlock): List<ContentsRow> {
        val doc = org.jsoup.Jsoup.parseBodyFragment(b.html).body(); doc.select("br").forEach { it.after("\n") }
        val rows = doc.select("tr, li, p").filter { e -> e.select("tr, li, p").size == 1 }.ifEmpty { listOf(doc) }
        return rows.flatMap { e -> (if (e.normalName() == "tr") e.children().joinToString("  ") { it.text() } else e.wholeText()).split('\n').map { t -> ContentsRow(t.trim(), 20f * e.parents().count { it.normalName() in setOf("ul", "ol") }, 10f, b) } }.filter { it.text.isNotEmpty() }
    }

    private fun ready(items: MutableList<Item>, b: PdfBlock, page: Int) {
        if (b.type == "image") { b.data?.let { items += Item.Image(it, page) }; return }
        val prev = items.lastOrNull { it !is Item.PageMark && it !is Item.Image }
        if (b.open && b.html.startsWith("<p>") && prev is Item.Ready && prev.level == 0 && prev.page >= page - 1 && prev.html.endsWith("</p>")) {
            val head = prev.html.removeSuffix("</p>").trimEnd(); val tail = b.html.removePrefix("<p>").trimStart()
            prev.html = if (head.endsWith("-") && head.getOrNull(head.length - 2)?.isLetter() == true && tail.firstOrNull()?.isLowerCase() == true) head.dropLast(1) + tail else "$head $tail"
        } else items += Item.Ready(b.html, if (b.type == "heading") b.level.coerceIn(1, 5) else 0, page)
    }

    private fun add(items: MutableList<Item>, l: PdfLine, page: Int, leading: Float, right: Float, columns: Map<Int, List<PdfLine>>) {
        val prev = items.lastOrNull { it !is Item.PageMark && it !is Item.Image }
        val adjacent = items.lastOrNull().let { it === prev }
        if (l.mono) {
            if (prev is Item.Code && adjacent && prev.page == page) {
                if (l.y - prev.last.y > leading * 1.8f) prev.sb.append('\n')
                prev.sb.append('\n').append(indent(l, prev.left)).append(l.text.trimEnd()); prev.last = l
            } else items += Item.Code(StringBuilder(l.text.trimEnd()), l.x, l, page)
            return
        }
        if (prev is Item.Para && continues(prev, l, page, leading, right, adjacent) && !(prev.page == page && broken(prev.last, l, right, columns))) {
            val s = prev.sb
            if (s.endsWith("-") && s.length > 1 && s[s.length - 2].isLetter() && l.text.first().isLowerCase()) s.setLength(s.length - 1)
            else if (s.endsWith("\u00AD")) s.setLength(s.length - 1)
            else s.append(' ')
            s.append(l.text.trim()); prev.last = l; prev.lines++; if (!l.bold) prev.bold = false
            return
        }
        items += Item.Para(StringBuilder(l.text.trim()), l.size, l.bold, page, l)
    }

    private fun continues(p: Item.Para, l: PdfLine, page: Int, leading: Float, right: Float, adjacent: Boolean): Boolean {
        // У скані жирний початок абзацу міряється трохи більшим; рядок, що дійшов до краю чи обірвався переносом, має продовження.
        if (scanned && adjacent && p.page == page && abs(p.size - l.size) < body * .3f && l.size < body * 1.15f && l.text.first().isLowerCase() && l.y - p.last.y in 0f..maxOf(leading, l.size * 1.3f) * 1.45f &&
            (p.sb.last() == '-' || p.last.right > right - l.size * 6)) return true
        if (abs(p.size - l.size) > .6f) return false
        // Жирний початок пункту («Назва: пояснення…») робить жирним увесь перший рядок; якщо він дійшов до краю, далі той самий абзац.
        val lead = p.lines == 1 && p.bold && !l.bold && p.size < body * 1.1f && p.last.right > right - l.size * 9 && p.sb.last() !in ".!?" && (bullet.containsMatchIn(p.sb) || l.text.first().isLowerCase())
        if (p.bold != l.bold && (p.lines == 1 || l.bold) && !lead) return false
        if (bullet.containsMatchIn(l.text) || contents.containsMatchIn(p.last.text)) return false
        val end = p.sb.last()
        val open = end !in ".!?:;…»”\"" && (l.text.first().isLowerCase() || end == '-' || end == ',')
        if (p.page != page || !adjacent) return open && p.page >= page - 1
        val gap = l.y - p.last.y
        if (gap < -leading) return open // наступна колонка
        if (gap > maxOf(leading, l.size * 1.3f) * 1.45f) return false
        if (l.x > p.last.x + l.size * .8f && l.x < p.last.x + l.size * 5 && p.lines > 1) return false // абзацний відступ
        if (p.last.right < right - l.size * 6 && end in ".!?:…»”") return false
        return true
    }

    /** Рядок обірвано навмисно (пункт списку, вірш), якщо наступне слово вмістилося б у колонку. */
    private fun broken(a: PdfLine, b: PdfLine, right: Float, columns: Map<Int, List<PdfLine>>): Boolean {
        if (abs(a.size - body) > body * .1f || b.y <= a.y || a.text.trimEnd().last() in "-\u00AD") return false
        // Мала літера без крапки перед нею - майже завжди продовження фрази у клітинці чи підписі.
        if (b.text.trim().first().isLowerCase() && a.text.trimEnd().last() !in ".!?;") return false
        val x = a.x.roundToInt()
        val same = (x - 1..x + 1).flatMap { columns[it].orEmpty() }.filter { abs(it.size - a.size) < .6f }
        // Кілька рядків з однаковим правим краєм - це вузька колонка, а не список.
        if (same.count { it.text.trimEnd().last() !in ".!?" && abs(it.right - a.right) < a.size * .15f } >= 3) return false
        val word = b.text.trim().substringBefore(' ').length * a.size * .55f
        if (same.size >= 6) { val edge = same.map { it.right }.sorted().let { it[(it.size * .9).toInt().coerceAtMost(it.size - 1)] }; if (a.right + word + a.size * 2 < edge) return true }
        return a.right - a.x < (right - a.x) * .5f
    }

    private fun indent(l: PdfLine, left: Float) = " ".repeat(((l.x - left) / (l.size * .6f)).roundToInt().coerceIn(0, 60))

    private fun key(s: String) = s.replace(Regex("\\d+|\\b[ivxlc]+\\b"), "#").replace(Regex("\\s+"), " ").trim().lowercase()

    /** У великому шрифті різні номери означають різні розділи: «Розділ 1» і «Розділ 2» не колонтитул. */
    private fun key(l: PdfLine, p: PdfPageText) = if ((l.size > body * 1.18f || scanned && l.bold && l.size > body * 1.04f) && l.y < p.height / 2 && l.text.trim().first().isLetter() && !l.text.contains("www")) l.text.trim().lowercase() else key(l.text)

    /** Колонтитули: рядок біля краю, що повторюється на кількох сторінках. */
    private fun runningHeads(): Set<String> = pages.flatMap { p -> p.lines.filter { edge(it, p) }.map { key(it, p) }.distinct() }
        .groupingBy { it }.eachCount().filter { it.value >= 3 && it.key.length < 120 }.keys

    private fun edge(l: PdfLine, p: PdfPageText): Boolean {
        if (l.y < p.height * .09f || l.y > p.height * .91f) return true
        val ys = p.lines.filter { it.text.isNotBlank() }
        return ys.isNotEmpty() && (l === ys.minBy { it.y } && l.y < p.height * .14f || l === ys.maxBy { it.y } && l.y > p.height * .86f)
    }
    private fun isNoise(l: PdfLine, p: PdfPageText, noise: Set<String>) = edge(l, p) && (key(l, p) in noise || l.text.trim().matches(Regex("[\\divxlc|•·\\- ]{1,8}")))

    private fun median(l: List<Float>) = if (l.isEmpty()) null else l.sorted()[l.size / 2]

    private fun emit(items: List<Item>, body: Float, out: File, printed: List<PdfOutline>) {
        fun heading(p: Item.Para) = p.sb.length in 2..160 && p.lines <= 4 && p.sb.any { it.isLetter() } && (p.size > body * 1.18f || p.bold && p.size > body * 1.04f && p.sb.length < 100)
        val sizes = items.filterIsInstance<Item.Para>().filter { heading(it) }.map { (it.size * 2).roundToInt() }.distinct().sortedDescending()
        fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        // Зміст беремо із закладок PDF або друкований зі сторінок книги - той, що докладніший, а без них - найбільші заголовки.
        val marks = outline.filter { it.page in pages.indices && !ContentsFinder.isTitle(it.title) && it.title.isNotBlank() }
        val starts = (if (marks.size >= 2 && marks.size * 2 >= printed.size) marks else printed).withIndex().sortedWith(compareBy({ it.value.page }, { it.index })).map { it.value }.distinctBy { it.page to norm(it.title) }.let { if (it.size < 2) marks else it }
        // Частини поділяють книгу на великі шматки, тому окремою сторінкою відкриваємо і їхні розділи.
        val split = if (starts.any { it.depth == 0 && ContentsFinder.isPart(it.title) } || starts.count { it.depth == 0 } < 2) 1 else 0
        val bySize = if (starts.size >= 2) emptySet() else if (scanned) sizes.toSet() else sizes.filter { s -> items.count { it is Item.Para && heading(it) && (it.size * 2).roundToInt() == s } >= 3 }.take(1).toSet()
        // У сторінках від ШІ розділ починає найвищий рівень заголовків, який трапляється не раз.
        val ready = items.filterIsInstance<Item.Ready>().filter { it.level > 0 }
        val top = if (starts.size >= 2) 0 else (1..5).firstOrNull { n -> ready.count { it.level == n } >= 2 } ?: ready.minOfOrNull { it.level } ?: 0
        val opens = place(items, starts, ::heading, ::norm)
        // Розділ «Про автора» чи «Подяки» короткий; якщо до наступного пункту далеко, зміст неповний, і ховати його не можна.
        val about = starts.filterIndexed { i, o -> AboutBook.isSection(o.title) && (starts.drop(i + 1).firstOrNull { it.page > o.page || it.depth <= o.depth }?.page ?: pages.size) - o.page <= 8 }.toSet()
        val main = starts.firstOrNull { it !in about }?.page ?: 12
        val info = pages.indices.filter { n -> val p = pages[n]; val text = p.blocks?.joinToString("\n") { plain(it.html) } ?: p.lines.joinToString("\n") { it.text }
            AboutBook.isAbout(text, null, n < minOf(12, maxOf(main, 1)) || n >= pages.size - 4, n == 0, p.images.isNotEmpty() || p.blocks?.any { it.type == "image" } == true, meta.title) }.toSet()
            // Перед титулом бувають лише обкладинка, анотація та відгуки.
            .let { s -> s + (0 until (s.filter { it < minOf(8, main) }.minOrNull() ?: 0)) }
        EpubWriter(out.outputStream(), meta).run {
            val sb = StringBuilder(); var title: String? = null; var depth = 0; var anchors = 0
            val inner = ArrayList<Triple<String, String, Int>>(); val pending = ArrayList<String>()
            var kind: String? = null; var section = false; var special = 0
            fun flush() {
                if (sb.isNotBlank()) { val name = kind.let { k -> if (k == null) chapter(title, sb.toString(), depth) else chapter(title, sb.toString(), depth, "$k%04d.xhtml".format(++special)) }; inner.forEach { (t, id, d) -> navPoint(t, "$name#$id", d) }; inner.clear(); title = null }
                sb.clear()
            }
            fun turn(k: String?) { if (k != kind) { flush(); kind = k } }
            fun open(o: PdfOutline) {
                val own = o in about
                if (own || section || o.depth <= split && (sb.isNotBlank() || title == null && inner.isEmpty())) { flush(); title = o.title; depth = o.depth; section = own }
                else { val id = "t${++anchors}"; inner += Triple(o.title, id, o.depth); pending += id }
            }
            /** Мітки пунктів змісту ставимо на початку наступного абзацу. */
            fun put(html: String) {
                if (pending.isEmpty()) { sb.append(html); return }
                val at = html.indexOf('>') + 1; val ids = pending.joinToString("") { "<span id=\"$it\"></span>" }; pending.clear()
                if (Regex("^<(p|h\\d|pre)\\b").containsMatchIn(html)) sb.append(html, 0, at).append(ids).append(html, at, html.length) else sb.append("<p>$ids</p>").append(html)
            }
            var imageNo = 0
            for (i in items) {
                val here = opens[i].orEmpty()
                if (i !is Item.PageMark || here.isNotEmpty()) here.forEach(::open)
                when (i) { is Item.PageMark -> Unit; is Item.Printed -> turn("toc"); else -> {
                    val page = when (i) { is Item.Para -> i.page; is Item.Code -> i.page; is Item.Image -> i.page; is Item.Ready -> i.page; else -> -1 }
                    turn(if (section || page in info) "info" else null)
                } }
                when (i) {
                is Item.Printed -> sb.append(i.html)
                is Item.PageMark -> if (sb.length > 400_000) flush()
                is Item.Para -> {
                    val text = i.sb.toString(); val o = here.lastOrNull()
                    if (o != null || heading(i)) {
                        val s = (i.size * 2).roundToInt()
                        if (o == null && s in bySize) {
                            // «Глава 1» і її назва окремими рядками - один розділ.
                            val part = numbered.containsMatchIn(text)
                            if (scanned && !part && title != null && sb.isNotEmpty() && !sb.contains("<p") && sb.length < 400) title = "$title. $text" else { flush(); title = text; depth = if (scanned && part) 1 else 0 }
                        }
                        val level = (if (o != null) o.depth + 1 else sizes.indexOf(s) + 1).coerceIn(1, 5)
                        put("<h$level>${esc(text)}</h$level>")
                    } else put(if (i.bold) "<p><b>${esc(dots(text))}</b></p>" else "<p>${esc(dots(text))}</p>")
                }
                is Item.Ready -> if (i.level > 0) {
                    if (here.isEmpty() && top > 0 && i.level <= top) { flush(); title = plain(i.html); depth = 0 }
                    put("<h${i.level}>${i.html}</h${i.level}>")
                } else put(i.html)
                is Item.Code -> put("<pre>${esc(i.sb.toString())}</pre>")
                is Item.Image -> put("<p class=\"center\"><img src=\"${image("p${imageNo++}", i.data, imageNo == 1)}\" alt=\"\"/></p>")
                }
            }
            flush(); finish()
        }
    }

    /** Де саме починається кожен пункт змісту: перед своїм заголовком, а якщо його не знайдено - на початку сторінки. */
    private fun place(items: List<Item>, starts: List<PdfOutline>, heading: (Item.Para) -> Boolean, norm: (String) -> String): Map<Item, List<PdfOutline>> {
        val out = java.util.IdentityHashMap<Item, MutableList<PdfOutline>>(); val byPage = starts.groupBy { it.page }; var from = 0
        while (from < items.size) {
            val mark = items[from] as? Item.PageMark; var to = from + 1; while (to < items.size && items[to] !is Item.PageMark) to++
            var at = from
            for (o in mark?.let { byPage[it.page] }.orEmpty()) {
                val n = norm(o.title); val used = at
                fun text(k: Int) = when (val i = items[k]) { is Item.Para -> norm(i.sb.toString()); is Item.Ready -> if (i.html.length < 600) norm(plain(i.html)) else ""; else -> "" }
                fun head(k: Int) = when (val i = items[k]) { is Item.Para -> heading(i); is Item.Ready -> i.level > 0; else -> false }
                // Той самий рядок, інакше схожий заголовок; пункти йдуть у тому порядку, що й у змісті.
                val range = (if (items[used] is Item.PageMark || used == from) from + 1 else used + 1) until to
                val hit = range.firstOrNull { text(it) == n } ?: range.firstOrNull { head(it) && matches(n, text(it)) } ?: range.firstOrNull { k -> val t = text(k); t.length >= 8 && t.length * 2 > n.length && n.startsWith(t) }
                if (hit != null) at = hit
                out.getOrPut(items[hit ?: at]) { ArrayList() } += o
            }
            from = to
        }
        return out
    }

    private fun plain(html: String) = org.jsoup.Jsoup.parseBodyFragment(html).text()

    private fun matches(a: String, b: String) = a.isNotEmpty() && b.isNotEmpty() && (a.contains(b) && b.length > 3 || b.contains(a))

    /** Ряд крапок до номера сторінки у змісті. */
    private fun dots(s: String) = leaders.replace(s, " … ")

    private companion object {
        val leaders = Regex("\\s*(?:[.…·]\\s?){5,}\\s*")
        val contents = Regex("(?:[.…·]\\s?){5,}\\s*(?:\\d{1,4}|[ivxlc]{1,7})\\s*$")
        val numbered = Regex("^\\s*\\d{1,2}\\.\\s?\\d")
        val bullet = Regex("^\\s*([•●▪◦■❖❑➢➔✓✔✗✦▶○□◆–—*]|\\d{1,2}[.)])\\s")
    }
}
