package io.github.goropai.chytanka.core.book

import io.github.goropai.chytanka.core.convert.PdfLine
import io.github.goropai.chytanka.core.convert.PdfPageText

/** Назва й автори книги; [fromBook] - знайдено в самій книзі, а не в імені файлу. */
data class BookName(val title: String, val authors: List<String>, val fromBook: Boolean)

/**
 * Визначає назву й авторів за першими сторінками: бібліографічний опис («Назва / Автори. – Місто»), властивості файлу,
 * титул (найбільший шрифт) і рядок «Copyright © рік by …». Якщо в книзі цього немає, розбирає ім'я файлу.
 */
object TitlePage {
    private const val U = "A-ZÀ-ÖØ-ÞА-ЯЁІЇЄҐ"; private const val L = "a-zß-öø-ÿа-яёіїєґ"
    private const val WORD = "[$U][$L$U'’]*[$L](?:-[$U][$L'’]+)?"
    private const val INITIALS = "(?:[$U]\\.\\s?-?){1,3}"
    /** «Іван Франко», «Shivakumar R. Goniwada», «А. Е. Воробьев», «Воробьев, А. Е.» */
    private val full = Regex("$WORD(?:\\s(?:[$U]\\.|$WORD|van|von|de|da|di|del|der|la|фон|де)){1,3}")
    private val before = Regex("$INITIALS\\s?$WORD"); private val after = Regex("$WORD,?\\s$INITIALS")
    /** Кома між людьми, але не всередині «Воробьев, А. Е.» */
    private val comma = Regex("[;&|]|,(?!\\s?(?:[$U]\\.\\s?-?)+(?:[,;]|$))")
    private val role = Regex("^(пер(\\.|евод|еклад)|под\\s(общ\\.\\s)?ред|за\\s(заг\\.\\s)?ред|ред\\.|редакт|науч|сост|уклад|упоряд|худож|илл?\\.|вступ|предисл|передм|foreword|edited|translated|перекл)", RegexOption.IGNORE_CASE)
    private val company = Regex("\\b(inc|llc|ltd|gmbh|corp|press|publish\\w*|publications?|media|verlag|books?|university|university|group|company|island|street|york|london|edition|volume|guide|chapter|contents?|copyright|reserved|manager|editor)\\b|издатель|видавн|пресс|университет|університет|академ|министер|міністер|оформлен|книга|глава|розділ|издание|видання|пособие|посібник|учебн|навч|москва|київ|киев|санкт|программа|проект|содержание|оглавление|зміст|введение|вступ|предислов|передмов", RegexOption.IGNORE_CASE)
    private val junk = Regex("^(untitled|unknown|title|book title|document\\d*|doc\\d*|без (имени|названия|назви)|новый документ|slide \\d+|cover|обложка|titel)$|\\.(docx?|indd|pdf|qxd|qxp|tex|dvi|pptx?|rtf|fm)\\b|microsoft (word|powerpoint)|^[\\d\\s._-]+$|www\\.|https?:", RegexOption.IGNORE_CASE)
    private val catalog = Regex("УДК|ББК|ISBN", RegexOption.IGNORE_CASE)
    private val index = Regex("УДК|ББК|ISBN|©|copyright", RegexOption.IGNORE_CASE)
    private val space = Regex("[\\s\\u00A0\\u2000-\\u200B\\u202F]+")

    fun norm(s: String) = s.lowercase().replace('ё', 'е').filter(Char::isLetterOrDigit)
    private fun words(s: String) = Regex("[\\p{L}\\d]+").findAll(s.lowercase().replace('ё', 'е')).map { it.value }.filter { it.length > 2 }.toSet()
    /** Назва, записана у властивостях файлу, буває випадковою: «Microsoft Word - final.doc». */
    fun sensible(title: String?) = title?.replace(space, " ")?.trim()?.takeIf { it.length in 3..300 && !junk.containsMatchIn(it) && it.count(Char::isLetter) >= 2 && '\uFFFD' !in it }

    fun find(pages: List<PdfPageText>, metaTitle: String?, metaAuthor: String?, file: String): BookName {
        val name = parse(file); val head = pages.take(8)
        val lines = head.map { p -> p.lines.map { PdfLine(it.text.replace(space, " "), it.x, it.y, it.right, it.size, it.bold, it.mono) }.filter { it.text.isNotBlank() } }; val all = norm(lines.flatten().joinToString(" ") { it.text })
        val card = lines.firstNotNullOfOrNull(::card); val cover = cover(lines.take(4), name.title)
        val meta = sensible(metaTitle)?.takeIf { norm(it) != norm(file) || norm(it) in all }
        val title = meta?.takeIf { norm(it) in all } ?: card?.title ?: cover?.title ?: meta?.takeIf { m -> name.title.isEmpty() || words(m).any { it in words(name.title) } || norm(m) != norm(file) }
        val seen = lines.take(4).flatMap { l -> l.map { tidy(it.text) }.filter { person(it) } }.map(::spelled)
        fun grow(n: String): String { val s = surname(n); return seen.firstOrNull { it.split(' ').last().equals(s, true) && it.length > n.length } ?: n }
        val authors = (card?.authors?.ifEmpty { null }?.map(::grow) ?: owners(lines).ifEmpty { null }
            ?: people(metaAuthor.orEmpty()).ifEmpty { null } ?: cover?.authors?.ifEmpty { null } ?: name.authors)
            .filter { a -> title == null || norm(a) !in norm(title) }.distinctBy(::norm).take(12)
        return BookName(cased(title ?: name.title, file).ifBlank { file }, authors, title != null)
    }

    /** Слово за словом: рядок складається лише з імені людини. */
    private fun person(s: String): Boolean { val t = spelled(s); return t.length in 5..50 && (full.matches(t) || before.matches(t) || after.matches(t)) && !company.containsMatchIn(t) && !role.containsMatchIn(t) }
    private fun tidy(s: String) = s.replace(space, " ").trim().trim('—', '–', '-', '•', ',', ';', '*', ' ')
    /** КОРНЕЛИЯ ДЭВИС → Корнелия Дэвис. */
    private fun spelled(s: String) = tidy(s).split(' ').joinToString(" ") { w -> if (w.count(Char::isLetter) > 2 && w.none(Char::isLowerCase)) w.split('-').joinToString("-") { it.take(1) + it.drop(1).lowercase() } else w }
    private fun surname(n: String) = if (after.matches(n)) n.substringBefore(' ').trimEnd(',') else n.substringAfterLast(' ').substringAfterLast('.')
    /** «Воробьев, А. Е.» → «А. Е. Воробьев». */
    private fun natural(n: String) = n.trim().let { if (after.matches(it)) it.substring(it.indexOf(' ') + 1).trim() + " " + it.substringBefore(' ').trimEnd(',') else it }

    fun people(s: String): List<String> {
        val parts = s.replace(space, " ").replace(Regex("\\s+(and|and\\s|и|і|та|&)\\s+"), ", ").split(comma).map { tidy(it.removeSuffix(".").let { p -> if (Regex("(?:^|[\\s.])[$U]$").containsMatchIn(p)) "$p." else p }) }
        return parts.filter(::person).map { natural(spelled(it)) }
    }

    /** Бібліографічний опис на звороті титулу. */
    private fun card(page: List<PdfLine>): BookName? {
        if (page.none { catalog.containsMatchIn(it.text) }) return null
        val sb = StringBuilder(); page.forEach { l -> val t = l.text.replace('\uFFFE', '-').trim(); if (sb.endsWith("-") && t.firstOrNull()?.isLowerCase() == true) sb.setLength(sb.length - 1) else if (!sb.endsWith("-")) sb.append(' '); sb.append(t) }
        val text = sb.replace(space, " ")
        val m = Regex("([^/]{3,400}?)\\s/\\s([^/]{3,300}?)\\s?[–—-]\\s[^/]{0,140}?(?:19|20)\\d\\d").find(text) ?: return null
        var title = m.groupValues[1]
        // Перед назвою стоять індекси, прізвище автора й авторський знак: «УДК 004.42 ББК 32.9 Д94 Дэвис К. Д94 Назва».
        val lead = Regex("(?:[$U]\\s?\\d{2,3}\\s|(?:УДК|ББК)[\\s\\d.():+/*-]+)").findAll(title).lastOrNull()?.let { it.range.last + 1 } ?: 0
        val headers = after.findAll(title).toList(); val header = headers.lastOrNull()
        title = title.substring(maxOf(lead, header?.takeIf { it.range.last < title.length - 4 && it.range.last + 1 > lead }?.let { it.range.last + 1 } ?: 0)).trim(' ', '.', ',')
        title = title.substringBefore(" : ").substringBefore(" [").trim()
        if (sensible(title) == null || title.length > 200) return null
        val by = m.groupValues[2].split(';').first().trim()
        val authors = if (role.containsMatchIn(by)) emptyList() else people(by.trimEnd('.', ' '))
        return BookName(title, authors.ifEmpty { listOfNotNull(header?.value?.let { natural(it) }) }, true)
    }

    /** «Copyright © 2026 by Імена»: видавництва відкидаємо. */
    private fun owners(pages: List<List<PdfLine>>): List<String> = pages.firstNotNullOfOrNull { p ->
        p.indices.firstNotNullOfOrNull { i ->
            val m = Regex("(?:©|\\(c\\))\\s*(?:\\d{4}(?:\\s?[-–,]\\s?\\d{4})*)?\\s*(?:by\\s)?(.*)", RegexOption.IGNORE_CASE).find(p[i].text)?.groupValues?.get(1)?.replace(Regex(",?\\s*(19|20)\\d\\d\\.?$"), "")
            m?.let { t -> people(t + if (t.trimEnd().endsWith(",")) " " + p.getOrNull(i + 1)?.text.orEmpty() else "").ifEmpty { null } }
        }
    }.orEmpty()

    /** Титул чи обкладинка: небагато рядків, і найбільший із них - назва. */
    private fun cover(pages: List<List<PdfLine>>, file: String): BookName? {
        val known = words(file)
        val found = pages.mapNotNull { p ->
            val good = p.filter { it.text.count(Char::isLetter) >= 2 }; if (good.isEmpty() || good.size > 45 || p.any { index.containsMatchIn(it.text) }) return@mapNotNull null
            val size = good.maxOf { it.size }; val body = good.sortedBy { it.size }[good.size / 2].size
            if (good.size > 8 && size < body * 1.25f) return@mapNotNull null
            val first = good.indexOfFirst { it.size >= size * .85f }; var last = first
            while (last + 1 < good.size && last - first < 7 && good[last + 1].let { it.size >= size * .72f && !person(tidy(it.text)) && it.y - good[last].y in -2f..size * 2.6f }) last++
            // Назва, що закінчується двокрапкою чи прийменником, триває дрібнішим шрифтом.
            while (last + 1 < good.size && last - first < 7 && Regex("[:,–—-]$|\\s(и|і|й|та|на|в|у|з|с|для|про|of|and|the|for|to|with)$", RegexOption.IGNORE_CASE).containsMatchIn(good[last].text.trim())) { val z = good[last + 1].size; last++; while (last + 1 < good.size && kotlin.math.abs(good[last + 1].size - z) < z * .1f && last - first < 7) last++ }
            val title = good.subList(first, last + 1).joinToString(" ") { tidy(it.text).let { t -> if (it.text.trim().endsWith("-")) "$t-" else t } }.replace(Regex("(\\p{L})- (\\p{Ll})"), "$1$2").trim(' ', '.', ':')
            if (sensible(title) == null || title.length > 200) return@mapNotNull null
            var skip = false
            val names = good.filterIndexed { i, l -> if (i in first..last) return@filterIndexed false; if (role.containsMatchIn(tidy(l.text))) { skip = true; return@filterIndexed false }; person(tidy(l.text)).also { if (!it) skip = false } && !skip }.flatMap { people(it.text) } +
                good.filterIndexed { i, l -> i !in first..last && ',' in l.text && !role.containsMatchIn(tidy(l.text)) && l.text.split(',').size == people(l.text).size }.flatMap { people(it.text) }
            BookName(title, names.distinct(), true) to (words(title).count { it in known } * 2f + (if (names.isNotEmpty()) 1 else 0) + size / maxOf(1f, body) / 4)
        }
        val best = found.maxByOrNull { it.second }?.first ?: return null
        // Перша-ліпша сторінка з великими літерами ще не титул: потрібен автор або збіг з іменем файлу.
        if (best.authors.isEmpty() && words(best.title).none { it in known } && known.isNotEmpty() && known.any { w -> w.any(Char::isLetter) }) return null
        return best.copy(authors = best.authors.ifEmpty { found.map { it.first }.firstOrNull { it.authors.isNotEmpty() && words(it.title).any { w -> w in words(best.title) } }?.authors.orEmpty() })
    }

    /** Назву великими літерами пишемо звичайними; регістр беремо з імені файлу, якщо там та сама назва. */
    private fun cased(t: String, file: String): String {
        val s = t.replace(space, " ").trim(); if (s.count(Char::isLetter) < 6 || s.any(Char::isLowerCase)) return s
        parse(file).title.takeIf { norm(it) == norm(s) && it.any(Char::isLowerCase) }?.let { return it }
        val latin = s.any { it in 'A'..'Z' }
        return s.split(' ').mapIndexed { i, w -> if (w.length <= 3 && w.none { it.lowercaseChar() in "aeiouyаеёиоуыэюяіїє" } && w.length > 1) w else w.lowercase().let { if (i == 0 || latin && w.length > 3) it.replaceFirstChar(Char::uppercase) else it } }.joinToString(" ")
    }

    /** Ім'я файлу: «Автор - Назва - 2026», підкреслення замість пробілів, злиті слова, номер видання. */
    fun parse(file: String): BookName {
        var s = file.replace(Regex("(?i)\\.(pdf|epub|fb2|txt|docx?|rtf|html?|md|mobi|azw3|zip)$"), "")
        s = s.replace(Regex("(?i)[ _]\\d{1,2}(st|nd|rd|th)?[ _]?ed(ition)?\\b"), "")
        if (' ' !in s) s = s.replace(Regex("[_+]|%20"), " ").let { if (' ' in it || '-' in it && Regex("-").findAll(it).count() < 2) it else if ('-' in it) it.replace('-', ' ') else it.replace(Regex("(?<=[$L])(?=[$U])"), " ") }
        s = s.replace('_', ' ').replace(Regex("[\\[(][^\\])]*(\\d{4}|www|\\.(com|org|net|ru|ua)|z-?lib\\w*)[^\\])]*[\\])]"), " ").replace(space, " ").trim()
        val parts = s.split(Regex("\\s[-–—]\\s")).map { it.trim() }.filter { it.isNotEmpty() && !Regex("(19|20)\\d\\d").matches(it) }
        if (parts.size >= 2) {
            fun who(p: String) = people(p).takeIf { it.isNotEmpty() && it.size == comma.findAll(p).count() + 1 }
            who(parts.first())?.takeIf { a -> parts.size > 1 && (a.any { '.' in it } || who(parts.last()) == null) }?.let { return BookName(parts.drop(1).joinToString(" - "), it, false) }
            who(parts.last())?.let { return BookName(parts.dropLast(1).joinToString(" - "), it, false) }
        }
        return BookName(parts.joinToString(" - ").ifEmpty { s }, emptyList(), false)
    }
}
