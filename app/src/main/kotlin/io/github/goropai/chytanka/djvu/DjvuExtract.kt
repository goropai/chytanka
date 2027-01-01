package io.github.goropai.chytanka.djvu

import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.TitlePage
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.convert.*
import io.github.goropai.chytanka.ocr.shoot
import io.github.goropai.chytanka.pdf.DjvuPages
import io.github.goropai.chytanka.pdf.PdfExtract
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** DjVu → EPUB. Це знімки сторінок із шаром розпізнаного тексту, тому ілюстрації вирізаємо зі знімка, як під час розпізнавання. */
object DjvuExtract {
    private fun blank(rows: List<List<Djvu.Word>>) = rows.sumOf { r -> r.sumOf { w -> w.text.count(Char::isLetterOrDigit) } } < 20
    private fun words(rows: List<List<Djvu.Word>>, k: Float) = rows.map { r -> r.map { ScanWord(it.text, 95f, (it.left * k).toInt(), (it.top * k).toInt(), (it.right * k).toInt(), (it.bottom * k).toInt()) } }

    fun textless(source: File, onPage: (Int, Int) -> Unit = { _, _ -> }): Pair<List<Int>, Int> = Djvu(source).use { d -> (0 until d.count).filter { n -> onPage(n + 1, d.count); blank(d.text(n)) } to d.count }

    fun head(source: File, count: Int = 8) = Djvu(source).use { d -> PdfExtract.Head((0 until minOf(count, d.count)).map { n ->
        runCatching { val s = d.size(n); val rows = d.text(n); val k = 72f / s.dpi.coerceAtLeast(25)
            PdfPageText(if (rows.any { r -> r.any { !it.placed } }) loose(rows, s, k).map { PdfLine(it.text, it.x, it.y, it.right, it.size, bold = false, mono = false) } else ScanLayout.plain(words(rows, 1f), 72 / k), emptyList(), s.width * k, s.height * k)
        }.getOrElse { PdfPageText(emptyList(), emptyList(), 600f, 800f) }
    }, null, null) }

    /** Шар без рамок рядків: відомий лише порядок тексту, тож розкладаємо рядки рівномірно. */
    private fun loose(rows: List<List<Djvu.Word>>, s: Djvu.Size, k: Float): List<ScanLine> {
        val step = s.height * k * .84f / rows.size; val long = rows.maxOf { r -> r.sumOf { it.text.length + 1 } }.toFloat(); val wide = s.width * k * .8f
        return rows.mapIndexed { i, r -> val t = r.joinToString(" ") { it.text }; ScanLine(t, s.width * k * .1f, s.height * k * .08f + step * (i + 1), s.width * k * .1f + wide * t.length / long, 10f) }
    }

    /** [scans] - розпізнані сторінки за номером з нуля: вони замінюють відповідні сторінки книги. */
    fun toEpub(source: File, target: File, scans: Map<Int, PdfPageText>, name: Pair<String, List<String>>, onPage: (Int, Int) -> Unit) = DjvuPages(Djvu(source)).use { book ->
        val d = book.doc; val count = d.count
        if (scans.isEmpty() && (0 until count).all { blank(d.text(it)) }) throw NoTextLayer()
        val pictures = ConcurrentHashMap<String, ByteArray>(); val pool = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 3))
        val own = try {
            val todo = (0 until count).map { n -> if (n in scans) null else pool.submit(java.util.concurrent.Callable { runCatching { page(book, n, pictures) }.getOrElse { if (it is InterruptedException) throw it; ScanPage(600f, 800f) } }) }
            todo.mapIndexed { n, f -> val p = try { f?.get() } catch (e: ExecutionException) { throw e.cause ?: e }; onPage(n + 1, count); p }
        } finally { pool.shutdownNow() }
        val ready = ScanLayout.pages(own.filterNotNull()) { pictures.remove(it) }.iterator()
        val pages = own.mapIndexed { n, p -> if (p == null) scans.getValue(n) else ready.next() }
        val outline = runCatching { d.outline() }.getOrDefault(emptyList()).filter { it.page in 0 until count && it.title.isNotBlank() }.map { PdfOutline(it.title, it.page, it.depth) }
        val language = guessLanguage(pages.drop(pages.size / 3).take(20).joinToString(" ") { p -> p.blocks?.joinToString(" ") { it.html.replace(tags, " ") } ?: p.lines.joinToString(" ") { it.text } })
        PdfReflow(pages, outline, BookMetadata(name.first, name.second, language), true).write(target)
    }

    private val tags = Regex("<[^>]*>")

    private fun page(book: DjvuPages, n: Int, pictures: MutableMap<String, ByteArray>): ScanPage {
        val rows = book.doc.text(n); val s = book.doc.size(n)
        if (rows.any { r -> r.any { !it.placed } }) { val k = 72f / s.dpi.coerceAtLeast(25); return ScanPage(s.width * k, s.height * k, loose(rows, s, k)) }
        val shot = shoot(book, n)
        try {
            val luma = shot.luma(); val w = shot.bitmap.width; val h = shot.bitmap.height; val dpi = shot.scale * 72
            val found = ScanLayout.analyze(luma, w, h, dpi, words(rows, w.toFloat() / s.width), ScanLayout.leaders(luma, w, h, dpi))
            return ScanPage(shot.width, shot.height, found.lines, found.pictures.mapIndexed { i, b -> val id = "$n-$i"; pictures[id] = shot.jpeg(b, 1400, 82); ScanPicture(id, b.top / shot.scale) })
        } finally { shot.bitmap.recycle() }
    }
}
