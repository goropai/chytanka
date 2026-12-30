package io.github.goropai.chytanka.core.book

import io.github.goropai.chytanka.core.convert.ContentsFinder

/** Службові сторінки: обкладинка, титул, вихідні дані, подяки, відомості про автора. У сумнівному випадку сторінка лишається в книзі. */
object AboutBook {
    /** Перетворювач позначає такі файли в назві, тож їх не доводиться визначати знову. */
    val contentsFile = Regex("(^|/)toc\\d{4}\\.xhtml$"); val aboutFile = Regex("(^|/)info\\d{4}\\.xhtml$")

    private val section = Regex("^\\W*(about the (authors?|technical reviewers?|reviewers?|translators?|editors?|contributors|cover( illustration)?|publisher)|acknowledge?ments?|colophon|copyright( page)?|title page|cover|also by .*|other books by .*|" +
        "(об|про|о) (автор(е|ах|а|ів|ов)|переводчик(е|ах)|перекладач(а|ів)|рецензент(е|ах|а|ів)|редактор(е|ах|а|ів)|издательстве|видавництво|иллюстрации на обложке|ілюстрацію на обкладинці)|від видавництва|от издательства|" +
        "благодарност[ьи]|подяк[аи]|слова подяки|аннотация|анотація|вихідні дані|выходные данные|обложка|обкладинка|титул(ьный лист|ьна сторінка)?)\\W*$", RegexOption.IGNORE_CASE)
    private val marks = listOf("\\bISBN\\b", "УДК|ББК", "©|\\bcopyright\\b|\\(c\\)\\s*\\d{4}", "all rights reserved|все права за|(усі|всі) права", "(тираж|наклад)\\D{0,12}\\d", "подписано в печать|підписано до друку", "library of congress|cataloging",
        "издательств|видавництв|\\bpublisher\\b|published by", "печать офсет|друк офсет|типографи|друкарн", "рецензент(ы|и)?\\s*:", "усл\\.?\\s*печ|ум\\.?\\s*друк").map { Regex(it, RegexOption.IGNORE_CASE) }

    fun isSection(title: String) = title.length < 70 && section.matches(title.trim())

    /** [edge] - сторінка на початку чи в кінці книги; [first] - найперша; [book] - назва книги. */
    fun isAbout(text: String, heading: String?, edge: Boolean, first: Boolean, image: Boolean, book: String?): Boolean {
        val letters = text.count(Char::isLetter)
        if (first && letters < 60 && (image || letters < 3)) return true
        if (!edge) return false
        if (heading != null && isSection(heading) && letters < 25_000) return true
        if (letters < 8_000 && marks.count { it.containsMatchIn(text) } >= 2) return true
        val t = book?.let(ContentsFinder::norm)?.take(40).orEmpty()
        return letters < 400 && t.length >= 6 && t in ContentsFinder.norm(text)
    }

    /** Відомості з вихідних даних для короткої картки. */
    fun facts(text: String, publisher: String?, meta: BookMetadata): List<Pair<String, String>> {
        val t = text.replace(Regex("[\\s\\u00A0]+"), " ")
        fun one(r: String) = Regex(r, RegexOption.IGNORE_CASE).find(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim(' ', '.', ',', ';', ':')
        return listOf(
            "Видавництво" to (publisher?.ifBlank { null } ?: one("(?:издательство|видавництво)\\s+([«\"][^»\"]{2,60}[»\"])") ?: one("[–—-]\\s[^–—:.]{2,30}\\.?\\s?:\\s([^,:]{2,60}),\\s(?:19|20)\\d\\d")),
            "Рік" to (one("[^,:]{2,60},\\s((?:19|20)\\d\\d)\\.?\\s[–—-]\\s\\d+\\s?[сcp]") ?: one("(?:©|\\(c\\)|copyright)\\D{0,30}((?:19|20)\\d\\d)")),
            "Серія" to (meta.series ?: one("(?:серия|серія)\\s*:?\\s*([«\"][^»\"]{2,80}[»\"])")),
            "ISBN" to one("ISBN(?:-1[03])?[^\\d]{0,20}((?:97[89][-\\s]?)?[\\d][\\d-]{8,15}[\\dXХ])"),
            "Тираж" to one("(?:тираж|наклад)\\D{0,12}([\\d ]{2,9}\\s?(?:экз|прим|пр)?)"),
        ).mapNotNull { (k, v) -> v?.takeIf { it.length > 1 }?.let { k to it } }
    }
}
