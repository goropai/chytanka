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

@Serializable data class ScanLine(val text: String, val x: Float, val y: Float, val right: Float, val size: Float,
    /** Товщина штриха відносно кегля: жирні заголовки помітно темніші за основний текст. */
    val stroke: Float = 0f)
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
    fun analyze(luma: ByteArray, width: Int, height: Int, dpi: Float, found: List<List<ScanWord>>, leaders: List<ScanBox> = emptyList()): Result {
        fun sure(w: List<ScanWord>) = w.map { it.conf * it.text.length }.sum() / max(1, w.sumOf { it.text.length })
        val read = found.mapNotNull { l ->
            val some = l.filter { it.text.isNotBlank() }
            // У впевнено прочитаному рядку сумнівне слово (часто іншомовне) краще за пропуск у реченні.
            val keep = if (sure(some) >= 75) some.filter { it.conf >= 25 || it.conf >= 10 && it.text.count(Char::isLetter) >= 3 } else some.filter { it.conf >= 25 }
            keep.takeIf { w -> w.isNotEmpty() && sure(w) >= 45 && w.any { x -> x.text.any(Char::isLetterOrDigit) } }
        }
        val lines = cased(stitch(entries(read, leaders))).map(::Line)
        val pictures = pictures(luma, width, height, lines)
        val page = ScanBox(0, 0, width, height)
        // Суцільна ілюстрація чи обкладинка: дрібні написи лишаємо частиною зображення.
        pictures.singleOrNull()?.let { p -> if (page.width * .7f < p.width && page.height * .7f < p.height && lines.count { it.words.size >= 5 } < 6) return Result(emptyList(), listOf(page)) }
        val text = lines.filter { l -> pictures.none { it.holds(l.box) > .5f } }
        // Легкий перекіс аркуша: нахил рядків вирівнюємо, інакше абзацні відступи губляться.
        val tilt = text.filter { it.words.size >= 4 && it.box.width > width / 4 }.map { l ->
            val a = l.words.first(); val b = l.words.last(); (base(b) - base(a)) / (b.right - a.left)
        }.sorted().let { if (it.size < 4) 0f else it[it.size / 2].takeIf { t -> abs(t) < .06f } ?: 0f }
        val k = 72f / dpi; val dark = paper(luma) * .74f
        val out = text.map { l ->
            val cy = l.words.map { base(it) }.sorted()[l.words.size / 2]; val left = l.box.left + cy * tilt; val y = cy - (l.box.left + l.box.right) / 2f * tilt
            ScanLine(join(l.words), left * k, y * k, (l.box.right + cy * tilt) * k, size(l.words) * k, stroke(luma, width, dark, l.words) / size(l.words))
        }
        return Result(alignLeft(out, width * k), pictures)
    }

    /** Усі прочитані рядки з кеглем, навіть написи поверх ілюстрації: на обкладинці саме вони є назвою. */
    fun plain(found: List<List<ScanWord>>, dpi: Float): List<PdfLine> { val k = 72f / dpi
        return found.map { l -> l.filter { it.conf >= 50 && it.text.any(Char::isLetterOrDigit) } }.filter { it.isNotEmpty() }.map { l -> val b = Line(l).box; PdfLine(join(l), b.left * k, base(l.first()) * k, b.right * k, size(l) * k, bold = false, mono = false) } }

    private const val LOW = "gjpqyруцщдфQЦЩД,;()[]{}"
    private const val TALL = "bdfhkltiбфйїіёґ()[]{}|/!?\"'«»"
    private fun drops(s: String) = s.any { it in LOW }
    private fun rises(s: String) = s.any { it.isUpperCase() || it.isDigit() || it in TALL }

    /** Базова лінія слова: у літер із нижніми виносними вона вища за край рамки. */
    private fun base(w: ScanWord) = if (drops(w.text)) w.bottom - (w.bottom - w.top) * (if (rises(w.text)) .23f else .3f) else w.bottom.toFloat()

    /** Висота рамки слова в частках кегля. */
    private fun part(s: String) = when { rises(s) && drops(s) -> .92f; rises(s) -> .7f; drops(s) -> .68f; else -> .48f }

    /**
     * Крапки змісту («Вступ ........ 5») збивають розпізнавання всього рядка, тому їх треба стерти зі знімка [luma] до нього.
     * Повертає місця стертих рядів. Крапки шукаємо як окремі дрібні плями, що йдуть поспіль на одній висоті.
     */
    fun leaders(luma: ByteArray, width: Int, height: Int, dpi: Float): List<ScanBox> {
        val dark = paper(luma) * .74f; val most = max(3, (dpi * .042f).roundToInt()); val step = dpi * .1f
        fun ink(x: Int, y: Int) = (luma[y * width + x].toInt() and 255) < dark
        val dots = ArrayList<ScanBox>(); val known = HashSet<Long>(); val side = most * 2 + 3; val seen = BooleanArray(side * side); val stack = IntArray(side * side)
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            if (!ink(x, y) || ink(x - 1, y) || ink(x, y - 1)) continue
            seen.fill(false); var n = 0; val ox = x - most - 1; val oy = y - most - 1; var left = x; var right = x; var top = y; var bottom = y; var whole = true
            stack[n++] = (most + 1) * side + most + 1; seen[stack[0]] = true
            while (n > 0 && whole) {
                val c = stack[--n]; val cx = ox + c % side; val cy = oy + c / side
                left = min(left, cx); right = max(right, cx); top = min(top, cy); bottom = max(bottom, cy)
                if (right - left >= most || bottom - top >= most) { whole = false; break }
                for (dy in -1..1) for (dx in -1..1) { val nx = cx + dx; val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= width || ny >= height || !ink(nx, ny)) continue
                    val i = (ny - oy) * side + nx - ox; if (!seen[i]) { seen[i] = true; stack[n++] = i } }
            }
            if (whole && right > left && bottom > top && known.add(top.toLong() * width + left)) dots += ScanBox(left, top, right + 1, bottom + 1)
        }
        // Растр фотографії теж складається з крапок, але вони йдуть і рядами, і стовпцями.
        val grid = HashMap<Long, MutableList<ScanBox>>(); val cell = max(8, step.toInt())
        fun at(x: Int, y: Int) = (y / cell).toLong() * 100_000 + x / cell
        dots.forEach { grid.getOrPut(at(it.left, it.top)) { ArrayList() } += it }
        fun near(b: ScanBox, dx: IntRange, dy: IntRange) = dy.flatMap { y -> dx.flatMap { x -> grid[at(max(0, b.left + x * cell), max(0, b.top + y * cell))].orEmpty() } }
        val used = HashSet<ScanBox>(); val out = ArrayList<ScanBox>()
        for (first in dots.sortedBy { it.left }) {
            if (first in used) continue
            val chain = arrayListOf(first)
            while (true) { val a = chain.last()
                chain += near(a, 0..1, -1..1).filter { it.left > a.left && it.left - a.left <= step && abs(it.bottom - a.bottom) <= max(2f, most * .3f) }.minByOrNull { it.left } ?: break }
            if (chain.size < 5) continue
            val stacked = chain.count { a -> near(a, -1..1, -1..1).any { it !== a && abs(it.left - a.left) <= a.width && abs(it.top - a.top) in a.height..cell } }
            if (stacked * 4 > chain.size) continue
            used += chain; out += chain.reduce(ScanBox::join)
            val row = out.last()
            for (d in chain) for (y in max(0, d.top - 1)..min(height - 1, d.bottom)) for (x in max(0, d.left - 1)..min(width - 1, d.right)) luma[y * width + x] = -1
            pull(luma, width, height, dpi, dark, row)
        }
        return out.sortedBy { it.top }
    }

    /** Самотню цифру біля правого краю рушій пропускає, тому номер сторінки підсуваємо впритул до назви, на місце стертих крапок. */
    private fun pull(luma: ByteArray, width: Int, height: Int, dpi: Float, dark: Float, row: ScanBox) {
        val top = max(0, row.bottom - (dpi * .14f).toInt()); val bottom = min(height, row.bottom + (dpi * .035f).toInt())
        fun ink(x: Int) = (top until bottom).any { (luma[it * width + x].toInt() and 255) < dark }
        val from = (row.right + 1..min(width - 1, row.right + (dpi * .3f).toInt())).firstOrNull(::ink) ?: return
        var to = from; var x = from; while (x < width && x - to < dpi * .12f) { if (ink(x)) to = x; x++ }
        if (to - from > dpi * .11f || to >= width - 2) return
        val at = row.left + (dpi * .06f).toInt(); if (at + to - from + 2 >= from) return
        for (y in top until bottom) for (i in -1..to - from + 1) { luma[y * width + at + i] = luma[y * width + from + i]; luma[y * width + from + i] = -1 }
    }

    /** Повертає крапки в рядки змісту: назва, крапки, номер сторінки. */
    private fun entries(lines: List<List<ScanWord>>, leaders: List<ScanBox>): List<List<ScanWord>> {
        if (leaders.isEmpty()) return lines
        val out = lines.map { it.toMutableList() }.toMutableList()
        for (g in leaders) {
            fun level(w: ScanWord) = g.bottom > w.top + (w.bottom - w.top) / 3 && g.bottom < w.bottom + (w.bottom - w.top) / 3
            fun before(w: ScanWord) = level(w) && w.left < g.left && w.right <= g.left + g.height * 3
            val head = out.filter { l -> l.any(::before) }.maxByOrNull { l -> l.filter(::before).maxOf { it.right } } ?: continue
            val tail = out.flatMap { l -> l.filter { level(it) && it.left >= g.left } }
            out.forEach { it.removeAll(tail) }
            head += ScanWord("......", 100f, g.left, g.top, g.left + 1, g.bottom); head += tail
        }
        return out.filter { it.isNotEmpty() }
    }

    /** Шматки одного рядка, які рушій сприйняв як сусідні колонки: номери пунктів змісту чи списку. Між справжніми колонками проміжок більший. */
    private fun stitch(lines: List<List<ScanWord>>): List<List<ScanWord>> {
        val out = ArrayList<MutableList<ScanWord>>()
        for (l in lines) {
            val a = l.first()
            val left = out.firstOrNull { o -> val z = o.last(); val h = min(z.bottom - z.top, a.bottom - a.top).coerceAtLeast((max(z.bottom - z.top, a.bottom - a.top) * .6f).toInt())
                a.left - z.right in 0..h && min(z.bottom, a.bottom) - max(z.top, a.top) > min(z.bottom - z.top, a.bottom - a.top) * .6f }
            if (left != null) left += l else out += l.toMutableList()
        }
        return out
    }

    /** Рядок без високих літер («вильных выводов») легко сплутати з великими: у них та сама форма. Вирішує висота відносно сусідніх слів. */
    private fun cased(lines: List<List<ScanWord>>): List<List<ScanWord>> {
        fun sizes(l: List<ScanWord>) = l.filter { w -> w.conf >= 80 && w.text.count(Char::isLetter) >= 3 && w.text.drop(1).any(Char::isLowerCase) && w.text.drop(1).none(Char::isUpperCase) }.map { (it.bottom - it.top) / part(it.text) }
        val own = lines.map(::sizes); val page = own.flatten().sorted().let { if (it.size < 10) return lines else it[it.size / 2] }
        return lines.mapIndexed { i, l ->
            val size = (if (own[i].size >= 4) i..i else max(0, i - 1)..min(lines.lastIndex, i + 1)).flatMap { own[it] }.sorted().let { if (it.size < 3) page else it[it.size / 2] }
            l.map { w ->
                val small = w.text.lowercase(); val high = part(w.text); val low = part(small)
                val here = own[i].size >= 4
                if (w.conf >= (if (here) 97 else 92) || high - low < .1f || w.text.count(Char::isUpperCase) < 2) return@map w
                val h = (w.bottom - w.top) / size
                if (abs(h - low) * 2 < abs(h - high)) ScanWord(small, w.conf, w.left, w.top, w.right, w.bottom) else w
            }
        }
    }

    /** Середня товщина вертикальних штрихів: типова довжина темних відрізків уздовж рядка. */
    private fun stroke(luma: ByteArray, width: Int, dark: Float, words: List<ScanWord>): Float {
        val count = IntArray(64); var all = 0
        for (w in words) if (w.text.any(Char::isLetter)) for (y in w.top until w.bottom) {
            var run = 0
            for (x in w.left..w.right) { val i = y * width + x
                if (x < w.right && i < luma.size && (luma[i].toInt() and 255) < dark) run++ else if (run > 0) { count[min(63, run)]++; all++; run = 0 } }
        }
        var n = 0; for (i in count.indices) { n += count[i]; if (all > 0 && n * 2 >= all) return i.toFloat() }
        return 0f
    }

    /** Кегль із висоти рамок: висота слова залежить від того, які в ньому літери. */
    private fun size(words: List<ScanWord>): Float {
        val good = words.filter { it.text.count(Char::isLetterOrDigit) >= 2 && '_' !in it.text }.ifEmpty { words }
        val all = good.map { w -> (w.bottom - w.top) / part(w.text) }.sorted()
        return all[all.size / 2]
    }

    private fun join(words: List<ScanWord>) = words.mapIndexed { i, w -> if (i == 0 && words.size > 1 && w.text in marks) ScanWord("•", w.conf, w.left, w.top, w.right, w.bottom) else w }.joinToString(" ") { letters(it.text) }.replace('¬', '-').replace(apostrophe, "’").trim()
    /** Кружечок списку рушій читає зірочкою чи схожим знаком. */
    private val marks = setOf("*", "®", "©", "¢", "°")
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
    /** Непевне латинське слово, що стоїть серед кириличного тексту. */
    fun strange(word: String, conf: Float, around: List<String>) = conf < 75 && word.count(Char::isLetter) >= 2 && word.none { it in 'Ѐ'..'ӿ' } && around.sumOf { t -> t.count { it in 'Ѐ'..'ӿ' } } > 3 * around.sumOf { t -> t.count { it in 'a'..'z' || it in 'A'..'Z' } }
    fun second(word: String, again: String) = if (again.any { it in 'Ѐ'..'ӿ' } && again != word.map { c -> LATIN.indexOf(c).let { if (it >= 0) CYRILLIC[it] else c } }.joinToString("")) again else word

    private val long = Regex("\\d{5,}|https?|www\\.")
    private val caption = Regex("^(Рис|Мал|Табл|Fig|Table|Схема|Продовження|Продолжение|Окончание)", RegexOption.IGNORE_CASE)
    private const val LATIN = "aceiopxyABCEHIKMOPTXY"
    private const val CYRILLIC = "асеіорхуАВСЕНІКМОРТХУ"

    /** Ліві краї рядків «тремтять» на кілька пікселів; зводимо їх до спільних вертикалей. */
    private fun alignLeft(lines: List<ScanLine>, width: Float): List<ScanLine> {
        val groups = ArrayList<MutableList<ScanLine>>()
        for (l in lines.sortedBy { it.x }) groups.lastOrNull()?.takeIf { l.x - it[0].x < width * .012f }?.add(l) ?: groups.add(mutableListOf(l))
        val at = HashMap<ScanLine, Float>(); groups.forEach { g -> val x = g[g.size / 2].x; g.forEach { at[it] = x } }
        return lines.map { it.copy(x = at.getValue(it)) }
    }

    /** Тло - найчастіша яскравість паперу; відскановане фото може зайняти більшу частину аркуша, тому шукаємо лише серед світлих. */
    private fun paper(luma: ByteArray): Int {
        val histogram = IntArray(256); for (i in luma.indices step 7) histogram[luma[i].toInt() and 255]++
        return (110..255).maxByOrNull { v -> (max(0, v - 2)..min(255, v + 2)).sumOf { histogram[it] } }?.takeIf { v -> (max(0, v - 8)..min(255, v + 8)).sumOf { histogram[it] } > luma.size / 7 / 20 } ?: 255
    }

    /** Зображення - те чорнило, яке не стало текстом: клітинки поза словами зливаємо в суцільні області. */
    private fun pictures(luma: ByteArray, width: Int, height: Int, lines: List<Line>): List<ScanBox> {
        val cell = max(4, width / 160); val cols = (width + cell - 1) / cell; val rows = (height + cell - 1) / cell
        val dark = paper(luma) * .74f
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
            !(prose >= 2 && prose * 2 >= inside.size && solid < .35f && !ruled(b, on, cols, cell))
        }.let { found ->
            // Схему з далеко розставлених фігур збираємо в один рисунок, якщо між ними немає звичайних рядків тексту.
            val all = found.toMutableList(); val prose = lines.filter { it.words.size >= 4 && it.dense > .7f && it.box.width > width * .3f }
            fun join(): Boolean {
                for (i in all.indices) for (j in i + 1 until all.size) {
                    val a = all[i].first; val b = all[j].first; val u = a.join(b)
                    if (max(a.top, b.top) - min(a.bottom, b.bottom) > height * .06f || prose.any { u.holds(it.box) > .3f }) continue
                    all[i] = u to all[i].second + all[j].second; all.removeAt(j); return true
                }
                return false
            }
            while (join()) Unit
            all
        }.map { (b, _) ->
            // Підписи, що виступають за край схеми, забираємо разом із нею.
            var box = b; for (l in lines) { val h = b.holds(l.box); if (h > .3f && l.box.width < b.width * .6f) box = box.join(l.box) }
            // Легенда збоку від графіка й підпис осі під ним: короткі рядки на висоті рисунка або впритул під ним посередині.
            val short = lines.filter { it.words.size <= 3 && it.box.width < width * .35f && box.holds(it.box) < .5f }; var beside = false
            for (l in short) { val y = (l.box.top + l.box.bottom) / 2; if (y in b.top..b.bottom && lines.none { it !== l && it.words.size >= 4 && y in it.box.top..it.box.bottom }) { box = box.join(l.box); beside = true } }
            if (beside) for (l in short) if (l.box.top - box.bottom in -height / 100..height / 40 && l.box.left > box.left + box.width / 8 && l.box.right < box.right && l.words.last().text.last() !in ".!?:;") box = box.join(l.box)
            val m = cell; ScanBox(max(0, box.left - m), max(0, box.top - m), min(width, box.right + m), min(height, box.bottom + m))
        }.sortedBy { it.top }
    }

    /** Таблиця з лінійками: щонайменше три вертикалі майже на всю висоту. */
    private fun ruled(b: ScanBox, on: BooleanArray, cols: Int, cell: Int): Boolean {
        val top = b.top / cell; val bottom = (b.bottom - 1) / cell; var lines = 0; var last = -9
        for (x in b.left / cell..(b.right - 1) / cell) {
            // Через легкий перекіс лінія переходить у сусідню клітинку.
            val n = (top..bottom).count { y -> on[y * cols + x] || x + 1 < cols && on[y * cols + x + 1] }
            if (n > (bottom - top + 1) * .7f) { if (x - last > 2) lines++; last = x }
        }
        return lines >= 3
    }

    /**
     * Зводить розміри рядків усієї книги до кількох кеглів, бо виміри за рамками слів похитуються,
     * і повертає сторінки у вигляді, придатному для [PdfReflow].
     */
    fun pages(scans: List<ScanPage>, image: (String) -> ByteArray?): List<PdfPageText> {
        val lines = scans.flatMap { it.lines }
        val body = lines.sortedBy { it.size }.let { l -> val half = l.sumOf { it.text.length } / 2; var n = 0; l.firstOrNull { n += it.text.length; n >= half }?.size } ?: 10f
        fun even(s: Float): Float { val r = s / body; return if (r in .84f..1.24f) body else (body * Math.pow(1.18, (ln(r) / ln(1.18f)).roundToInt().toDouble())).toFloat() }
        val usual = lines.filter { it.stroke > 0 }.sortedBy { it.stroke }.let { if (it.isEmpty()) 0f else it[it.size / 2].stroke }
        fun bold(l: ScanLine) = usual > 0 && l.stroke > usual * 1.3f && l.text.count(Char::isLetter) >= 3
        // Посилання та довгі числа з підкресленнями вимірюються вищими, ніж є; заголовками вони не бувають.
        fun odd(l: ScanLine) = '_' in l.text || '/' in l.text || !bold(l) && (long.containsMatchIn(l.text) || l.text.count { it == ' ' } > 11)
        return scans.map { p ->
            val wide = p.lines.filter { it.text.length > 40 }; val left = wide.minOfOrNull { it.x } ?: 0f; val right = wide.maxOfOrNull { it.right } ?: p.width
            // Жирний рядок посередині аркуша - заголовок, навіть якщо його кегль майже не відрізняється від основного.
            fun title(l: ScanLine) = bold(l) && l.x > left + body * 1.5f && abs((l.x + l.right) / 2 - (left + right) / 2) < (right - left) * .04f && !l.text.contains(caption)
            val titles = p.lines.filter(::title).toMutableSet()
            // Багаторядковий заголовок: довгий рядок сам по собі не виглядає відцентрованим.
            repeat(3) { p.lines.zipWithNext { a, b -> if (bold(a) && bold(b) && even(a.size) == even(b.size) && b.y - a.y in 0f..a.size * 2.2f && (a in titles) != (b in titles) && !a.text.contains(caption)) { titles += a; titles += b } } }
            PdfPageText(p.lines.map { val z = if (odd(it)) body else even(it.size); PdfLine(it.text, it.x, it.y, it.right, if (z == body && it in titles) body * 1.1f else z, bold = bold(it), mono = false) }, p.pictures.mapNotNull { i -> image(i.file)?.let { PdfImage(it, i.y) } }, p.width, p.height,
                p.blocks?.map { b -> PdfBlock(b.type, b.html, b.level, b.open, b.file?.let(image)) })
        }
    }
}

/** Розпізнавання однієї книги. [engine]: «device» або рушій ШІ («geminiFree/gemini-helium»); [pages] - номери сторінок без тексту, з нуля. */
@Serializable data class ScanJob(val engine: String, val language: String, val english: Boolean, val pages: List<Int>, val done: Boolean = false, val message: String? = null, val replaced: Int = 0)
