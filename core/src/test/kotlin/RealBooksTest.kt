import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.core.translate.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.*

/** Перевірка на справжніх книгах: запускається з -PbooksDir=... */
abstract class RealBooks {
    protected val books = System.getProperty("booksDir")?.let(::File)
    protected fun files(vararg ext: String) = books?.walkTopDown()?.filter { it.isFile && Converters.formatOf(it.name) in ext }?.toList().orEmpty()
    protected fun each(list: List<File>, check: (File, File) -> String) {
        val bad = ConcurrentLinkedQueue<String>()
        list.sortedByDescending { it.length() }.parallelStream().forEach { f ->
            val tmp = Files.createTempDirectory("rb").toFile()
            try { val r = check(f, tmp); println("${f.name.take(60)}: $r") } catch (e: Throwable) { bad += "${f.name}: $e\n   ${e.stackTrace.take(4).joinToString("\n   ")}" } finally { tmp.deleteRecursively() }
        }
        if (bad.isNotEmpty()) fail(bad.joinToString("\n"))
    }

    protected fun describe(epub: File): String = EpubBook(epub).use { b ->
        val ch = b.spine.indices.map { b.chapter(it) }
        assertTrue(ch.sumOf { it.length } > 0, "немає тексту")
        "«${b.metadata.title.take(40)}» ${b.metadata.authors.take(1)} ${b.metadata.language} розділів=${ch.size} блоків=${ch.sumOf { it.blocks.size }} символів=${ch.sumOf { it.length }} зміст=${b.toc.size} без адреси=${b.toc.count { it.spineIndex < 0 }} обкладинка=${b.coverPath != null}"
    }

}

class RealEpubTest : RealBooks() {
    @Test fun epubsOpen() = each(files("epub")) { f, _ -> describe(f) }

}

class RealConvertTest : RealBooks() {
    @Test fun othersConvert() = each(files("fb2", "rtf", "mobi", "txt") + files("docx").shuffled(kotlin.random.Random(1)).take(40) + files("html").shuffled(kotlin.random.Random(1)).take(40)) { f, tmp ->
        val out = File(tmp, "o.epub"); Converters.toEpub(f, out); describe(out)
    }

}

abstract class RealTranslate(private val shard: Int) : RealBooks() {
    /** Повний прохід із фіктивним перекладачем: структура, зображення та код мають лишитися на місці. */
    @Test fun translationKeepsStructure() = each(files("epub").filter { it.length() < 40_000_000 }.sortedBy { it.name }.filterIndexed { i, _ -> i % 2 == shard }) { f, tmp ->
        f.copyTo(File(tmp, "source.epub"))
        val job = TranslationJob(tmp, TranslationOptions(source = "en"))
        runBlocking { job.run(FakeLlm(), null) {} }
        EpubBook(f).use { a -> EpubBook(job.result).use { b ->
            assertEquals(a.entryNames().toSet(), b.entryNames().toSet()); assertEquals(a.spine.size, b.spine.size); assertEquals(a.toc.size, b.toc.size)
            var tags = 0; var units = 0
            for (p in a.spine) {
                val x = a.xml(p.path); val y = b.xml(p.path)
                for (t in listOf("img", "table", "tr", "td", "pre", "code", "svg", "math", "p", "h1", "h2", "li", "br")) {
                    // Порожній <code/> без id нічого не показує, тож перекладач його прибирає.
                    fun count(d: org.jsoup.nodes.Element) = d.byLocal(t).count { t != "code" || it.id().isNotEmpty() || it.childNodeSize() > 0 }
                    assertEquals(count(x), count(y), "${p.path} <$t>"); tags += count(x)
                }
                val ids = y.getAllElements().mapTo(HashSet()) { it.id() }
                x.getAllElements().filter { it.id().isNotEmpty() }.forEach { assertTrue(it.id() in ids, "${p.path} зник id ${it.id()}") }
                assertEquals(x.byLocal("pre").map { it.wholeText() }, y.byLocal("pre").map { it.wholeText() }, p.path)
                units += y.text().split("[uk]").size - 1
            }
            "фрагментів=$units тегів=$tags"
        } }
    }
}

class RealTranslateATest : RealTranslate(0)
class RealTranslateBTest : RealTranslate(1)
