import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.pdf.PdfExtract
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

class RealPdfTest : RealBooks() {
    @Test fun pdfsBecomeEpubs() = each(files("pdf").filter { it.length() < 15_000_000 }.shuffled(kotlin.random.Random(3)).take(10)) { f, tmp ->
        val out = File(tmp, "o.epub")
        try {
            PdfExtract.toEpub(f, out, tmp, { img -> runCatching { ByteArrayOutputStream().also { ImageIO.write(img.image, "png", it) }.toByteArray() }.getOrNull() })
        } catch (e: java.io.IOException) { if ("текстового шару" in e.message.orEmpty()) return@each "скан"
            if (f.inputStream().use { s -> s.readNBytes(1024).toString(Charsets.ISO_8859_1) }.contains("%PDF").not()) return@each "це не PDF: файл пошкоджений або недовантажений"
            throw e }
        System.getProperty("keepDir")?.let { out.copyTo(File(it, f.nameWithoutExtension.take(40) + ".epub"), true) }
        describe(out) + " зображень=" + EpubBook(out).use { b -> b.manifest.count { it.mediaType.startsWith("image/") } }
    }
}
