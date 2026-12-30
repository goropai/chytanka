import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.convert.*
import io.github.goropai.chytanka.core.translate.*
import io.github.goropai.chytanka.pdf.PdfExtract
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.File
import java.nio.file.Files
import kotlin.math.roundToInt
import kotlin.test.*

/** Знімок сторінки 1000×1400: слова малюються сірими плямами, а «розпізнавання» знає їхні рамки. */
private class Sheet(val w: Int = 1000, val h: Int = 1400, paper: Int = 235) {
    val luma = ByteArray(w * h) { paper.toByte() }; val lines = ArrayList<List<ScanWord>>()
    fun fill(l: Int, t: Int, r: Int, b: Int, v: Int = 40) { for (y in t until b) for (x in l until r) luma[y * w + x] = v.toByte() }
    fun frame(l: Int, t: Int, r: Int, b: Int) { fill(l, t, r, t + 4); fill(l, b - 4, r, b); fill(l, t, l + 4, b); fill(r - 4, t, r, b) }
    /** Висота рамки - як у справжнього кегля [em]: слово з виносними вгорі та внизу займає .92 кегля. */
    fun line(x: Int, y: Int, text: String, em: Int = 24, tilt: Float = 0f, conf: Float = 92f, gap: Int = em / 3) {
        var at = x
        lines += text.split(' ').map { t -> val width = (t.length * em * .5f).roundToInt(); val dy = (at * tilt).roundToInt()
            val up = t.any { it.isUpperCase() || it.isDigit() || it in "бфйії" }; val down = t.lowercase().any { it in "руцщдф,;" }
            val word = ScanWord(t, conf, at, y + dy - (em * if (up) .7f else .48f).roundToInt(), at + width, y + dy + if (down) (em * .21f).roundToInt() else 0)
            for (yy in word.top until word.bottom step 3) fill(word.left, yy, word.right, yy + 1); at += width + gap; word }
    }
    fun result() = ScanLayout.analyze(luma, w, h, 120f, lines)
}

class ScanTest {
    private val prose = "Доглядач маяка щоранку записував погоду в старий журнал"

    @Test fun photoIsSeparatedFromText() {
        val s = Sheet(); for (i in 0..5) s.line(100, 200 + i * 36, prose); s.fill(200, 600, 800, 1000, 110); s.line(300, 1060, "Рис. 1. Старий маяк")
        val r = s.result()
        assertEquals(7, r.lines.size); assertEquals(1, r.pictures.size)
        val p = r.pictures[0]; assertTrue(p.left in 180..205 && p.top in 580..605 && p.right in 795..820 && p.bottom in 995..1020, p.toString())
    }

    @Test fun diagramKeepsItsLabels() {
        val s = Sheet(); s.line(100, 200, prose); s.line(100, 236, prose)
        s.frame(200, 500, 420, 620); s.frame(560, 500, 780, 620); s.fill(420, 558, 560, 562); s.line(240, 570, "Маяк"); s.line(610, 570, "Човен")
        val r = s.result(); assertEquals(2, r.lines.size); assertEquals(1, r.pictures.size); assertTrue(r.pictures[0].left <= 200 && r.pictures[0].right >= 780)
    }

    /** Усі три написи прочитано одним рядком, а стрілка здалася словом. */
    @Test fun diagramReadAsOneLineIsOnePicture() {
        val s = Sheet(); s.line(100, 200, prose); s.line(100, 236, prose)
        for (x in listOf(120, 430, 740)) s.frame(x, 500, x + 200, 600)
        s.line(180, 556, "Гас -3 Лінза", gap = 310)
        s.result().let { assertEquals(2, it.lines.size); assertEquals(1, it.pictures.size); assertTrue(it.pictures[0].left <= 120 && it.pictures[0].right >= 940) }
    }

    @Test fun framedProseStaysTextButTableIsPicture() {
        val a = Sheet(); a.frame(80, 150, 960, 420); for (i in 0..5) a.line(110, 200 + i * 36, prose)
        a.result().let { assertEquals(6, it.lines.size); assertEquals(0, it.pictures.size) }
        val b = Sheet(); b.line(100, 100, prose); b.frame(80, 150, 960, 420); for (i in 0..5) b.line(110, 200 + i * 40, "Січень 12 48", gap = 200)
        b.result().let { assertEquals(1, it.lines.size); assertEquals(1, it.pictures.size) }
    }

    @Test fun gutterShadowAndSpecksAreIgnored() {
        val s = Sheet(paper = 205); for (i in 0..5) s.line(100, 200 + i * 36, prose); s.fill(0, 0, 30, 1400, 60); s.fill(500, 900, 506, 906); s.fill(100, 1000, 900, 1003)
        s.result().let { assertEquals(6, it.lines.size); assertEquals(0, it.pictures.size) }
    }

    @Test fun coverIsOnePicture() {
        val s = Sheet(); s.fill(0, 0, 1000, 1400, 90); s.line(200, 300, "Маяк на краю світу", 60)
        s.result().let { assertEquals(0, it.lines.size); assertEquals(listOf(ScanBox(0, 0, 1000, 1400)), it.pictures) }
    }

    @Test fun mixedAlphabetsAreRepaired() {
        assertEquals("сосна", ScanLayout.letters("cocнa")); assertEquals("Boxer", ScanLayout.letters("Bохer")); assertEquals("API", ScanLayout.letters("API")); assertEquals("маяк", ScanLayout.letters("маяк"))
        val line = listOf("Tac", "піднімався", "до", "API"); assertTrue(ScanLayout.doubtful("Tac", line)); assertFalse(ScanLayout.doubtful("Lamp", line)); assertFalse(ScanLayout.doubtful("API", listOf("API", "server")))
        assertEquals("Гас", ScanLayout.second("Tac", "Гас")); assertEquals("API", ScanLayout.second("API", "АРІ")); assertEquals("API", ScanLayout.second("API", "|1"))
    }

    private fun <T> temp(f: (File) -> T): T { val d = Files.createTempDirectory("scan").toFile(); try { return f(d) } finally { d.deleteRecursively() } }
    private fun blank(d: File, pages: Int) = File(d, "s.pdf").also { f -> PDDocument().use { doc -> repeat(pages) { doc.addPage(PDPage()) }; doc.save(f) } }
    private fun tags(e: EpubBook) = e.spine.flatMap { s -> e.xml(s.path).body().children().map { it.tagName() + "|" + it.text() } }

    /** Перекошений аркуш: абзаци, перенос між сторінками, заголовок і колонтитул. */
    @Test fun tiltedPagesBecomeParagraphs() = temp { d ->
        fun page(n: Int): ScanPage {
            val s = Sheet(); s.line(400, 60, "Маяк на краю світу", tilt = .01f); s.line(100, 160, "Розділ $n", 40, tilt = .01f)
            for (p in 0..2) for (i in 0..3) s.line(if (i == 0) 150 else 100, 260 + p * 144 + i * 36, if (i == 3) "і пив чай." else if (i == 0) "Щоранку $prose".take(52) else prose, tilt = .01f)
            for (i in 0..2) s.line(if (i == 0) 150 else 100, 260 + 432 + i * 36, if (i == 2) "$prose про-" else prose, tilt = .01f)
            s.line(500, 1350, "$n", tilt = .01f)
            val r = s.result(); assertEquals(emptyList(), r.pictures); return ScanPage(600f, 840f, r.lines)
        }
        val o = File(d, "o.epub")
        PdfExtract.toEpub(blank(d, 3), o, d, { null }, ScanLayout.pages((1..3).map(::page)) { null }.withIndex().associate { it.index to it.value })
        EpubBook(o).use { e -> val t = tags(e)
            for (n in 1..3) assertTrue(t.any { it.startsWith("h") && it.endsWith("|Розділ $n") }, t.joinToString("\n"))
            assertEquals(12, t.count { it.startsWith("p|") }, t.joinToString("\n")); assertTrue(t.none { "краю світу" in it }); assertEquals(3, e.spine.size) }
    }

    @Test fun scanWithoutRecognitionIsExplained() = temp { d ->
        val f = blank(d, 4); assertFailsWith<NoTextLayer> { PdfExtract.toEpub(f, File(d, "o.epub"), d, { null }) }
        assertEquals(listOf(0, 1, 2, 3) to 4, PdfExtract.textless(f, d)); assertEquals(emptyList(), PdfExtract.textless(File("../qa/books/qa_pdf.pdf"), d).first)
    }

    @Test fun modelAnswerBecomesBook() = temp { d ->
        val one = PageReader.parse("""{"blocks":[{"type":"heading","level":1,"html":"Розділ <b>1</b>"},{"type":"text","html":"<p onclick=\"x()\">Маяк <i>стояв</i><script>bad()</script> на скелі, і до-</p>"},{"type":"image","html":"","box":[100,200,500,800]},{"type":"image","html":"","box":[1,2]}]}""", 1000, 2000)
        assertEquals(ScanBox(194, 194, 806, 1006), one.crops[2]); assertEquals(3, one.blocks.size); assertEquals("<p>Маяк <i>стояв</i> на скелі, і до-</p>", one.blocks[1].html)
        val two = PageReader.parse("""{"blocks":[{"type":"text","html":"<p>глядач &amp; кіт спали.</p>","continues":true},{"type":"heading","level":1,"html":"Розділ 2"},{"type":"text","html":"<table><tr><td colspan=\"2\">А<br>Б</td></tr></table>"},{"type":"text","html":"без тегу"}]}""", 1000, 2000)
        val pages = ScanLayout.pages(listOf(ScanPage(400f, 600f, blocks = one.blocks.mapIndexed { i, b -> if (i in one.crops) b.copy(file = "f") else b }), ScanPage(400f, 600f, blocks = two.blocks))) { byteArrayOf(-1, -40, -1, -32, 0) }
        val o = File(d, "o.epub"); PdfExtract.toEpub(blank(d, 2), o, d, { null }, pages.withIndex().associate { it.index to it.value })
        EpubBook(o).use { e -> val t = tags(e); assertEquals(2, e.spine.size); assertContains(t, "h1|Розділ 1"); assertContains(t, "p|Маяк стояв на скелі, і доглядач & кіт спали."); assertContains(t, "table|А Б"); assertContains(t, "p|без тегу"); assertEquals(1, e.manifest.count { it.mediaType.startsWith("image/") }) }
        assertFailsWith<EngineException.BadOutput> { PageReader.parse("ні", 1, 1) }
    }

    /** Ряд крапок збиває рушій: його стираємо до розпізнавання, а потім повертаємо в рядок змісту. */
    @Test fun contentsDotsAreErasedAndRowsStayWhole() {
        val s = Sheet(); val rows = listOf("Вступ" to "5", "Розділ перший" to "12", "Післямова" to "140")
        rows.forEachIndexed { i, (t, n) -> val y = 200 + i * 40; s.line(100, y, t); for (x in 400..800 step 9) s.fill(x, y - 3, x + 3, y); s.line(820, y, n) }
        s.fill(200, 600, 800, 900, 110)
        val leaders = ScanLayout.leaders(s.luma, s.w, s.h, 120f); assertEquals(3, leaders.size)
        // Самотня «5» переїхала до назви, багатоцифрові номери лишилися на місці.
        assertTrue((400..430).any { (s.luma[186 * s.w + it].toInt() and 255) < 100 } && (820..840).none { (s.luma[186 * s.w + it].toInt() and 255) < 100 })
        for (y in 225..290) for (x in 398..806) assertTrue((s.luma[y * s.w + x].toInt() and 255) > 200, "$x,$y")
        val r = ScanLayout.analyze(s.luma, s.w, s.h, 120f, s.lines, leaders)
        assertEquals(listOf("Вступ ...... 5", "Розділ перший ...... 12", "Післямова ...... 140"), r.lines.map { it.text }); assertEquals(1, r.pictures.size)
    }

    @Test fun ellipsisAndHalftoneAreNotContents() {
        val s = Sheet(); for (k in 0..2) s.fill(300 + k * 9, 197, 303 + k * 9, 200); for (y in 500..700 step 8) for (x in 200..600 step 8) s.fill(x, y, x + 3, y + 3)
        val before = s.luma.copyOf(); assertEquals(0, ScanLayout.leaders(s.luma, s.w, s.h, 120f).size); assertContentEquals(before, s.luma)
    }

    /** «вильных выводов» і «ВИЛЬНЫХ ВЫВОДОВ» мають ту саму форму, різниця лише у висоті. */
    @Test fun caseFollowsHeight() {
        val s = Sheet(); for (i in 0..5) s.line(100, 200 + i * 36, prose)
        val y = 416; fun word(t: String, x: Int, h: Int, conf: Float) = ScanWord(t, conf, x, y - h, x + 90, y)
        s.lines += listOf(word("ВИННИХ", 100, 12, 76f), word("НАТО", 200, 17, 76f), word("СОН", 300, 12, 96f))
        assertEquals("винних НАТО СОН", s.result().lines.last().text)
    }

    @Test fun boldCentredLineIsHeading() {
        val text = (0..9).map { ScanLine("$prose, а ввечері запалював лампу", if (it == 0) 80f else 60f, 200f + it * 14, 540f, 11f, .1f) }
        val page = { n: Int -> ScanPage(600f, 800f, listOf(ScanLine("Розділ $n", 270f, 100f, 330f, 11.8f, .17f), ScanLine("МАЯК НА КРАЮ СВІТУ", 200f, 130f, 400f, 11.8f, .17f)) + text) }
        val out = File.createTempFile("scan", ".epub")
        try { PdfReflow(ScanLayout.pages((1..3).map(page)) { null }, emptyList(), BookMetadata("т"), true).write(out)
            EpubBook(out).use { b -> val html = java.util.zip.ZipFile(out).use { z -> z.entries().asSequence().filter { it.name.endsWith("html") }.joinToString("") { z.getInputStream(it).readBytes().decodeToString() } }
                assertTrue(Regex("<h\\d>Розділ 2</h\\d>").containsMatchIn(html), html.take(600)); assertTrue(html.contains("Розділ 2. МАЯК НА КРАЮ СВІТУ")); assertTrue(!Regex("<h\\d>Доглядач").containsMatchIn(html)) }
        } finally { out.delete() }
    }

    @Test fun scatteredDiagramIsOnePictureAndRuledTableIsPicture() {
        val a = Sheet(); a.line(100, 100, prose); for ((x, y) in listOf(120 to 300, 430 to 260, 740 to 300, 120 to 460, 740 to 460)) a.fill(x, y, x + 180, y + 80, 150); a.line(100, 640, prose)
        a.result().let { assertEquals(2, it.lines.size); assertEquals(1, it.pictures.size) }
        val b = Sheet(); b.line(60, 100, prose); b.frame(80, 150, 990, 420); b.fill(260, 150, 264, 420); for (i in 0..5) b.line(290, 200 + i * 36, prose)
        b.result().let { assertEquals(1, it.lines.size); assertEquals(1, it.pictures.size) }
    }
}
