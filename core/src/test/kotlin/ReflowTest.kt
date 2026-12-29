import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.pdf.PdfExtract
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.util.Matrix
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*

/** Помилки, знайдені ручним тестуванням на книгах із qa/books. */
class ReflowTest {
    private val books = File("../qa/books")
    private fun <T> temp(f: (File) -> T): T { val d = Files.createTempDirectory("rf").toFile(); try { return f(d) } finally { d.deleteRecursively() } }
    private fun blocks(name: String) = temp { d -> val o = File(d, "o.epub"); PdfExtract.toEpub(File(books, name), o, d, { null }); EpubBook(o).use { b -> b.spine.flatMap { b.xml(it.path).select("h1,h2,h3,p,pre").map { e -> e.tagName() + "|" + e.text() } } } }

    @Test fun numberedHeadingsAreNotRunningHeads() { val b = blocks("qa_pdf.pdf"); for (n in 1..3) assertContains(b, "h1|Розділ $n") }

    @Test fun listItemsStaySeparate() {
        val b = blocks("qa_pdf_list.pdf")
        for (t in listOf("• лампа маяка", "• журнал погоди", "• човен і весла", "❖ ромб другий", "▪ квадрат", "– тире", "✓ позначка")) assertContains(b, "p|$t")
        for (n in listOf("2.1. ", "3.1. ")) assertTrue(b.any { it.startsWith("p|$n") })
    }

    /** Рядки сторінки: шрифт жирний чи ні, x, y, текст; turned - текст, повернутий на 90 градусів. */
    private fun pdf(turned: Boolean, vararg lines: List<Any>) = temp { d ->
        val f = File(d, "a.pdf"); val o = File(d, "o.epub")
        PDDocument().use { doc -> val page = PDPage(); doc.addPage(page); PDPageContentStream(doc, page).use { c -> for ((bold, x, y, t) in lines) {
            c.beginText(); c.setFont(if (bold as Boolean) PDType1Font.HELVETICA_BOLD else PDType1Font.HELVETICA, 10f); val a = (x as Int).toFloat(); val b = (y as Int).toFloat()
            c.setTextMatrix(if (turned) Matrix(0f, 1f, -1f, 0f, b, a) else Matrix(1f, 0f, 0f, 1f, a, b)); c.showText(t as String); c.endText() } }; doc.save(f) }
        PdfExtract.toEpub(f, o, d, { null }); EpubBook(o).use { b -> b.spine.flatMap { s -> b.xml(s.path).select("p,h1,h2,h3").map { it.text() } } }
    }

    @Test fun boldLeadStaysWithItsSentence() {
        val b = pdf(false, listOf(false, 72, 700, "This ordinary paragraph is long enough to define the width of the column on the page."), listOf(false, 72, 686, "It also has a second ordinary line that ends the paragraph right here with words."),
            listOf(true, 72, 660, "\u2022 Observability and runtime control: once the agent starts running in the"), listOf(false, 80, 646, "production environment, the team must be able to follow its decisions."),
            listOf(true, 72, 620, "Next steps"), listOf(false, 72, 606, "The text after a short bold title remains a separate paragraph of the page."))
        assertTrue(b.any { "running in the production environment" in it }, b.toString()); assertContains(b, "Next steps")
    }

    @Test fun sidewaysTableKeepsWords() {
        val b = pdf(true, listOf(false, 100, 200, "Enterprises that need a"), listOf(false, 100, 214, "transformation method."), listOf(false, 300, 200, "Strong governance and"), listOf(false, 300, 214, "broad applicability."))
        assertContains(b, "Enterprises that need a transformation method."); assertContains(b, "Strong governance and broad applicability.")
    }

    @Test fun brokenFileIsExplained() = temp { d ->
        val f = File(d, "x.epub").apply { writeText("PK\u0003\u0004 обірвано") }
        assertContains(assertFailsWith<IOException> { EpubBook(f) }.message!!, "пошкоджений")
        assertContains(assertFailsWith<IOException> { EpubBook(File(d, "none.epub")) }.message!!, "не знайдено")
    }

    @Test fun placesSurviveNewParagraphs() = temp { d ->
        fun book(name: String, vararg chapters: String) = File(d, name).also { f -> EpubWriter(f.outputStream(), BookMetadata("К", language = "uk")).run { chapters.forEachIndexed { i, c -> chapter("Р$i", c, 0) }; finish() } }
        val a = "Перший пункт списку про маяк"; val b = "другий пункт про човен та весла на березі"; val c = "Останній абзац розповідає про погоду, журнал і доглядача."
        EpubBook(book("a", "<p>$a $b</p><p>$c</p>")).use { old -> EpubBook(book("b", "<p>Вступ</p><p></p>", "<p>$a</p><p>$b</p><p>$c</p>")).use { new ->
            val r = Relocator(old, new); fun text(p: Place) = new.chapter(p.chapter).blocks[p.block].drop(p.offset)
            assertEquals(b, text(r.move(Place(0, 0, a.length + 1))!!)); assertEquals(c, text(r.move(Place(0, 1, 0))!!))
            val (s, e) = r.move(Place(0, 1, 0), Place(0, 1, 15))!!
            assertEquals("Останній абзац", text(s).take(e.offset - s.offset)); assertEquals(s.block, e.block)
            assertNull(r.move(Place(5, 0, 0)))
        } }
    }
}
