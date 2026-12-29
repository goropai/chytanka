import io.github.goropai.chytanka.core.book.*
import java.io.File
import kotlin.test.*

/** Готує розділи справжніх книг для перевірки reader.js у браузері (-PkeepDir). */
class PageDumpTest : RealBooks() {
    @Test fun dump() {
        val dir = System.getProperty("keepDir") ?: return
        files("epub").filter { f -> listOf("Tomak", "Ernesti", "Kuhlmann").any { f.name.startsWith(it) } }.forEach { f -> EpubBook(f).use { b ->
            val c = b.spine.indices.map { b.chapter(it) }.sortedBy { it.length }.let { it[it.size * 3 / 4] }
            File(dir, f.name.take(5).trim() + ".chapter").writeText(c.body)
        } }
    }
}
