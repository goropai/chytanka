import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.convert.ScanJob
import io.github.goropai.chytanka.data.Book
import io.github.goropai.chytanka.ocr.OcrRunner
import io.github.goropai.chytanka.ocr.OcrStore
import io.github.goropai.chytanka.pdf.PdfExtract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Справжнє розпізнавання на пристрої. Запуск: ./gradlew :app:connectedDebugAndroidTest (потрібен інтернет для даних мови). */
class OcrDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation(); private val c = inst.targetContext

    /** Частка помилкових символів: відстань редагування до довжини еталона. */
    private fun errors(x: String, y: String): Float {
        val a = x.replace('’', '\''); val b = y.replace('’', '\'')
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { val cur = IntArray(b.length + 1); cur[0] = i; for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1); prev = cur }
        return prev[b.length] / a.length.toFloat()
    }

    private fun check(name: String, language: String, pages: Int, pictures: Int) = runBlocking {
        PDFBoxResourceLoader.init(c)
        val pdf = File(c.cacheDir, "$name.pdf"); inst.context.assets.open("$name.pdf").use { i -> pdf.outputStream().use { i.copyTo(it) } }
        val want = inst.context.assets.open("$name.txt").bufferedReader().readLines().filter { it.isNotBlank() }
        val store = OcrStore(c, Book(id = 990_001, path = pdf.path, format = "pdf", size = 0, modified = 0, added = 0, title = name)); store.clear()
        try {
            assertEquals((0 until pages).toList(), PdfExtract.textless(pdf, c.cacheDir).first)
            val job = ScanJob(OcrRunner.DEVICE, language, true, (0 until pages).toList()); store.job = job
            val t = System.currentTimeMillis(); OcrRunner(c, store) {}.run(job); val ms = System.currentTimeMillis() - t
            (0 until pages).forEach { n -> Log.i("OcrTest", File(store.dir, "p%05d.json".format(n)).readText().let { j -> "сторінка ${n + 1}: " + j.substringAfter("\"pictures\"", "без зображень") }) }
            val out = File(c.cacheDir, "$name.epub"); PdfExtract.toEpub(pdf, out, c.cacheDir, { null }, store.pages())
            EpubBook(out).use { e ->
                val blocks = e.spine.flatMap { s -> e.xml(s.path).body().children().map { it.tagName() to it.text() } }; val text = blocks.map { it.second }
                blocks.forEach { Log.i("OcrTest", "${it.first}|${it.second}") }
                val rate = want.map { w -> text.minOf { errors(w, it) } }
                Log.i("OcrTest", "$name: $ms мс разом із запуском, помилок по абзацах: ${rate.joinToString { "%.3f".format(it) }}")
                assertTrue(rate.toString(), rate.average() < .01 && rate.all { it < .035 })
                assertEquals(pictures, e.manifest.count { it.mediaType.startsWith("image/") }); assertEquals(pages, e.spine.size)
                assertTrue(blocks.none { it.second in listOf("Оповідання про море", "1", "2", "3") })
                if (name == "qa_scan") assertTrue(text.any { "Гас піднімався" in it })
            }
        } finally { store.clear() }
    }

    @Test fun ukrainianScan() = check("qa_scan", "uk", 3, 3)
    @Test fun englishScan() = check("qa_scan_en", "en", 1, 1)
}
