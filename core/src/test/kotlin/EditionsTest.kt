import io.github.goropai.chytanka.core.convert.Editions
import kotlin.test.Test
import kotlin.test.assertEquals

class EditionsTest {
    @Test fun sameNameInOneFolderIsOneBook() {
        val files = listOf("/b/A. Author - Book 2.0 - 2026.pdf", "/b/other.epub", "/b/a. author - book 2.0 - 2026.epub", "/c/other.epub", "/b/A. Author - Book 2.0 - 2026.fb2.zip", "/b/A. Author - Book 2.0 - 2026 [uk].epub")
        val groups = Editions.group(files, { it }, { it.substringAfterLast('.').replace("zip", "fb2") })
        assertEquals(listOf(3, 1, 1, 1), groups.map { it.size })
        assertEquals(listOf("epub", "zip", "pdf"), groups[0].map { it.substringAfterLast('.') })
    }
    @Test fun pagedFormatsComeLast() { assertEquals(listOf("txt", "pdf", "djvu"), listOf("djvu", "txt", "pdf").sortedBy(Editions::rank)); assertEquals(Editions.key("/b/Book.djv"), Editions.key("/b/book.pdf")) }
    @Test fun oddNames() { assertEquals("/b/.epub", Editions.key("/b/.epub")); assertEquals("/b/book", Editions.key("/b/Book")) }
}
