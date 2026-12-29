import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.core.convert.PdfSymbols
import io.github.goropai.chytanka.pdf.PdfExtract
import org.jsoup.Jsoup
import java.io.File
import kotlin.test.*

/** Текст кирилицею має дійти до екрана без жодної втраченої літери. */
class CyrillicTest {
    private fun shown(epub: File) = EpubBook(epub).use { b -> b.spine.indices.map { b.chapter(it) } }

    @Test fun longChaptersKeepEveryLetter() {
        val text = "Їжак і ґава 😀 зустрілися біля під’їзду. ".repeat(6000).trim()
        for (shift in 0..3) {
            val f = File.createTempFile("cyr", ".epub"); val h = File.createTempFile("cyr", ".html"); val p = "x".repeat(shift) + text
            try {
                EpubWriter(f.outputStream(), BookMetadata("Книга", language = "uk")).run { chapter("Розділ", "<p title=\"Ґ&amp;\">$p</p>", 0); finish() }
                val c = shown(f).single()
                assertTrue(c.body.all { it < '\u0080' }, "сторінка має складатися з ASCII")
                val e = Jsoup.parse(c.body).selectFirst("p")!!
                assertEquals(p, e.wholeText()); assertEquals("Ґ&", e.attr("title")); assertContains(c.blocks, p)
                h.writeText("<html><body><p>$p</p></body></html>"); f.delete(); Converters.toEpub(h, f)
                assertTrue(shown(f).any { p in it.blocks }, "html, зсув $shift")
            } finally { f.delete(); h.delete() }
        }
    }

    @Test fun pdfSymbolsBecomeReadable() {
        assertEquals("• Глава 1", PdfSymbols.clean("\u0081 Глава 1") { "PTSerif" })
        assertEquals("Содержание ❖ 7", PdfSymbols.clean("Содержание \uF076 7") { i -> if (i == 11) "ABC+Wingdings-Regular" else "PTSerif" })
        assertEquals("▶ x", PdfSymbols.clean("\uF076 x") { "ABC+Wingdings3" })
        assertEquals("Їжак – «ґ»", PdfSymbols.clean("Їжак – «ґ»") { error("не потрібно") })
    }

    /** Справжні PDF: -PbooksDir. У тексті не лишається символів, які неможливо показати. */
    @Test fun realPdf() {
        val dir = System.getProperty("booksDir")?.let(::File) ?: return
        for (name in listOf("sh", "ps")) {
            val pdf = File(dir, "$name.pdf").takeIf { it.exists() } ?: continue; val out = File(dir, "$name-new.epub")
            PdfExtract.toEpub(pdf, out, dir, { null })
            val l = shown(out).flatMap { it.blocks }.joinToString("\n")
            println("$name: символів ${l.length}, непоказних ${l.count { it in '\u007F'..'\u009F' || it in '\uE000'..'\uF8FF' }}, �: ${l.count { it == '\uFFFD' }}, маркерів ${l.count { it in "•❖" }}")
            assertEquals(0, l.count { it in '\u007F'..'\u009F' || it in '\uE000'..'\uF8FF' || it == '\uFFFD' })
        }
    }
}
