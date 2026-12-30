package io.github.goropai.chytanka.core.convert

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Слово, знайдене на знімку сторінки; координати в пікселях, [conf] від 0 до 100. */
class ScanWord(val text: String, val conf: Float, val left: Int, val top: Int, val right: Int, val bottom: Int)

@Serializable data class ScanBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    fun meets(o: ScanBox) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
    fun join(o: ScanBox) = ScanBox(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
    /** Яка частка прямокутника [o] лежить усередині. */
    fun holds(o: ScanBox) = max(0, min(right, o.right) - max(left, o.left)).toLong() * max(0, min(bottom, o.bottom) - max(top, o.top)) / max(1L, o.width.toLong() * o.height).toFloat()
}

@Serializable data class ScanLine(val text: String, val x: Float, val y: Float, val right: Float, val size: Float)
/** Зображення сторінки: ім'я файлу з вирізаним фрагментом і відстань від верху. */
@Serializable data class ScanPicture(val file: String, val y: Float)
/** Блок, розпізнаний ШІ. type: heading, text, image. [open] - абзац продовжує попередню сторінку. */
@Serializable data class ScanBlock(val type: String, val html: String = "", val level: Int = 0, val open: Boolean = false, val file: String? = null)
/** Готова сторінка: або рядки з координатами (розпізнано на телефоні), або готові блоки (ШІ). Розміри в пунктах. */
@Serializable data class ScanPage(val width: Float, val height: Float, val lines: List<ScanLine> = emptyList(), val pictures: List<ScanPicture> = emptyList(), val blocks: List<ScanBlock>? = null)

/** Відокремлює на знімку сторінки текст від зображень і відновлює розміри шрифту. */
object ScanLayout {
    class Result(val lines: List<ScanLine>, val pictures: List<ScanBox>)
    private class Line(val words: List<ScanWord>) {
        val box = words.map { ScanBox(it.left, it.top, it.right, it.bottom) }.reduce(ScanBox::join)
        /** Частка ширини, зайнята словами: у таблицях і підписах на схемах вона мала. */
        val dense = words.filter { it.text.any(Char::isLetterOrDigit) }.sumOf { it.right - it.left } / max(1, box.width).toFloat()
    }

    /** [luma] - яскравість пікселів 0..255 рядками, [dpi] - роздільність знімка. */
    fun analyze(luma: ByteArray, width: Int, height: Int, dpi: Float, found: List<List<ScanWord>>): Result {
        val lines = found.mapNotNull { l -> l.filter { it.text.isNotBlank() && it.conf >= 25 }.takeIf { w -> w.isNotEmpty() && w.map { it.conf * it.text.length }.sum() / w.sumOf { it.text.length } >= 45 && w.any { x -> x.text.any(Char::isLetterOrDigit) } }?.let(::Line) }
        val pictures = pictures(luma, width, height, lines)
        val page = ScanBox(0, 0, width, height)
        // Суцільна ілюстрація чи обкладинка: дрібні написи лишаємо частиною зображення.
        pictures.singleOrNull()?.let { p -> if (page.width * .7f < p.width && page.height * .7f < p.height && lines.count { it.words.size >= 5 } < 6) return Result(emptyList(), listOf(page)) }
        val text = lines.filter { l -> pictures.none { it.holds(l.box) > .5f } }
        // Легкий перекіс аркуша: нахил рядків вирівнюємо, інакше абзацні відступи губляться.
        val tilt = text.filter { it.words.size >= 4 && it.box.width > width / 4 }.map { l ->
            val a = l.words.first(); val b = l.words.last(); (base(b) - base(a)) / (b.right - a.left)
        }.sorted().let { if (it.size < 4) 0f else it[it.size / 2].takeIf { t -> abs(t) < .06f } ?: 0f }
        val k = 72f / dpi
        val out = text.map { l ->
            val cy = l.words.map { base(it) }.sorted()[l.words.size / 2]; val left = l.box.left + cy * tilt; val y = cy - (l.box.left + l.box.right) / 2f * tilt
            ScanLine(join(l.words), left * k, y * k, (l.box.right + cy * tilt) * k, size(l.words) * k)
        }
        return Result(alignLeft(out, width * k), pictures)
    }

    private const val LOW = "gjpqyруцщдф,;()[]{}"
    private const val TALL = "bdfhkltiбфйїіёґ()[]{}|/!?\"'«»"
    private fun drops(s: String) = s.lowercase().any { it in LOW }
    private fun rises(s: String) = s.any { it.isUpperCase() || it.isDigit() || it in TALL }

    /** Базова лінія слова: у літер із нижніми виносними вона вища за край рамки. */
    private fun base(w: ScanWord) = if (drops(w.text)) w.bottom - (w.bottom - w.top) * (if (rises(w.text)) .23f else .3f) else w.bottom.toFloat()

    /** Кегль із висоти рамок: висота слова залежить від того, які в ньому літери. */
    private fun size(words: List<ScanWord>): Float {
        val good = words.filter { it.text.count(Char::isLetterOrDigit) >= 2 }.ifEmpty { words }
        val all = good.map { w -> (w.bottom - w.top) / when { rises(w.text) && drops(w.text) -> .92f; rises(w.text) -> .7f; drops(w.text) -> .68f; else -> .48f } }.sorted()
        return all[all.size / 2]
    }

    private fun join(words: List<ScanWord>) = words.joinToString(" ") { letters(it.text) }.replace('¬', '-').replace(apostrophe, "’").trim()
    private val apostrophe = Regex("(?<=[А-Яа-яІіЇїЄєҐґ])['`‘](?=[А-Яа-яІіЇїЄєҐґ])")

    /** У слові з кириличних літер поодинокі латинські двійники - помилка розпізнавання, і навпаки. */
    fun letters(s: String): String {
        val cyr = s.count { it in 'Ѐ'..'ӿ' }; val lat = s.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (cyr == 0 || lat == 0) return s
        // Вирішує літера, що не має двійника в іншій абетці: «н» буває лише в кириличному слові, «r» - лише в латинському.
        val onlyCyr = s.any { it in 'Ѐ'..'ӿ' && it !in CYRILLIC }; val onlyLat = s.any { (it in 'a'..'z' || it in 'A'..'Z') && it !in LATIN }
        if (onlyCyr && onlyLat) return s
        val (from, to) = if (onlyCyr || !onlyLat && cyr >= lat) LATIN to CYRILLIC else CYRILLIC to LATIN
        return buildString { s.forEach { c -> val i = from.indexOf(c); append(if (i >= 0) to[i] else c) } }
    }
    /**
     * Латинське слово серед кирилиці, усі літери якого мають кириличних двійників («Tac» замість «Гас»), варто прочитати ще раз
     * лише кириличною моделлю. [again] - її відповідь: якщо вона відрізняється не тільки абеткою, перше прочитання було помилкою.
     */
    fun doubtful(word: String, line: List<String>) = word.count(Char::isLetter) >= 2 && word.all { !it.isLetter() || it in LATIN } && line.sumOf { t -> t.count { it in 'Ѐ'..'ӿ' } } > line.sumOf { t -> t.count { it in 'a'..'z' || it in 'A'..'Z' } }
    fun second(word: String, again: String) = if (again.any { it in 'Ѐ'..'ӿ' } && again != word.map { c -> LATIN.indexOf(c).let { if (it >= 0) CYRILLIC[it] else c } }.joinToString("")) again else word

    private const val LATIN = "aceiopxyABCEHIKMOPTXY"
    private const val CYRILLIC = "асеіорхуАВСЕНІКМОРТХУ"

    /** Ліві краї рядків «тремтять» на кілька пікселів; зводимо їх до спільних вертикалей. */
    private fun alignLeft(lines: List<ScanLine>, width: Float): List<ScanLine> {
        val groups = ArrayList<MutableList<ScanLine>>()
        for (l in lines.sortedBy { it.x }) groups.lastOrNull()?.takeIf { l.x - it[0].x < width * .012f }?.add(l) ?: groups.add(mutableListOf(l))
        val at = HashMap<ScanLine, Float>(); groups.forEach { g -> val x = g[g.size / 2].x; g.forEach { at[it] = x } }
        return lines.map { it.copy(x = at.getValue(it)) }
    }

    /** Зображення - те чорнило, яке не стало текстом: клітинки поза словами зливаємо в суцільні області. */
    private fun pictures(luma: ByteArray, width: Int, height: Int, lines: List<Line>): List<ScanBox> {
        val cell = max(4, width / 160); val cols = (width + cell - 1) / cell; val rows = (height + cell - 1) / cell
        val histogram = IntArray(256); for (i in luma.indices step 7) histogram[luma[i].toInt() and 255]++
        // Тло - найчастіша яскравість паперу; відскановане фото може зайняти більшу частину аркуша, тому шукаємо лише серед світлих.
        val paper = (110..255).maxByOrNull { v -> (max(0, v - 2)..min(255, v + 2)).sumOf { histogram[it] } }?.takeIf { v -> (max(0, v - 8)..min(255, v + 8)).sumOf { histogram[it] } > luma.size / 7 / 20 } ?: 255
        val dark = paper * .74f
        val ink = IntArray(cols * rows)
        for (y in 0 until height) { val r = y / cell * cols; for (x in 0 until width) if ((luma[y * width + x].toInt() and 255) < dark) ink[r + x / cell]++ }
        val on = BooleanArray(cols * rows) { ink[it] > cell * cell / 40 }
        for (l in lines) for (w in l.words) if (w.text.any(Char::isLetterOrDigit)) {
            val pad = (w.bottom - w.top) / 5
            for (y in max(0, (w.top - pad) / cell)..min(rows - 1, (w.bottom + pad) / cell)) for (x in max(0, (w.left - pad) / cell)..min(cols - 1, (w.right + pad) / cell)) on[y * cols + x] = false
        }
        val seen = BooleanArray(cols * rows); val stack = IntArray(cols * rows); val boxes = ArrayList<Pair<ScanBox, Int>>()
        for (s in on.indices) if (on[s] && !seen[s]) {
            var n = 0; var top = rows; var bottom = 0; var left = cols; var right = 0; var count = 0
            stack[n++] = s; seen[s] = true
            while (n > 0) {
                val c = stack[--n]; val cy = c / cols; val cx = c % cols; count++
                top = min(top, cy); bottom = max(bottom, cy); left = min(left, cx); right = max(right, cx)
                for (dy in -2..2) for (dx in -2..2) { val y = cy + dy; val x = cx + dx; if (y in 0 until rows && x in 0 until cols) { val i = y * cols + x; if (on[i] && !seen[i]) { seen[i] = true; stack[n++] = i } } }
            }
            boxes += ScanBox(left * cell, top * cell, min(width, (right + 1) * cell), min(height, (bottom + 1) * cell)) to count
        }
        // Тінь корінця чи край аркуша: вузька смуга, притиснута до краю знімка.
        fun shadow(b: ScanBox) = (b.left <= cell || b.right >= width - cell) && b.width < width * .1f || (b.top <= cell || b.bottom >= height - cell) && b.height < height * .06f
        var parts = boxes.filter { (b, n) -> n >= 3 && !shadow(b) }
        // Схема складається з окремих фігур, тому близькі області об'єднуємо, доки є що.
        val near = width / 45
        while (true) {
            val merged = ArrayList<Pair<ScanBox, Int>>()
            for ((b, n) in parts) {
                val i = merged.indexOfFirst { (o, _) -> ScanBox(o.left - near, o.top - near, o.right + near, o.bottom + near).meets(b) }
                if (i < 0) merged += b to n else merged[i] = merged[i].first.join(b) to merged[i].second + n
            }
            if (merged.size == parts.size) break
            parts = merged
        }
        // Написи в сусідніх фігурах схеми зчитуються як один рядок із великими проміжками: він показує, що фігури належать одному рисунку.
        for (l in lines) {
            val hit = parts.filter { (b, _) -> l.words.any { w -> b.holds(ScanBox(w.left, w.top, w.right, w.bottom)) > .5f } }
            val inside = l.words.count { w -> hit.any { (b, _) -> b.holds(ScanBox(w.left, w.top, w.right, w.bottom)) > .5f } }
            if (hit.size > 1 && l.dense < .7f && inside * 2 >= l.words.size) parts = parts - hit.toSet() + (hit.map { it.first }.fold(l.box, ScanBox::join) to hit.sumOf { it.second })
        }
        return parts.filter { (b, n) ->
            if (b.width < width * .07f || b.height < height * .025f || n < 12) return@filter false
            // Рамка чи підкладка навколо звичайних абзаців - не зображення; у таблиці між словами великі проміжки.
            val inside = lines.filter { b.holds(it.box) > .5f }; val prose = inside.count { it.words.size >= 4 && it.box.width > b.width * .55f && it.dense > .6f }
            val solid = n * cell.toFloat() * cell / (b.width.toFloat() * b.height)
            !(prose >= 2 && prose * 2 >= inside.size && solid < .35f)
        }.map { (b, _) ->
            // Підписи, що виступають за край схеми, забираємо разом із нею.
            var box = b; for (l in lines) { val h = b.holds(l.box); if (h > .3f && l.box.width < b.width * .6f) box = box.join(l.box) }
            val m = cell; ScanBox(max(0, box.left - m), max(0, box.top - m), min(width, box.right + m), min(height, box.bottom + m))
        }.sortedBy { it.top }
    }

    /**
     * Зводить розміри рядків усієї книги до кількох кеглів, бо виміри за рамками слів похитуються,
     * і повертає сторінки у вигляді, придатному для [PdfReflow].
     */
    fun pages(scans: List<ScanPage>, image: (String) -> ByteArray?): List<PdfPageText> {
        val lines = scans.flatMap { it.lines }
        val body = lines.sortedBy { it.size }.let { l -> val half = l.sumOf { it.text.length } / 2; var n = 0; l.firstOrNull { n += it.text.length; n >= half }?.size } ?: 10f
        fun even(s: Float): Float { val r = s / body; return if (r in .84f..1.24f) body else (body * Math.pow(1.18, (ln(r) / ln(1.18f)).roundToInt().toDouble())).toFloat() }
        return scans.map { p ->
            PdfPageText(p.lines.map { PdfLine(it.text, it.x, it.y, it.right, even(it.size), bold = false, mono = false) }, p.pictures.mapNotNull { i -> image(i.file)?.let { PdfImage(it, i.y) } }, p.width, p.height,
                p.blocks?.map { b -> PdfBlock(b.type, b.html, b.level, b.open, b.file?.let(image)) })
        }
    }
}

/** Розпізнавання однієї книги. [engine]: «device» або рушій ШІ («geminiFree/gemini-helium»); [pages] - номери сторінок без тексту, з нуля. */
@Serializable data class ScanJob(val engine: String, val language: String, val english: Boolean, val pages: List<Int>, val done: Boolean = false, val message: String? = null, val replaced: Int = 0)
