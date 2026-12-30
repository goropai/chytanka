import io.github.goropai.chytanka.core.book.Spoken
import kotlin.test.*

class SpokenTest {
    private fun ru(a: String, b: String) = assertEquals(b, Spoken.text(a, "ru"))
    private fun uk(a: String, b: String) = assertEquals(b, Spoken.text(a, "uk"))

    @Test fun russianYears() {
        ru("Тюбингена, в 1623 г. изобрел Считающие часы", "Тюбингена, в 1623 году изобрел Считающие часы")
        ru("создал в 1642 г.", "создал в 1642 году."); ru("В 1990 г. д-р Х. Лебнер", "В 1990 году д-р Х. Лебнер")
        ru("15 мая 2012 г. к столетию", "15 мая 2012 года к столетию"); ru("в 1945 г. [100], когда", "в 1945 году [100], когда")
        ru("с 1941 г. до 1945 г., затем", "с 1941 года до 1945 года, затем"); ru("к 2030 г. вырастет", "к 2030 году вырастет")
        ru("(1950 г.)", "(1950 год)"); ru("отчет за 1950 г. готов", "отчет за 1950 год готов")
        ru("в 1941–1945 гг. шла", "в 1941–1945 годах шла"); ru("в XVII в. появилась", "в XVII веке появилась"); ru("в конце XIX в. появилась", "в конце XIX века появилась")
    }
    @Test fun otherAbbreviationsStay() {
        ru("в г. Москва живут", "в г. Москва живут"); ru("весом 250 г. и", "весом 250 г. и"); ru("на 5 г. больше", "на 5 г. больше"); ru("в 1623 году", "в 1623 году")
        assertEquals("in 1623 г. x", Spoken.text("in 1623 г. x", "en"))
    }
    @Test fun namesDoNotEndSentences() {
        for (s in listOf("Он родился в г. ", "Написал А. ", "Написал А. Е. ", "Встретил проф. ", "Он жил на ул. ")) assertTrue(Spoken.continues(s, "ru"), s)
        for (s in listOf("Живе у м. ", "Повість І. ", "Музей ім. ")) assertTrue(Spoken.continues(s, "uk"), s)
        for (s in listOf("Это было в 1950 г. ", "Высота 5 м. ", "Длина 20 см. ", "Это сделал я. ", "Конец. ", "Работает в США. ", "Он дал им. ")) assertFalse(Spoken.continues(s, "ru"), s)
        assertFalse(Spoken.continues("So do I. ", "en"))
    }
    @Test fun ukrainianYears() {
        uk("у 1991 р. відбувся", "у 1991 році відбувся"); uk("24 серпня 1991 р.", "24 серпня 1991 року."); uk("до 2030 р. зросте", "до 2030 року зросте")
        uk("у 1941–1945 рр. тривала", "у 1941–1945 роках тривала"); uk("у XIX ст. виник", "у XIX столітті виник")
    }
}
