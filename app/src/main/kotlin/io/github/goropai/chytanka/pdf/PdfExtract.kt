package io.github.goropai.chytanka.pdf

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDSimpleFont
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitWidthDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import com.tom_roush.pdfbox.util.Vector
import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.TitlePage
import io.github.goropai.chytanka.core.book.guessLanguage
import io.github.goropai.chytanka.core.convert.NoTextLayer
import io.github.goropai.chytanka.core.convert.PdfImage
import io.github.goropai.chytanka.core.convert.PdfLine
import io.github.goropai.chytanka.core.convert.PdfOutline
import io.github.goropai.chytanka.core.convert.PdfPageText
import io.github.goropai.chytanka.core.convert.PdfReflow
import io.github.goropai.chytanka.core.convert.PdfSymbols
import java.io.File
import java.io.StringWriter

/** PDF → EPUB. Кодування зображень залежить від платформи, тому передається ззовні. */
object PdfExtract {
    private fun load(source: File, tempDir: File) = PDDocument.load(source, "", MemoryUsageSetting.setupMixed(48L shl 20).setTempDir(tempDir))

    private fun blank(doc: PDDocument, n: Int) = runCatching { Collector({ null }, HashMap()).page(doc, n) }.getOrElse { if (it is InterruptedException) throw it; null }.let { p -> p == null || p.lines.sumOf { l -> l.text.count(Char::isLetterOrDigit) } < 20 }

    /** Номери сторінок (з нуля) без текстового шару та кількість усіх сторінок. */
    fun textless(source: File, tempDir: File, onPage: (Int, Int) -> Unit = { _, _ -> }): Pair<List<Int>, Int> = load(source, tempDir).use { doc ->
        (1..doc.numberOfPages).filter { n -> onPage(n, doc.numberOfPages); blank(doc, n) }.map { it - 1 } to doc.numberOfPages
    }

    class Head(val pages: List<PdfPageText>, val title: String?, val author: String?)
    /** Перші сторінки та властивості файлу: за ними визначаємо назву й авторів. */
    fun head(source: File, tempDir: File, count: Int = 8): Head = load(source, tempDir).use { doc ->
        val pages = (1..minOf(count, doc.numberOfPages)).map { n -> runCatching { Collector({ null }, HashMap()).page(doc, n) }.getOrElse { if (it is InterruptedException) throw it; PdfPageText(emptyList(), emptyList(), 600f, 800f) } }
        Head(pages, runCatching { doc.documentInformation?.title }.getOrNull(), runCatching { doc.documentInformation?.author }.getOrNull())
    }

    /** [scans] - розпізнані сторінки за номером з нуля: вони замінюють відповідні сторінки PDF. */
    fun toEpub(source: File, target: File, tempDir: File, encode: (PDImageXObject) -> ByteArray?, scans: Map<Int, PdfPageText> = emptyMap(), name: Pair<String, List<String>>? = null, onPage: (Int, Int) -> Unit = { _, _ -> }) {
        load(source, tempDir).use { doc ->
            val count = doc.numberOfPages
            // Скан видно за кількома сторінками; тоді не витрачаємо час на розкодування всіх знімків.
            if (scans.isEmpty() && count > 0 && (0 until 12).map { 1 + it * (count - 1) / 11 }.distinct().all { blank(doc, it) } && (1..count).all { onPage(it, count); blank(doc, it) }) throw NoTextLayer()
            val seen = HashMap<COSBase, Int>()
            val pages = ArrayList<PdfPageText>()
            for (n in 1..doc.numberOfPages) {
                onPage(n, doc.numberOfPages)
                pages += scans[n - 1] ?: runCatching { Collector(encode, seen).page(doc, n) }.getOrElse { if (it is InterruptedException) throw it; PdfPageText(emptyList(), emptyList(), 600f, 800f) }
            }
            val outline = ArrayList<PdfOutline>()
            runCatching { doc.documentCatalog.documentOutline?.let { walk(doc, it, 0, outline) } }
            val info = doc.documentInformation
            val found = name ?: TitlePage.find(pages.take(8), info?.title, info?.author, source.nameWithoutExtension).let { it.title to it.authors }
            val meta = BookMetadata(found.first, found.second, guessLanguage(pages.drop(pages.size / 3).take(20).joinToString(" ") { p -> p.blocks?.joinToString(" ") { it.html.replace(tags, " ") } ?: p.lines.joinToString(" ") { it.text } }))
            PdfReflow(pages, outline, meta, scans.isNotEmpty()).write(target)
        }
    }

    private val tags = Regex("<[^>]*>")

    private fun walk(doc: PDDocument, node: PDOutlineNode, depth: Int, out: MutableList<PdfOutline>) {
        for (i in node.children()) {
            val page = runCatching { i.findDestinationPage(doc)?.let { doc.pages.indexOf(it) } }.getOrNull() ?: -1
            if (page >= 0 && !i.title.isNullOrBlank()) out += PdfOutline(PdfSymbols.clean(i.title.trim()) { "" }.replace('\u00A0', ' '), page, depth, runCatching { top(doc, i, page) }.getOrNull())
            if (depth < 5 && out.size < 3000) walk(doc, i, depth + 1, out)
        }
    }

    /** Відстань від верху сторінки до місця, куди веде закладка. */
    private fun top(doc: PDDocument, i: PDOutlineItem, page: Int): Float? {
        var d = i.destination ?: (i.action as? PDActionGoTo)?.destination
        if (d is PDNamedDestination) d = doc.documentCatalog.findNamedDestinationPage(d)
        val y = when (d) { is PDPageXYZDestination -> d.top; is PDPageFitWidthDestination -> d.top; else -> -1 }; val p = doc.getPage(page)
        return if (y <= 0 || p.rotation % 360 != 0) null else (p.cropBox.upperRightY - y).takeIf { it >= 0 && it < p.cropBox.height }
    }

    private class Collector(val encode: (PDImageXObject) -> ByteArray?, val seen: MutableMap<COSBase, Int>) : PDFTextStripper() {
        private val lines = ArrayList<PdfLine>()
        private val images = ArrayList<PdfImage>()
        private val sb = StringBuilder()
        private val pos = ArrayList<TextPosition>()
        private var height = 0f; private var width = 0f

        fun page(doc: PDDocument, n: Int): PdfPageText {
            val box = doc.getPage(n - 1).cropBox
            val rotated = doc.getPage(n - 1).rotation % 180 != 0
            width = if (rotated) box.height else box.width; height = if (rotated) box.width else box.height
            startPage = n; endPage = n
            upright = ((doc.getPage(n - 1).rotation % 360 + 360) % 360).toFloat()
            writeText(doc, StringWriter())
            flush()
            sideways()
            return PdfPageText(lines.map(::marked), images, width, height)
        }

        /** Браузери малюють маркери списків кружечками, а не символами: [ліво, право, середина по вертикалі]. */
        private val dots = ArrayList<FloatArray>()
        private val path = ArrayList<Float>(); private var curves = 0

        private fun marked(l: PdfLine): PdfLine {
            if (dots.none { it[1] <= l.x && l.x - it[0] < l.size * 2.5f && it[2] < l.y && it[2] > l.y - l.size }) return l
            return PdfLine("• " + l.text.trimStart(), l.x, l.y, l.right, l.size, l.bold, l.mono)
        }

        private fun draw(op: String, args: List<COSBase>) {
            when (op) {
                "m", "l", "c", "v", "y" -> if (path.size < 200) { args.forEach { path += (it as COSNumber).floatValue() }; if (op == "c") curves++ }
                "f", "F", "f*", "B", "B*", "b", "b*" -> {
                    if (curves >= 4 && path.size in 24..199) {
                        val m = graphicsState.currentTransformationMatrix
                        val points = path.chunked(2) { m.transform(Vector(it[0], it[1])) }
                        val left = points.minOf { it.x }; val right = points.maxOf { it.x }; val low = points.minOf { it.y }; val high = points.maxOf { it.y }
                        val w = right - left; val h = high - low
                        if (w in 1.5f..9f && h in w * .8f..w * 1.25f) dots += floatArrayOf(left, right, height - (low + high) / 2)
                    }
                    path.clear(); curves = 0
                }
                "n", "S", "s" -> { path.clear(); curves = 0 }
            }
        }

        /** Текст, повернутий відносно сторінки (таблиця боком): PDFBox ріже такі рядки посеред слів, тому складаємо їх самі. */
        private val turned = ArrayList<TextPosition>(); private var upright = 0f

        override fun processTextPosition(t: TextPosition) { if (t.dir != upright) turned += t else super.processTextPosition(t) }

        private fun sideways() {
            var last: TextPosition? = null
            for (t in turned) {
                last?.let { p ->
                    val gap = t.xDirAdj - (p.xDirAdj + p.widthDirAdj); val em = maxOf(p.heightDir, t.heightDir) * 1.4f
                    if (t.dir != p.dir || kotlin.math.abs(t.yDirAdj - p.yDirAdj) > em * .4f || gap > em * 1.5f || gap < -em * .7f) flush()
                    else if (gap > em * .16f && !sb.endsWith(" ") && !t.unicode.isNullOrBlank()) sb.append(' ')
                }
                writeString(t.unicode.orEmpty(), mutableListOf(t)); last = t
            }
            flush(); turned.clear()
        }

        override fun writeString(text: String, positions: MutableList<TextPosition>) {
            pos += positions
            // Символ під номером i належить позиції at[i], якщо текст не змінився під час нормалізації.
            val at = if (positions.sumOf { it.unicode?.length ?: 0 } == text.length) positions.flatMap { p -> List(p.unicode?.length ?: 0) { p } } else null
            val fixed = if (at == null || '\uFFFD' !in text) text else buildString(text.length) { text.forEachIndexed { i, c -> append(if (c == '\uFFFD') byCode(at[i]) ?: c else c) } }
            sb.append(PdfSymbols.clean(fixed) { (at?.get(it) ?: positions.firstOrNull())?.font?.name.orEmpty() })
        }

        /** Деякі PDF описують символ як невідомий, хоча кодування шрифту його визначає. */
        private fun byCode(p: TextPosition): Char? = runCatching {
            val font = p.font as? PDSimpleFont ?: return null
            font.glyphList.toUnicode(font.encoding.getName(p.characterCodes.single()))?.singleOrNull()
        }.getOrNull()
        override fun writeWordSeparator() { sb.append(' ') }
        override fun writeLineSeparator() = flush()

        private fun flush() {
            val text = sb.toString().replace('\u0000', ' '); sb.clear()
            val p = pos.filter { !it.unicode.isNullOrBlank() }
            if (p.isNotEmpty() && text.isNotBlank()) {
                fun share(test: (String) -> Boolean) = p.count { t -> test(t.font?.name.orEmpty().lowercase()) } * 2 > p.size
                lines += PdfLine(
                    text, p.minOf { it.xDirAdj }, p.first().yDirAdj, p.maxOf { it.xDirAdj + it.widthDirAdj },
                    p.map { it.fontSizeInPt.takeIf { s -> s > 1.5f } ?: it.heightDir * 1.4f }.sorted()[p.size / 2],
                    share { "bold" in it || "black" in it || "semibold" in it || "heavy" in it },
                    share { f -> listOf("mono", "courier", "consol", "code", "menlo", "typewriter", "cmtt").any { it in f } },
                )
            }
            pos.clear()
        }

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
            runCatching { draw(operator.name, operands) }
            if (operator.name == "Do") runCatching {
                val name = operands.firstOrNull() as? COSName ?: return@runCatching
                val image = resources.getXObject(name) as? PDImageXObject ?: return@runCatching
                val m = graphicsState.currentTransformationMatrix
                val w = kotlin.math.abs(m.scalingFactorX); val h = kotlin.math.abs(m.scalingFactorY)
                // Дрібні значки, лінії та фони, що повторюються на сторінках, пропускаємо.
                val count = seen.merge(image.cosObject, 1, Int::plus)!!
                if (w < 40 || h < 30 || image.width < 60 || image.height < 40 || count > 2) return@runCatching
                encode(image)?.let { images += PdfImage(it, height - m.translateY - h) }
            }
            super.processOperator(operator, operands)
        }
    }
}
