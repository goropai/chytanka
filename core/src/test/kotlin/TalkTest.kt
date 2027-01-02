import io.github.goropai.chytanka.core.chat.*
import io.github.goropai.chytanka.core.translate.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class TalkTest {
    private class Fake(private vararg val replies: Any) : LlmEngine {
        override val id = "fake"; override val maxChars = 1000; override val parallelism = 1; val seen = ArrayList<JsonObject>()
        override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply {
            seen += Json.parseToJsonElement(user).jsonObject
            return when (val r = replies[seen.size - 1]) { is Exception -> throw r; else -> LlmReply(r as String, Usage(100, 10)) }
        }
    }
    private val books = listOf(BookRef(7, "Маяк", "QA", "uk"), BookRef(8, "Lighthouse", "QA", "en"))
    private fun found(n: Int, book: Long = 7) = Found(book, "Маяк", n, 0, 0, "Розділ $n", "текст $n")
    private fun search(vararg q: String) = """{"queries":[${q.joinToString(",") { """{"text":"$it","book":0}""" }}],"answer":"","basis":""}"""

    @Test fun searchesThenAnswersWithRenumberedSources() = runBlocking {
        val f = Fake(search("маяк", "lamp"), """{"queries":[],"answer":"Лампу запалює доглядач [[3]]. Він пише журнал [[1, 3]] і [[99]] a[1].","basis":"books"}""")
        val a = Talk(f, TalkOptions()) { q, _ -> when (q.text) { "маяк" -> listOf(found(1), found(2)); "lamp" -> listOf(found(2), found(3)); else -> emptyList() } }.ask("Хто запалює?", emptyList(), books)
        // Уривки йдуть по черзі з кожного запиту й без повторів: 1, 2, 3.
        assertEquals("Лампу запалює доглядач ⟦1⟧. Він пише журнал ⟦2⟧⟦1⟧ і  a[1].", a.text)
        assertEquals(listOf(3, 1), a.sources.map { it.chapter }); assertEquals("books", a.basis); assertEquals(200, a.usage.inputTokens)
        assertEquals(3, f.seen[1]["excerpts"]!!.jsonArray.size); assertEquals(Talk.ROUNDS - 1, f.seen[1]["searches_left"]!!.jsonPrimitive.int)
    }

    /** Знайдене за словами запитання модель бачить одразу; коротке уточнення шукаємо разом із попереднім запитанням. */
    @Test fun answersAtOnceWhenFirstSearchIsEnough() = runBlocking {
        val f = Fake("""{"queries":[],"answer":"Доглядач [[1]].","basis":"books"}"""); var asked = ""
        val a = Talk(f, TalkOptions()) { q, _ -> asked = q.text; listOf(found(5)) }.ask("А чому?", listOf(Turn(true, "Хто запалює лампу?"), Turn(false, "Доглядач")), books)
        assertEquals("books", a.basis); assertEquals(1, f.seen.size); assertEquals("Хто запалює лампу? А чому?", asked)
    }

    /** Запитання іншою мовою: перше «не знайдено» без власного пошуку не приймаємо й не показуємо. */
    @Test fun insistsOnSearchBeforeGivingUp() = runBlocking {
        val f = Fake("""{"queries":[],"basis":"none","answer":"No key here."}""", search("ключ число"), """{"queries":[],"basis":"books","answer":"41 [[1]]."}"""); val parts = ArrayList<String>()
        val e = object : LlmEngine by f { override suspend fun stream(system: String, user: String, schema: JsonObject, onPart: (String) -> Unit) = f.complete(system, user, schema).also { onPart(it.json) } }
        val a = Talk(e, TalkOptions()) { q, _ -> if ("ключ" in q.text) listOf(found(1)) else emptyList() }.ask("What number is on the key?", emptyList(), books, onPart = { parts += it })
        assertEquals("41 ⟦1⟧.", a.text); assertEquals("books", a.basis); assertEquals(listOf("41 ⟦1⟧."), parts)
        assertNull(f.seen[0]["search_first"]); assertNotNull(f.seen[1]["search_first"]); assertNull(f.seen[2]["search_first"])
        // Якщо модель і після цього відмовилася, приймаємо: зайвих звернень немає.
        val g = Fake(*Array(5) { """{"queries":[],"basis":"none","answer":"Немає."}""" }); assertEquals("none", Talk(g, TalkOptions()) { _, _ -> emptyList() }.ask("?", emptyList(), books).basis); assertEquals(2, g.seen.size)
    }

    /** Модель, яка лише шукає, не повинна витрачати запити без кінця. */
    @Test fun stopsSearching() = runBlocking {
        val f = Fake(*Array(9) { search("слово $it") })
        assertFailsWith<EngineException.BadOutput> { Talk(f, TalkOptions()) { _, _ -> emptyList() }.ask("?", emptyList(), books) }
        assertEquals(Talk.ROUNDS + 1, f.seen.size)
    }

    @Test fun claimWithoutSourcesIsNotFromBooks() = runBlocking {
        assertEquals("general", Talk(Fake("""{"queries":[],"answer":"Так.","basis":"books"}"""), TalkOptions()) { _, _ -> emptyList() }.ask("?", emptyList(), books).basis)
        assertEquals("none", Talk(Fake(search("маяк"), """{"queries":[],"answer":"Цього немає [[1]].","basis":"none"}"""), TalkOptions()) { _, _ -> listOf(found(1)) }.ask("?", emptyList(), books).basis)
    }

    @Test fun waitsOnceForRateLimitAndRetriesBrokenReply() = runBlocking {
        val steps = ArrayList<Step>()
        val a = Talk(Fake(EngineException.RateLimited(1, "ліміт"), "не json", """{"queries":[],"answer":"Так","basis":"none"}""", """{"queries":[],"answer":"Так","basis":"none"}"""), TalkOptions()) { _, _ -> emptyList() }.ask("?", emptyList(), books, onStep = { steps += it })
        assertEquals("none", a.basis); assertEquals(1, steps.count { it is Step.Wait })
        assertFailsWith<EngineException.Unavailable> { Talk(Fake(EngineException.Unavailable("квота")), TalkOptions()) { _, _ -> emptyList() }.ask("?", emptyList(), books) }; Unit
    }

    @Test fun passagesKeepTheirPlace() {
        val long = (1..80).joinToString(" ") { "Речення номер $it про маяк і море." }; val blocks = listOf("Розділ", "  ", "Перший абзац.", long, "Кінець.")
        val p = Passages.split(4, "Розділ", blocks)
        assertTrue(p.size in 2..4 && p.all { it.text.length < 2000 && it.chapter == 4 }); assertEquals(0, p[0].block)
        p.drop(1).forEach { assertTrue(Passages.clean(blocks[it.block].substring(it.offset)).startsWith(it.text.take(30)), it.text) }
        assertEquals(80, Regex("Речення номер \\d+").findAll(p.joinToString(" ") { it.text }).map { it.value }.distinct().count())
        assertEquals(1, Passages.split(0, "", listOf("х".repeat(5000))).count { it.offset == 0 })
        assertEquals("зміна й код", Passages.clean("змі\u00ADна  и\u0306 код"))
    }

    @Test fun wordsMatchOtherForms() {
        fun hit(q: String, t: String) = Words.terms(q).all { s -> t.lowercase().split(' ').any { if (s.endsWith("*")) it.startsWith(s.dropLast(1)) else it == s } }
        assertTrue(hit("нейронними мережами", "нейронна мережа")); assertTrue(hit("training networks", "train network")); assertTrue(hit("що таке docker", "docker таке")); assertTrue(hit("мова", "мови"))
        assertEquals(listOf("2024"), Words.terms("у 2024")); assertTrue(Words.terms("що це").isNotEmpty()); assertTrue(Words.terms("\"* OR -(").none { it.any { c -> c in "\"(-" } })
    }

    @Test fun rarerWordsWeighMore() {
        fun m(rare: Int, usual: Int) = intArrayOf(2, 1, 1000, 100, 100, rare, 3, 3, usual, 900, 800)
        assertTrue(Rank.bm25(m(1, 0)) > Rank.bm25(m(0, 3))); assertTrue(Rank.bm25(m(1, 1)) > Rank.bm25(m(1, 0))); assertEquals(0.0, Rank.bm25(m(0, 0)))
    }
}
