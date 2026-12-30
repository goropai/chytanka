import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.convert.*
import java.io.File
import kotlin.test.*

class ContentsTest {
    private fun line(t: String, y: Float, x: Float = 60f, size: Float = 11f, bold: Boolean = false) = PdfLine(t, x, y, x + t.length * size * .5f, size, bold, false)
    private fun page(vararg l: PdfLine) = PdfPageText(l.toList(), emptyList(), 600f, 800f)
    private fun body(n: Int) = Array(14) { line("Звичайний текст сторінки $n, рядок $it, який нічого не означає для змісту.", 200f + it * 14) }
    private fun book(pages: List<PdfPageText>, check: (EpubBook) -> Unit) { val f = File.createTempFile("toc", ".epub"); try { PdfReflow(pages, emptyList(), BookMetadata("т")).write(f); EpubBook(f).use(check) } finally { f.delete() } }
    private fun EpubBook.all() = spine.indices.filter { it !in hidden }.joinToString("\n") { chapter(it).blocks.joinToString("\n") }

    /** Номери в змісті зсунуто на дві сторінки відносно файлу, одна назва на два рядки, один номер зіпсовано. */
    @Test fun printedContentsBecomesNavigation() {
        val dots = " ................ "
        val pages = listOf(page(line("НАЗВА КНИГИ", 300f, size = 24f)),
            page(line("ЗМІСТ", 80f, size = 14f), line("Вступ${dots}1", 110f), line("Глава 1. Перші кроки${dots}2", 124f), line("1.1. Дуже довга назва підрозділу, яка не", 138f), line("вміщується в рядок${dots}2", 152f), line("1.2. Другий підрозділ${dots}\$3", 166f), line("Глава 2. Далі${dots}4", 180f), line("2.1. Останній підрозділ${dots}4", 194f)),
            page(line("Вступ", 100f, size = 16f), *body(1)),
            page(line("Глава 1. Перші кроки", 100f, size = 16f), line("1.1. Дуже довга назва підрозділу, яка не вміщується в рядок", 150f, bold = true), *body(2)),
            page(line("1.2. Другий підрозділ", 100f, bold = true), *body(3)),
            page(line("Глава 2. Далі", 100f, size = 16f), line("2.1. Останній підрозділ", 150f, bold = true), *body(4)))
        book(pages) { b ->
            assertEquals(listOf("Вступ" to 0, "Глава 1. Перші кроки" to 0, "1.1. Дуже довга назва підрозділу, яка не вміщується в рядок" to 1, "1.2. Другий підрозділ" to 1, "Глава 2. Далі" to 0, "2.1. Останній підрозділ" to 1), b.toc.map { it.title to it.depth })
            val text = b.all(); assertFalse("ЗМІСТ" in text || "……" in text || "...." in text, text); assertTrue("НАЗВА КНИГИ" in text); b.showAll = true; assertTrue("ЗМІСТ" in b.all()); b.showAll = false
            assertEquals(1, Regex("1\\.2\\. Другий").findAll(text).count())
            for (t in b.toc) { val doc = b.xml(t.path); val at = t.fragment?.let { doc.getElementById(it)!!.parent()!! } ?: doc.body().getAllElements().first { it.local().startsWith("h") && it.local() != "html" && it.local() != "head" }; assertEquals(t.title, at.text()) }
        }
    }

    /** Зміст без номерів сторінок, як у надрукованих вебсторінках. */
    @Test fun contentsWithoutNumbers() {
        val pages = listOf(page(line("Оглавление", 80f, size = 14f), line("Введение в тему", 110f), line("Глава 1. Числа", 124f), line("Глава 2. Слова", 138f), line("Заключение книги", 152f)),
            page(line("Введение в тему", 100f, size = 16f), *body(1)), page(line("Глава 1. Числа", 100f, size = 16f), *body(2)), page(line("Глава 2. Слова", 100f, size = 16f), *body(3)), page(line("Заключение книги", 100f, size = 16f), *body(4)))
        book(pages) { b -> assertEquals(listOf("Введение в тему", "Глава 1. Числа", "Глава 2. Слова", "Заключение книги"), b.toc.map { it.title }); assertFalse("Оглавление" in b.all()) }
    }

    /** Покажчик і звичайна сторінка з цифрами наприкінці рядків - не зміст. */
    @Test fun indexIsNotContents() {
        val rows = Array(20) { line("термін номер ${'а' + it}, ${it * 3 + 10}", 100f + it * 14) }
        book(listOf(page(line("Книга", 100f, size = 20f), *body(1)), page(*body(2)), page(line("Предметний покажчик", 80f, size = 14f), *rows))) { b -> assertTrue("термін номер а" in b.all()) }
    }

    @Test fun epubContentsPageIsHiddenAndCompletesToc() {
        val f = File.createTempFile("toc", ".epub"); try {
            EpubWriter(f.outputStream(), BookMetadata("т")).run {
                chapter(null, "<h1>Зміст</h1><p><a href=\"a.xhtml\">Перший розділ</a></p><p><a href=\"a.xhtml#x\">1.1. Підрозділ</a></p><p><a href=\"b.xhtml\">Другий розділ</a></p>", name = "c.xhtml")
                chapter("Перший розділ", "<h1>Перший розділ</h1><p>Текст із <a href=\"b.xhtml\">посиланням</a>.</p><h2 id=\"x\">1.1. Підрозділ</h2><p>Текст.</p>", name = "a.xhtml"); chapter(null, "<h1>Другий розділ</h1><p>Кінець.</p>", name = "b.xhtml"); finish()
            }
            EpubBook(f).use { b -> assertEquals(setOf(0), b.hidden); assertEquals(1, b.shown(0)); assertEquals(-1, b.shown(0, -1)); assertEquals(listOf("Перший розділ" to 0, "1.1. Підрозділ" to 1, "Другий розділ" to 0), b.toc.map { it.title to it.depth }) }
        } finally { f.delete() }
    }

    @Test fun textFileContents() {
        val src = File.createTempFile("книга", ".txt"); val f = File(src.path + ".epub"); try {
            src.writeText("Моя книга\nЗміст\nПочаток шляху 3\nСередина шляху 9\nКінець шляху 12\nПочаток шляху\nБув ранок.\nСередина шляху\nБув день.\nКінець шляху\nНастала ніч.\n")
            Converters.toEpub(src, f); EpubBook(f).use { b -> assertEquals(listOf("Початок шляху", "Середина шляху", "Кінець шляху"), b.toc.map { it.title }.takeLast(3)); assertFalse("Зміст" in b.all()) }
        } finally { src.delete(); f.delete() }
    }

    /** Титул, вихідні дані й подяки - у «Про книгу»; присвята й передмова лишаються в тексті. */
    @Test fun servicePagesLeaveText() {
        val pages = listOf(page(line("Дивна книга", 300f, size = 24f), line("Іван Петренко", 340f)),
            page(line("УДК 821.161.2", 80f), line("ISBN 978-966-000-111-2", 100f), line("© Іван Петренко, 2021", 114f), line("Видавництво «Добра книга», 2021", 128f), line("Наклад 500 прим.", 142f)),
            page(line("Моїй мамі", 300f)), page(line("Подяки", 100f, size = 16f), line("Дякую всім, хто читав рукопис.", 150f)),
            page(line("Передмова", 100f, size = 16f), *body(1)), page(line("Глава 1. Початок", 100f, size = 16f), *body(2)), page(line("Глава 2. Далі", 100f, size = 16f), *body(3)))
        val marks = listOf(PdfOutline("Подяки", 3, 0), PdfOutline("Передмова", 4, 0), PdfOutline("Глава 1. Початок", 5, 0), PdfOutline("Глава 2. Далі", 6, 0))
        val f = File.createTempFile("info", ".epub"); try {
            PdfReflow(pages, marks, BookMetadata("Дивна книга")).write(f)
            EpubBook(f).use { b -> val text = b.all(); for (t in listOf("Моїй мамі", "Передмова", "Глава 1", "Глава 2")) assertTrue(t in text, t); for (t in listOf("ISBN", "Подяки", "Дякую", "Іван Петренко")) assertFalse(t in text, t)
                val about = b.aboutPages.joinToString("\n") { b.aboutText(it) }; assertTrue("Дякую всім" in about)
                assertEquals(mapOf("Видавництво" to "«Добра книга»", "Рік" to "2021", "ISBN" to "978-966-000-111-2", "Тираж" to "500 прим"), AboutBook.facts(about, null, b.metadata).toMap())
                b.showAll = true; assertTrue("Дякую всім" in b.all()) }
        } finally { f.delete() }
    }
}
