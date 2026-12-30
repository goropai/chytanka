import io.github.goropai.chytanka.core.book.TitlePage
import io.github.goropai.chytanka.core.convert.*
import kotlin.test.*

class TitlePageTest {
    private fun page(vararg l: Pair<Int, String>): PdfPageText { var y = 60f; return PdfPageText(l.map { (s, t) -> y += s * 1.4f; PdfLine(t, 60f, y, 400f, s.toFloat(), false, false) }, emptyList(), 600f, 800f) }
    private fun check(title: String, authors: String, file: String, vararg p: PdfPageText, meta: String? = null, by: String? = null, book: Boolean = true) =
        TitlePage.find(p.toList(), meta, by, file).let { assertEquals(title, it.title); assertEquals(authors, it.authors.joinToString(", ")); assertEquals(book, it.fromBook) }

    @Test fun bibliographicCard() {
        check("Введение в искусственный интеллект", "А. Е. Воробьев, К. А. Воробьев, К. К. Кушеков", "scan0001",
            page(12 to "Национальная программа", 12 to "«Искусственный интеллект»", 12 to "А. Е. Воробьев, К. А. Воробьев, К. К. Кушеков", 14 to "ВВЕДЕНИЕ В ИСКУССТВЕННЫЙ ИНТЕЛЛЕКТ", 12 to "Учебное пособие"),
            page(10 to "УДК 004.8", 10 to "ББК 32.813", 10 to "В75", 10 to "Р е ц е н з е н т :", 10 to "Воробьев, А. Е.", 10 to "В75 Введение в искусственный интеллект : учебное пособие / А. Е. Воро-", 10 to "бьев, К. А. Воробьев, К. К. Кушеков. – Москва ; Вологда : Инфра-Инжене-", 10 to "рия, 2026. – 132 с. : ил., табл."))
        // Після скісної риски лише перекладач: автор - у заголовку опису, повне ім'я - на титулі.
        check("Шаблоны проектирования для облачной среды", "Корнелия Дэвис", "ШаблоныПроектирования",
            page(26 to "Шаблоны проектирования", 26 to "для облачной среды", 12 to "КОРНЕЛИЯ ДЭВИС", 11 to "Предисловие ДЖИНА КИМА", 10 to "Москва, 2020"),
            page(10 to "УДК 004.42", 10 to "ББК 32.972", 10 to "Д94", 10 to "Дэвис К.", 10 to "Д94 Шаблоны проектирования для облачной среды / пер. с анг. Д. А. Беликова. –", 10 to "М.: ДМК Пресс, 2020. – 388 с.: ил."))
    }

    @Test fun titlePageAndCopyright() {
        val legal = page(9 to "Pro Spring 7 Volume I: An In-Depth Guide to the Spring Framework", 9 to "ISBN-13 (pbk): 979-8-8688-2591-0", 9 to "Copyright © 2027 by Iuliana Cosmina, Clarence Ho, Rob Harrop, Chris Schaefer", 9 to "This work is subject to copyright.")
        check("Pro Spring 7 Volume I", "Iuliana Cosmina, Clarence Ho, Rob Harrop, Chris Schaefer", "Pro Spring 7 Volume I_7Ed", page(30 to "Pro Spring 7", 30 to "Volume I", 14 to "An In-Depth Guide to the Spring", 12 to "Iuliana Cosmina", 12 to "Clarence Ho"), legal, meta = "Pro Spring 7 Volume I")
        check("Transformation Enterprise Architecture with Agentic AI", "Shivakumar R. Goniwada", "book", PdfPageText(emptyList(), emptyList(), 600f, 800f),
            page(28 to "Transformation Enterprise", 28 to "Architecture with", 28 to "Agentic AI", 18 to "Designing Intelligent, Adaptive,", 18 to "and Self-Governing Systems", 12 to "Shivakumar R. Goniwada"), page(9 to "Copyright © 2026 by Shivakumar R. Goniwada"))
    }

    @Test fun coverOnly() {
        check("Машинное обучение без библиотек", "Алекс Коган", "Машинное обучение без библиотек", page(18 to "Алекс Коган", 40 to "Машинное", 40 to "обучение", 38 to "без библиотек", 22 to "Пишем самые популярные", 22 to "классификаторы с нуля"))
        check("NLP с нуля: Трансформеры на чистом NumPy", "Алекс Коган", "NLP с нуля Трансформеры на чистом NumPy", page(12 to "ОРИЛИ", 48 to "NLP с нуля:", 26 to "Трансформеры", 26 to "на чистом NumPy", 14 to "Алекс Коган"))
    }

    @Test fun publisherAndForewordAreNotAuthors() {
        check("Cloud Native Patterns", "Cornelia Davis", "x1", page(28 to "Cloud Native Patterns", 14 to "Designing change-tolerant software", 14 to "CORNELIA DAVIS", 12 to "Foreword by GENE KIM", 12 to "MANNING", 12 to "Shelter Island"), page(9 to "©2019 by Manning Publications Co. All rights reserved."))
    }

    @Test fun fileNameWhenBookSaysNothing() {
        val plain = page(11 to "звичайний рядок тексту без назви", 11 to "ще один рядок", 11 to "і ще один")
        check("Securing AI-Driven Development", "M. Nauman", "Nauman M. - Securing AI-Driven Development - 2026", plain, book = false)
        check("Шаблоны Проектирования", "", "ШаблоныПроектирования", book = false); check("Тигролови", "Іван Багряний", "Іван Багряний - Тигролови", book = false)
        check("war and peace", "", "war_and_peace", plain, meta = "Microsoft Word - final.doc", by = "user", book = false)
        check("Clean Code", "Robert C. Martin", "Clean Code - Robert C. Martin (2008)", book = false)
    }
}
