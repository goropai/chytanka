package io.github.goropai.chytanka.core.chat

import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.chapter
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln

/** Уривок книги. [chapter], [block], [offset] - місце його початку в тих самих координатах, що й закладки. */
class Passage(val chapter: Int, val block: Int, val offset: Int, val section: String, val text: String)

object Passages {
    /** Уривок має вміщати завершену думку, але не розмивати пошук. */
    private const val SIZE = 1200
    private val spaces = Regex("\\s+")

    fun of(book: EpubBook): Sequence<Passage> = sequence {
        for (c in book.spine.indices) {
            if (c in book.contentsPages) continue
            val blocks = runCatching { book.chapter(c).blocks }.getOrNull() ?: continue
            val section = (book.toc.firstOrNull { it.spineIndex == c } ?: book.toc.lastOrNull { it.spineIndex in 0 until c })?.title.orEmpty()
            yieldAll(split(c, section, blocks))
        }
    }

    fun split(chapter: Int, section: String, blocks: List<String>): List<Passage> {
        val out = ArrayList<Passage>(); val sb = StringBuilder(); var block = 0; var offset = 0
        fun flush() { val t = clean(sb); if (t.any(Char::isLetterOrDigit)) out += Passage(chapter, block, offset, section, t); sb.clear() }
        blocks.forEachIndexed { b, text -> for ((at, part) in parts(text)) {
            if (sb.isNotEmpty() && sb.length + part.length > SIZE) flush()
            if (sb.isEmpty()) { block = b; offset = at } else sb.append('\n')
            sb.append(part)
        } }
        flush()
        // Самотній заголовок чи підпис нічого не пояснює: приєднуємо його до сусіднього уривка.
        return out.fold(ArrayList()) { l, p -> val last = l.lastOrNull()
            if (last != null && (last.text.length < 120 || p.text.length < 120)) l[l.lastIndex] = Passage(chapter, last.block, last.offset, section, last.text + "\n" + p.text) else l += p; l }
    }

    /** Дуже довгий абзац ділимо за реченнями, а речення без кінця - просто за довжиною. */
    private fun parts(text: String): List<Pair<Int, String>> {
        if (text.length <= SIZE * 3 / 2) return if (text.isBlank()) emptyList() else listOf(0 to text)
        val it = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(text) }; val out = ArrayList<Pair<Int, String>>(); var start = 0; var last = it.first()
        fun cut(end: Int) { while (end - start > SIZE * 3 / 2) { out += start to text.substring(start, start + SIZE); start += SIZE }; if (end > start) out += start to text.substring(start, end); start = end }
        while (true) { val e = it.next(); if (e == BreakIterator.DONE) break; if (e - start > SIZE && last > start) cut(last); last = e }
        cut(text.length)
        return out.filter { p -> p.second.isNotBlank() }
    }

    /** У PDF «й» буває двома знаками, а слова розірвано м'якими переносами: пошук такого не знайде. */
    fun clean(t: CharSequence) = Normalizer.normalize(t.lines().joinToString("\n") { it.replace(spaces, " ").trim() }.replace("\u00AD", ""), Normalizer.Form.NFC).trim()
}

object Words {
    private val word = Regex("[\\p{L}\\p{N}]+")
    private val common = ("і й та а але що як це цей ця ці у в на з із зі до по за від про для не ні чи або який яка які яке його її їх бути є був була було були мене мені ти ви ми вони " +
        "и а но что как это этот эта эти в во на с со к по за от о об для не ни ли или который которая которые которое его ее их быть есть был была было были " +
        "the a an and or of to in on at for with by from is are was were be been it its this that these those as not do does how what which who why when where").split(' ').toSet()
    private val endings = listOf("ings", "ing", "edly", "ies", "ed", "es", "ly", "s", "e")

    /**
     * Слова для повнотекстового пошуку. Індекс не знає відмінків, тому шукаємо за початком слова: «нейронними» → «нейрон*».
     * Зайві збіги не шкодять: їх відсіює ранжування, а потім і сама модель.
     */
    fun terms(query: String): List<String> {
        val all = word.findAll(Passages.clean(query).lowercase()).map { it.value }.toList()
        return (all.filter { it !in common && (it.length > 1 || it[0].isDigit()) }.ifEmpty { all }).map(::stem).distinct().take(16)
    }

    private fun stem(w: String): String = when {
        w.any(Char::isDigit) || w.length < 4 -> w
        w[0] in '\u0400'..'\u04FF' -> w.take(when { w.length >= 9 -> w.length - 3; w.length >= 6 -> w.length - 2; w.length == 5 -> 4; else -> 3 }) + "*"
        else -> (endings.firstOrNull { w.endsWith(it) && w.length - it.length >= 4 }?.let { w.dropLast(it.length) } ?: w) + "*"
    }

    /** Вираз для SQLite FTS: досить будь-якого слова, решту вирішує ранжування. */
    fun match(terms: List<String>) = terms.joinToString(" OR ")
}

object Rank {
    /** BM25 за результатом matchinfo(…, 'pcnalx') для таблиці з одним стовпцем. Уривок, де є більше різних слів запиту, важливіший. */
    fun bm25(m: IntArray): Double {
        val p = m[0]; val c = m[1]; val n = m[2].toDouble(); val average = m[3].coerceAtLeast(1).toDouble(); val length = m[3 + c]; val x = 3 + 2 * c; var sum = 0.0; var hit = 0
        for (i in 0 until p) { val at = x + 3 * i * c; val tf = m[at].toDouble(); if (tf == 0.0) continue; val df = m[at + 2]; hit++
            sum += ln(1 + (n - df + .5) / (df + .5)) * tf * 2.2 / (tf + 1.2 * (.25 + .75 * length / average)) }
        return sum * (.4 + .6 * hit / p.coerceAtLeast(1))
    }
}
