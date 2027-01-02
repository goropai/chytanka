import io.github.goropai.chytanka.core.chat.*
import io.github.goropai.chytanka.core.translate.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import kotlin.test.*

class StreamTest {
    private val found = List(3) { Found(1, "Маяк", it, 0, 0, "", "текст") }

    @Test fun partialAnswer() {
        assertNull(Talk.partial("""{"queries":[{"text":"маяк \"answer\": \"","book":0}],"ans""", found))
        assertNull(Talk.partial("""{"queries":[],"answer":"""", found))
        assertEquals("Рядок\nі \"лапки\"", Talk.partial("""{"queries":[],"answer":"Рядок\nі \"лапки\"\""".dropLast(1), found))
        assertEquals("їжак", Talk.partial("""{"answer":"\u0457жак\u04""", found))
        assertEquals("Так ⟦1⟧ і ні", Talk.partial("""{"answer":"Так [[3]] і ні[[2""", found)); assertEquals("Так", Talk.partial("""{"answer":"Так[""", found))
        assertEquals("Кінець", Talk.partial("""{"answer":"Кінець","basis":"books"}""", found))
    }

    @Test fun markersInAnyForm() {
        assertEquals("А ⟦1⟧⟦2⟧, б ⟦2⟧ ⟦1⟧ масив[[x]]", Talk.cite("А [[1], [2]], б [[2]] [[1]] масив[[x]]", found).first)
        assertEquals("А ⟦1⟧", Talk.partial("""{"answer":"А [[1]] [[2], [3""", found)); assertEquals("А ⟦1⟧", Talk.partial("""{"answer":"А [[1]]""", found))
    }

    @Test fun gluedListIsSplit() = assertEquals("Деталі:\n* **Назва:** Маяк ⟦1⟧.\n* **Автор:** 2 * 3", Talk.cite("Деталі: * **Назва:** Маяк [[2]]. * **Автор:** 2 * 3", found).first)

    private fun chunk(text: String, end: String = "") = """data: {"candidates":[{"content":{"parts":[{"text":"$text"}]}$end}],"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":3}}""" + "\r\n\r\n"

    @Test fun geminiStream() = MockWebServer().use { s ->
        s.start(); val e = GeminiEngine("k", "m", true, s.url("/").toString().trimEnd('/')); val schema = JsonObject(emptyMap()); val parts = ArrayList<String>()
        s.enqueue(MockResponse(body = chunk("{") + chunk("мая") + chunk("к}", ""","finishReason":"STOP"""")))
        val r = runBlocking { e.stream("", "", schema) { parts += it } }
        assertEquals("{маяк}", r.json); assertEquals(listOf("{", "{мая", "{маяк}"), parts); assertEquals(7, r.usage.inputTokens); assertTrue("streamGenerateContent?alt=sse" in s.takeRequest().url.toString())
        s.enqueue(MockResponse(503, body = "{}")); assertFailsWith<EngineException.Transient> { runBlocking { e.stream("", "", schema) {} } }
        s.enqueue(MockResponse(body = chunk("{") + chunk("обрив"))); assertFailsWith<EngineException.Transient> { runBlocking { e.stream("", "", schema) {} } }
        s.enqueue(MockResponse(body = chunk("{") + """data: {"error":{"code":429,"message":"ліміт"}}""" + "\n\n")); assertFailsWith<EngineException.RateLimited> { runBlocking { e.stream("", "", schema) {} } }; Unit
    }
}
