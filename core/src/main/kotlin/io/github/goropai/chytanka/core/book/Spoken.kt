package io.github.goropai.chytanka.core.book

/**
 * Текст для синтезатора мовлення: розгортає скорочення років і століть у потрібному відмінку.
 * Синтезатор сам дочитує «1623» як «…году», а «г.» після нього - як «город», тож без цього звучить «году городе».
 */
object Spoken {
    private const val DASH = "\\s?[-–—]\\s?"
    private const val NOT_WORD = "(?![\\p{L}\\d])"
    private const val BEFORE = "(?<![\\p{L}\\d])"
    /** Попереднє слово, число (або проміжок) і скорочення. */
    private fun rule(number: String, short: String) = Regex("(?:$BEFORE(\\p{L}+)(\\s+))?$BEFORE($number)(\\s*)(?:$short)$NOT_WORD(\\s*)(?=(.?))")
    private const val YEAR = "\\d{4}(?:$DASH\\d{2,4})?(?:\\s?(?:,|и|і|й|та|или|або)\\s?\\d{3,4})*"
    private const val AGE = "[IVXІХ]{1,6}(?:$DASH[IVXІХ]{1,6})?(?:\\s(?:и|і|й|та)\\s[IVXІХ]{1,6})?"

    /** Форми: після «в», після прийменника чи іменника (родовий), після «к», окремо. */
    private class Forms(val at: String, val of: String, val to: String, val bare: String)
    private class Rule(val regex: Regex, val forms: Forms)

    private val ru = listOf(
        Rule(rule(YEAR, "гг\\.|г\\.\\s?г\\."), Forms("годах", "годов", "годам", "годы")), Rule(rule(YEAR, "г\\."), Forms("году", "года", "году", "год")),
        Rule(rule(AGE, "вв\\."), Forms("веках", "веков", "векам", "века")), Rule(rule(AGE, "в\\."), Forms("веке", "века", "веку", "век")))
    private val uk = listOf(
        Rule(rule(YEAR, "рр\\.|р\\.\\s?р\\."), Forms("роках", "років", "рокам", "роки")), Rule(rule(YEAR, "р\\."), Forms("році", "року", "року", "рік")),
        Rule(rule(AGE, "ст\\.\\s?ст\\."), Forms("століттях", "століть", "століттям", "століття")), Rule(rule(AGE, "ст\\."), Forms("столітті", "століття", "століттю", "століття")))

    private val at = setOf("в", "во", "у", "о", "об", "при")
    private val to = setOf("к", "ко")
    /** Після цих слів рік стоїть у називному чи знахідному відмінку: «за 1950 год», «на 1950 год». */
    private val bare = setOf("за", "на", "и", "і", "й", "та", "или", "або", "через", "это", "це", "про", "по")

    private val open = Regex("(?:(?<![\\p{L}\\d])[А-ЯЁІЇЄҐ]|(?<![\\p{L}\\d.])(?<!\\d[\\s\u00A0])(?:г|м|ім|ул|вул|просп|пл|проф|акад|доц|св|гр|см))\\.[\\s\u00A0]*$")

    /** Крапка в кінці [s] належить ініціалу чи скороченню перед назвою («в г. Москве», «А. Е. Воробьев»), і речення триває. */
    fun continues(s: String, language: String?) = (language == "ru" || language == "uk") && open.containsMatchIn(s.takeLast(16))

    fun text(s: String, language: String?): String {
        val rules = when (language) { "ru" -> ru; "uk" -> uk; else -> return s }
        return rules.fold(s) { t, r -> r.regex.replace(t) { m ->
            val (word, gap, number) = m.destructured; val space = m.groupValues[5]; val next = m.groupValues[6]; val w = word.lowercase()
            val f = r.forms
            val form = when { w.isEmpty() || w in bare -> f.bare; w in at -> f.at; w in to -> f.to; else -> f.of }
            // Крапка скорочення водночас закінчує речення, якщо далі нічого немає або йде велика літера.
            val end = if (next.isEmpty() || space.isNotEmpty() && next[0].isUpperCase()) "." else ""
            word + gap + number + " " + form + end + space
        } }
    }
}
