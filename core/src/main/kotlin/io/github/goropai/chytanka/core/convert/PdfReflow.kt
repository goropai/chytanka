package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.esc
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

class PdfLine(val text: String, val x: Float, val y: Float, val right: Float, val size: Float, val bold: Boolean, val mono: Boolean)
class PdfImage(val data: ByteArray, val y: Float)
class PdfPageText(val lines: List<PdfLine>, val images: List<PdfImage>, val width: Float, val height: Float)
/** Пункт закладок PDF: назва, номер сторінки з нуля, рівень. */
class PdfOutline(val title: String, val page: Int, val depth: Int)

/** Відновлює абзаци, заголовки й код із рядків PDF та складає з них EPUB. */
class PdfReflow(private val pages: List<PdfPageText>, private val outline: List<PdfOutline>, private val meta: BookMetadata) {
    private sealed class Item {
        class Para(val sb: StringBuilder, val size: Float, var bold: Boolean, val page: Int, var last: PdfLine, var lines: Int = 1) : Item()
        class Code(val sb: StringBuilder, val left: Float, var last: PdfLine, val page: Int) : Item()
        class Image(val data: ByteArray) : Item()
        class PageMark(val page: Int) : Item()
    }

    /** Розмір основного тексту. */
    private val body = pages.flatMap { it.lines }.filter { !it.mono }.groupBy { (it.size * 2).roundToInt() }.maxByOrNull { (_, l) -> l.sumOf { it.text.length } }?.key?.div(2f) ?: 10f

    fun write(out: File) {
        val chars = pages.sumOf { p -> p.lines.sumOf { it.text.length } }
        if (chars < pages.size * 20) throw IOException("У PDF немає текстового шару: це скановані сторінки")
        val noise = runningHeads()
        val items = ArrayList<Item>()
        pages.forEachIndexed { n, page ->
            items += Item.PageMark(n)
            val lines = page.lines.filter { it.text.isNotBlank() && !isNoise(it, page, noise) }
            val leading = median(lines.zipWithNext { a, b -> b.y - a.y }.filter { it > 0 && it < 40 }) ?: (body * 1.25f)
            val right = lines.filter { it.size in body * .9f..body * 1.1f }.map { it.right }.sorted().let { if (it.isEmpty()) page.width else it[(it.size * .9).toInt().coerceAtMost(it.size - 1)] }
            val columns = lines.groupBy { it.x.roundToInt() }
            val pending = page.images.sortedBy { it.y }.toMutableList()
            for (l in lines) {
                while (pending.isNotEmpty() && pending[0].y <= l.y) items += Item.Image(pending.removeAt(0).data)
                add(items, l, n, leading, right, columns)
            }
            pending.forEach { items += Item.Image(it.data) }
        }
        emit(items, body, out)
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
    private fun key(l: PdfLine, p: PdfPageText) = if (l.size > body * 1.18f && l.y < p.height / 2 && l.text.trim().first().isLetter() && !l.text.contains("www")) l.text.trim().lowercase() else key(l.text)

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

    private fun emit(items: List<Item>, body: Float, out: File) {
        fun heading(p: Item.Para) = p.sb.length in 2..160 && p.lines <= 4 && p.sb.any { it.isLetter() } && (p.size > body * 1.18f || p.bold && p.size > body * 1.04f && p.sb.length < 100)
        val sizes = items.filterIsInstance<Item.Para>().filter { heading(it) }.map { (it.size * 2).roundToInt() }.distinct().sortedDescending()
        fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        // Розділи беремо із закладок PDF, а без них - із найбільших заголовків.
        val starts = outline.filter { it.depth <= 1 && it.page in pages.indices }.sortedBy { it.page }.distinctBy { it.page to norm(it.title) }.toMutableList()
        val bySize = if (starts.size >= 2) emptySet() else sizes.filter { s -> items.count { it is Item.Para && heading(it) && (it.size * 2).roundToInt() == s } >= 3 }.take(1).toSet()
        EpubWriter(out.outputStream(), meta).run {
            val sb = StringBuilder(); var title: String? = null; var depth = 0
            fun flush() { if (sb.isNotBlank()) chapter(title, sb.toString(), depth); sb.clear(); title = null }
            fun open(o: PdfOutline) { flush(); title = o.title; depth = o.depth }
            var pageStarts = emptyList<PdfOutline>()
            var imageNo = 0
            for (i in items) when (i) {
                is Item.PageMark -> {
                    // Не знайдені на сторінці заголовки відкривають розділ наступною сторінкою.
                    pageStarts = starts.filter { it.page == i.page }
                    starts.removeAll(pageStarts)
                    pageStarts.firstOrNull { o -> items.none { it is Item.Para && it.page == i.page && heading(it) && matches(norm(o.title), norm(it.sb.toString())) } }?.let { open(it); pageStarts = pageStarts - it }
                    if (sb.length > 400_000) flush()
                }
                is Item.Para -> {
                    val text = i.sb.toString()
                    if (heading(i)) {
                        val n = norm(text)
                        val o = pageStarts.firstOrNull { matches(norm(it.title), n) }
                        val s = (i.size * 2).roundToInt()
                        if (o != null) { open(o); pageStarts = pageStarts - o } else if (s in bySize) { flush(); title = text; depth = 0 }
                        val level = if (o != null) o.depth + 1 else (sizes.indexOf(s) + 1).coerceIn(1, 5)
                        sb.append("<h$level>${esc(text)}</h$level>")
                    } else sb.append(if (i.bold) "<p><b>${esc(dots(text))}</b></p>" else "<p>${esc(dots(text))}</p>")
                }
                is Item.Code -> sb.append("<pre>${esc(i.sb.toString())}</pre>")
                is Item.Image -> sb.append("<p class=\"center\"><img src=\"${image("p${imageNo++}", i.data, imageNo == 1)}\" alt=\"\"/></p>")
            }
            flush(); finish()
        }
    }

    private fun matches(a: String, b: String) = a.isNotEmpty() && b.isNotEmpty() && (a.contains(b) && b.length > 3 || b.contains(a))

    /** Ряд крапок до номера сторінки у змісті. */
    private fun dots(s: String) = leaders.replace(s, " … ")

    private companion object {
        val leaders = Regex("\\s*(?:[.…·]\\s?){5,}\\s*")
        val contents = Regex("(?:[.…·]\\s?){5,}\\s*(?:\\d{1,4}|[ivxlc]{1,7})\\s*$")
        val bullet = Regex("^\\s*([•●▪◦■❖❑➢➔✓✔✗✦▶○□◆–—*]|\\d{1,2}[.)])\\s")
    }
}
