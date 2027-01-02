import io.github.goropai.chytanka.core.chat.Aloud
import kotlin.test.*

class AloudTest {
    /** Кожне речення звучить один раз, хоч якими частинами надходить текст. */
    @Test fun everySentenceOnce() {
        val text = "Доглядач **запалює** лампу ⟦1⟧. Потім пише в журнал!\n\n- Перший пункт\n- Другий `пункт` ⟦2⟧\n\nКінець"
        val want = listOf("Доглядач запалює лампу.", "Потім пише в журнал!", "Перший пункт", "Другий пункт", "Кінець")
        for (step in listOf(1, 3, 17, 1000)) { val a = Aloud(); val out = ArrayList<String>(); for (n in step until text.length step step) out += a.next(text.take(n), false, "uk"); out += a.next(text, true, "uk"); assertEquals(want, out, "крок $step"); assertTrue(a.next(text, true, "uk").isEmpty()) }
    }

    @Test fun startsOverAndSkipsCode() {
        val a = Aloud(); assertEquals(listOf("One."), a.next("One. Two", false, "en")); assertEquals(listOf("New."), a.next("New. Text", false, "en"))
        val b = Aloud(); assertEquals(listOf("Так."), b.next("Так. Ось:\n```\nx = 1. y", false, "uk").take(1)); assertFalse(b.next("Так. Ось:\n```\nx = 1. y\n```\nУсе. ", true, "uk").any { "x =" in it })
    }
}
