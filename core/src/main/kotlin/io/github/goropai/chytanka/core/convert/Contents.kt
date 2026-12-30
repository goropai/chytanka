package io.github.goropai.chytanka.core.convert

import java.util.IdentityHashMap
import kotlin.math.abs

/** Рядок сторінки; [ref] - рядок PDF або блок, з якого він узятий. */
class ContentsRow(val text: String, val x: Float, val size: Float, val ref: Any)
/** Друкований зміст: пункти з номерами сторінок файлу (з нуля) та рядки, які більше не треба показувати в тексті. */
class Contents(val entries: List<PdfOutline>, val drop: Set<Any>, val pages: Set<Int>)

/** Знаходить зміст, надрукований на сторінках книги, і визначає, на яку сторінку файлу веде кожен його пункт. */
object ContentsFinder {
    private const val DOT = ".…·•_\\uFFFD"
    private val title = Regex("^[\\W\\d]*(?:(?:[ivxlc]{1,7})\\s+)?(?:table of contents|brief contents|contents at a glance|contents|содержание|оглавление|зміст)[\\W\\d]*(?:\\s[ivxlc]{1,7})?$", RegexOption.IGNORE_CASE)
    /** Ряд крапок і щось схоже на номер: розпізнаний номер буває зіпсованим. */
    private val strong = Regex("^(.*?\\p{L}.*?)\\s*(?:(?:[$DOT]\\s?){4,}|\\s…\\s)\\s*(\\S{0,7})\\s*$")
    private val weak = Regex("^(.*?\\p{L}.*?)[\\s$DOT]+(\\d{1,4}|[ivxlc]{1,7})[.,]?$")
    private val figure = Regex("^(figure|fig\\.|table|listing|рис|табл|листинг|лістинг|мал)[.\\s]", RegexOption.IGNORE_CASE)
    private val part = Regex("^(часть|частина|part)\\s+[\\p{L}\\d]{1,8}(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
    private val chapter = Regex("^((глава|розділ|раздел|chapter|лекция|лекція|lecture|appendix|приложение|додаток)\\s+[\\p{L}\\d]{1,4}(?![\\p{L}\\d])|\\d{1,3}[.:]?\\s+\\p{L})", RegexOption.IGNORE_CASE)
    private val section = Regex("^(\\d{1,3}(?:\\.\\d{1,3})+)[.:]?\\s")
    private val closing = Regex("^(резюме|итоги|выводы|підсумки|висновки|summary|chapter summary|exercises|упражнения|вправи|контрольные вопросы)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)

    fun isTitle(s: String) = s.length < 60 && title.matches(s.trim())
    /** Порівнюємо без регістру й пробілів; у кирилиці схожі латинські літери - наслідок розпізнавання. */
    fun norm(s: String): String { val t = s.lowercase().replace('ё', 'е').filter(Char::isLetterOrDigit)
        return if (t.none { it in 'а'..'я' }) t else t.map { c -> val i = "aceopxkmthbyi".indexOf(c); if (i < 0) c else "асеорхкмтнвуі"[i] }.joinToString("") }
    /** Рівень за номером: частина й розділ - 0, «3.4» - 1, «3.4.1» - 2; без номера - null. */
    fun level(s: String): Int? = section.find(s)?.let { it.groupValues[1].count { c -> c == '.' } } ?: if (part.containsMatchIn(s) || chapter.containsMatchIn(s)) 0 else if (closing.containsMatchIn(s)) 1 else null
    fun isPart(s: String) = part.containsMatchIn(s)

    private class Raw(val title: String, val number: Int?, val roman: Boolean, val x: Float, val size: Float)
    private fun roman(s: String): Int? { val v = s.lowercase().map { mapOf('i' to 1, 'v' to 5, 'x' to 10, 'l' to 50, 'c' to 100)[it] ?: return null }; return v.indices.sumOf { i -> if (i + 1 < v.size && v[i] < v[i + 1]) -v[i] else v[i] }.takeIf { it > 0 } }
    private fun split(s: String): Pair<String, String>? = (strong.find(s) ?: weak.find(s))?.let { it.groupValues[1] to it.groupValues[2] }?.takeIf { (t, _) -> t.count(Char::isLetter) >= 2 }

    fun find(pages: List<List<ContentsRow>>): Contents? {
        // Сторінки змісту: заголовок «Зміст» або багато рядів крапок, далі - поки більшість рядків закінчується номером.
        val found = ArrayList<Int>(); var last = -2
        for ((n, rows) in pages.withIndex()) {
            if (rows.size < 3 || n - last > 1 && found.isNotEmpty() && found.size > 1) continue
            val hits = rows.count { split(it.text) != null }; val dotted = rows.count { strong.containsMatchIn(it.text) }; val figures = rows.count { figure.containsMatchIn(it.text) }
            if (figures * 2 > rows.size) continue
            val named = rows.take(6).any { isTitle(it.text) } || rows.any { isTitle(it.text) } && dotted >= 3
            val near = n < 60 || n >= pages.size - 20
            if (near && (named && hits >= 3 && hits * 3 > rows.size || dotted >= 5 && dotted * 5 > rows.size * 2) || last == n - 1 && hits >= 2 && hits * 2 >= rows.size) { found += n; last = n }
        }
        val drop = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        if (found.isEmpty()) return plain(pages, drop)
        val edges = found.flatMap { p -> listOf(pages[p].first(), pages[p].last()).map { norm(it.text).filter(Char::isLetter) } }.groupingBy { it }.eachCount()
        val raw = ArrayList<Raw>()
        for (p in found) {
            val rows = pages[p]; val from = if (p == found[0]) rows.indexOfFirst { isTitle(it.text) }.coerceAtLeast(0) else 0
            val to = if (p == found.last()) rows.indexOfLast { split(it.text) != null } else rows.lastIndex
            var held: ContentsRow? = null; var text = ""
            fun hold() { if (held != null && text.count(Char::isLetter) > 2) raw += Raw(text, null, false, held!!.x, held!!.size); held = null; text = "" }
            for (i in from..to) { val r = rows[i]; drop += r.ref; val t = r.text.replace(Regex("[\\s\\u00A0]+"), " ").trim()
                if (isTitle(t) || t.count(Char::isLetter) < 2 && split(t) == null) continue
                if ((i == 0 || i == rows.lastIndex) && (edges[norm(t).filter(Char::isLetter)] ?: 0) >= 2) continue
                if (held != null && (level(t) != null || text.length > 240)) hold()
                val s = split(t); val piece = s?.first ?: t
                text = if (text.endsWith("-") && piece.first().isLowerCase()) text.dropLast(1) + piece else "$text $piece".trim(); if (held == null) held = r
                if (s != null) { val num = s.second.trim('.', ',', '-'); val arabic = num.toIntOrNull(); val rom = if (arabic == null) roman(num) else null
                    raw += Raw(text.trim(' ', '.', '…', '·', '\uFFFD'), arabic ?: rom, rom != null, held!!.x, held!!.size); held = null; text = "" }
            }
            // Решта сторінки після змісту лишається в книзі, а номер сторінки внизу - ні.
            if (p == found.last()) for (i in to + 1..rows.lastIndex) if (rows[i].text.count(Char::isLetter) < 2) drop += rows[i].ref
        }
        val list = raw.filter { !figure.containsMatchIn(it.title) }.map { Raw(it.title.replace(Regex("^(\\p{L}+\\s\\d{1,3})\\s?[‚,.:]\\s"), "$1. "), it.number, it.roman, it.x, it.size) }
        val index = Index(pages, found.toSet())
        val pagesOf = resolve(list, index) ?: return plain(pages, drop.apply { clear() })
        // Номер, який у змісті прочитано з помилкою («2:3», «1-3,»), беремо із самого заголовка.
        val fixed = list.mapIndexed { i, r -> if (level(r.title) == 0 && !Regex("^\\d").containsMatchIn(r.title) || section.containsMatchIn(r.title) && !Regex("^[\\d.]+[,:]").containsMatchIn(r.title)) r else {
            val bare = norm(r.title.replace(Regex("^[^\\p{L}]+"), "")); val row = if (bare.length < 6) null else pages[pagesOf[i]].firstOrNull { section.containsMatchIn(it.text) && norm(it.text.replace(Regex("^[^\\p{L}]+"), "")).let { t -> t.length >= 6 && bare.startsWith(t) } }
            if (row == null) r else Raw(section.find(row.text)!!.groupValues[1] + ". " + r.title.replace(Regex("^[^\\p{L}]+"), ""), r.number, r.roman, r.x, r.size) } }
        return Contents(outline(fixed, pagesOf), drop, found.toSet())
    }

    /** Тексти рядків без пробілів і розділових знаків; сторінки самого змісту пропускаємо. */
    private class Index(pages: List<List<ContentsRow>>, skip: Set<Int>) {
        val rows = pages.mapIndexed { n, p -> if (n in skip) emptyList() else p.map { norm(it.text) }.filter { it.isNotEmpty() } }
        val numbers = pages.withIndex().filter { it.index !in skip }.flatMap { (n, p) -> (p.take(2) + p.takeLast(2)).mapNotNull { r -> r.text.trim().trim('-', '–', '—', ' ').takeIf { it.length <= 4 }?.toIntOrNull()?.let { n to it } } }.distinct()
        /** Заголовок займає рядок або кілька рядків поспіль. */
        fun has(page: Int, key: String): Boolean { val l = rows.getOrNull(page) ?: return false
            return l.indices.any { i -> val a = l[i]; if (a.length >= key.length) a.startsWith(key) && a.length < key.length + 12 else key.startsWith(a) && a.length > 1 && (l.getOrNull(i + 1)?.let { b -> key.startsWith(a + b.take(maxOf(3, minOf(b.length, key.length - a.length)))) } == true) } }
    }
    private fun keys(t: String): List<String> { val full = norm(t); val bare = norm(t.replace(section, "").replace(Regex("^(глава|розділ|chapter|раздел|часть|частина|part)\\s+[\\p{L}\\d]{1,4}[.:]?\\s+", RegexOption.IGNORE_CASE), "")); return listOf(full, bare).filter { it.length >= 4 }.distinct() }

    private fun resolve(list: List<Raw>, index: Index): IntArray? {
        val n = list.size; val total = index.rows.size; if (n < 3) return null
        fun shift(roman: Boolean): Int? {
            val sample = list.filter { it.number != null && it.roman == roman && norm(it.title).length >= 6 }.let { l -> if (l.size <= 60) l else l.filterIndexed { i, _ -> i % (l.size / 60 + 1) == 0 } }
            val votes = HashMap<Int, Int>()
            for (r in sample) { val k = keys(r.title); for (q in 0 until total) if (k.any { index.has(q, it) }) votes.merge(q - r.number!!, 1, Int::plus) }
            // Номер, надрукований угорі чи внизу сторінки, - ще один доказ.
            if (!roman) index.numbers.forEach { (q, v) -> votes.merge(q - v, 1, Int::plus) }
            return votes.maxWithOrNull(compareBy({ it.value }, { -abs(it.key) }))?.takeIf { it.value >= if (roman) 1 else maxOf(2, sample.size / 5) }?.key
        }
        val arabic = shift(false) ?: return null; val rom = if (list.any { it.roman }) shift(true) else null
        val guess = Array(n) { i -> list[i].number?.let { it + ((if (list[i].roman) rom else arabic) ?: return@let null) }?.takeIf { it in 0 until total } }
        // Помилково прочитані номери випадають із найдовшого неспадного ряду.
        val len = IntArray(n); val back = IntArray(n) { -1 }; var best = -1
        for (i in 0 until n) { val g = guess[i] ?: continue; len[i] = 1; for (j in 0 until i) if (guess[j] != null && guess[j]!! <= g && len[j] + 1 > len[i]) { len[i] = len[j] + 1; back[i] = j }; if (best < 0 || len[i] > len[best]) best = i }
        val good = BooleanArray(n); while (best >= 0) { good[best] = true; best = back[best] }
        val out = IntArray(n); var prev = 0
        for (i in 0 until n) {
            val k = keys(list[i].title); val next = (i + 1 until n).firstOrNull { good[it] }?.let { guess[it]!! } ?: (total - 1)
            out[i] = if (good[i]) { val g = guess[i]!!; intArrayOf(g, g + 1, g - 1).firstOrNull { q -> q >= prev && k.any { index.has(q, it) } } ?: maxOf(g, prev) }
                else (prev..maxOf(prev, next)).firstOrNull { q -> k.any { index.has(q, it) } } ?: prev.let { p -> if (i == 0 || list[i].number == null) next.coerceAtLeast(p) else p }
            prev = out[i]
        }
        return out
    }

    private fun outline(list: List<Raw>, pages: IntArray): List<PdfOutline> {
        val base = list.filter { level(it.title) == 0 }.minOfOrNull { it.x } ?: list.minOf { it.x }
        val steps = list.map { it.x }.filter { it > base }.sorted().let { l -> val o = ArrayList<Float>(); for (x in l) if (x - (o.lastOrNull() ?: base) > list[0].size * .6f) o += x; o }
        val parts = list.any { isPart(it.title) }; var inPart = false
        return list.mapIndexed { i, r ->
            val own = level(r.title); val d = own ?: steps.count { it <= r.x + 1 }.coerceAtMost(3)
            if (isPart(r.title)) inPart = true
            PdfOutline(r.title, pages[i], if (parts && inPart && !isPart(r.title) && (own != null || d > 0)) d + 1 else d)
        }
    }

    /** Зміст без номерів сторінок: після заголовка йдуть рядки, які згодом повторюються як назви розділів. */
    private fun plain(pages: List<List<ContentsRow>>, drop: MutableSet<Any>): Contents? {
        for (p in 0 until minOf(pages.size, 20)) {
            val at = pages[p].indexOfFirst { isTitle(it.text) }; if (at < 0) continue
            val rows = (p..minOf(p + 3, pages.lastIndex)).flatMap { q -> pages[q].drop(if (q == p) at + 1 else 0).map { q to it } }.filter { it.second.text.isNotBlank() }
            val later = pages.mapIndexed { q, l -> if (q < p) emptyList() else l.map { norm(it.text.trimStart('•', '-', '–', ' ')) } }
            val seen = HashSet<String>(); val hits = ArrayList<Triple<Int, String, Int>>(); var misses = 0; var i = 0
            while (i < rows.size) {
                val (q, r) = rows[i]; var text = r.text.trim().trimStart('•', '-', '–', '*', ' '); var used = 1
                fun where(t: String): Int? { val k = norm(t); if (k.length < 4) return null
                    return (q until pages.size).firstOrNull { z -> val from = if (z == q) pages[q].indexOfFirst { it === r } + 1 else 0; Index(listOf(pages[z].drop(from)), emptySet()).has(0, k) } }
                if (later[q].isEmpty()) { i++; continue }
                if (!seen.add(norm(text)) && hits.size >= 3) break // розділ уже почався
                var to = where(text)
                if (to == null && i + 1 < rows.size) where(text + " " + rows[i + 1].second.text.trim())?.let { to = it; text += " " + rows[i + 1].second.text.trim(); used = 2 }
                if (hits.isNotEmpty() && norm(text) == norm(hits[0].second)) break
                if (to != null) { hits += Triple(i + used - 1, text, to!!); misses = 0 } else if (++misses > 6) break
                i += used
            }
            if (hits.size < 4 || hits.size * 2 < hits.last().first + 1) continue
            // Кожна назва має вести далі за сам зміст.
            val end = rows[hits.last().first].first; val good = hits.filter { it.third >= end }; if (good.size < 4) continue
            drop += pages[p][at].ref; for (k in 0..hits.last().first) drop += rows[k].second.ref
            val list = good.map { Raw(it.second, null, false, rows[it.first].second.x, rows[it.first].second.size) }; var prev = 0
            return Contents(outline(list, IntArray(good.size) { k -> maxOf(prev, good[k].third).also { prev = it } }), drop, (p..end).toSet())
        }
        return null
    }
}
