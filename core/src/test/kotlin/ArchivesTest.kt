import io.github.goropai.chytanka.core.convert.Archives
import io.github.goropai.chytanka.core.convert.Archives.Item
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.core.convert.Editions
import kotlin.test.*

class ArchivesTest {
    private val known = Converters.textFormats + Converters.pagedFormats
    private fun books(vararg f: Pair<String, Long>) = Archives.books(f.map { Item(it.first, it.second) }, known).map { it.name }

    @Test fun paths() {
        val p = Archives.join("/b/A! B.rar", "тека/Книга.epub")
        assertEquals("/b/A! B.rar" to "тека/Книга.epub", Archives.split(p))
        assertNull(Archives.split("/b/Wow!/book.epub")); assertNull(Archives.split("/b/book.rar"))
        assertEquals("/b/X.ZIP" to "a.fb2.zip", Archives.split("/b/X.ZIP!/a.fb2.zip"))
        assertEquals(Editions.key(p), Editions.key("/b/A! B.rar!/тека/книга.pdf"))
    }
    @Test fun whatIsAnArchive() {
        assertTrue(Archives.isArchive("a.RAR")); assertTrue(Archives.isArchive("a.7z")); assertTrue(Archives.isArchive("a.part01.rar"))
        assertFalse(Archives.isArchive("a.fb2.zip")); assertFalse(Archives.isArchive("a.part2.rar")); assertFalse(Archives.isArchive("a.epub"))
        assertEquals("a.part02.rar", Archives.volume("a.part01.rar", 2)); assertNull(Archives.volume("a.rar", 2))
    }
    @Test fun booksOnly() {
        assertEquals(listOf("a/x.pdf", "a/x.epub"), books("a/x.pdf" to 90_000, "a/x.epub" to 90_000, "a/readme.txt" to 90_000, "a/cover.jpg" to 90_000, "__MACOSX/a/x.pdf" to 900, "a/.x.pdf" to 900))
        assertEquals(listOf("one.html"), books("one.html" to 90_000, "s.css" to 10)); assertEquals(emptyList(), books("1.html" to 90_000, "2.html" to 90_000))
        assertEquals(listOf("1.txt", "2.txt"), books("1.txt" to 90_000, "2.txt" to 90_000, "small.txt" to 90))
        assertEquals(emptyList(), books(*Array(50) { "src/$it.txt" to 90_000L })); assertEquals(emptyList(), books("empty.epub" to 0))
    }
    @Test fun oldNames() {
        for (n in listOf("Етюди для програмістів.djvu", "ВВЕДЕНИЕ.pdf", "Їжак і ґава.epub")) {
            assertEquals(n, Archives.decodeName(n.toByteArray())); assertEquals(n, Archives.decodeName(n.toByteArray(charset("windows-1251"))))
        }
        assertEquals("Этюды для программистов.pdf", Archives.decodeName("Этюды для программистов.pdf".toByteArray(charset("IBM866"))))
    }
    @Test fun safeNames() {
        assertEquals("b_c.epub", Archives.fileName("../../a/b:c.epub")); assertEquals("x.fb2.zip", Archives.fileName("q/x.fb2.zip"))
        val long = Archives.fileName("я".repeat(250) + ".pdf"); assertTrue(long.endsWith("я.pdf") && long.toByteArray().size <= 200)
    }
}
