import io.github.goropai.chytanka.core.chat.Race
import io.github.goropai.chytanka.core.translate.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class RaceTest {
    private class Fake(override val id: String, val wait: Long = 0, val error: EngineException? = null) : LlmEngine {
        override val maxChars = 1000; override val parallelism = 1; var calls = 0; var finished = 0
        override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply { calls++; delay(wait); error?.let { throw it }; finished++; return LlmReply(id, Usage(1, 1)) }
    }
    private val bad = HashMap<String, Long>()
    private fun race(vararg f: Fake) = Race(f.map { it.id to it }, bad, 150, 100, { 1000 })
    private fun ask(r: Race) = runBlocking { r.complete("", "", JsonObject(emptyMap())).json }

    @Test fun quickModelAnswersAlone() { val a = Fake("a"); val b = Fake("b"); assertEquals("a", ask(race(a, b))); assertEquals(0, b.calls); assertTrue(bad.isEmpty()) }

    /** Повільну модель не кидаємо: якщо вона встигне раніше за запасну, візьмемо її відповідь. */
    @Test fun slowModelMayStillWin() { val r = race(Fake("a", 400), Fake("b", 5000)); assertEquals("a", ask(r)); assertEquals("a", r.winner); assertEquals(setOf("b"), bad.keys) }

    @Test fun silentModelIsReplacedAndGoesLastNextTime() {
        val a = Fake("a", 60_000); val b = Fake("b"); val r = race(a, b); val t = System.currentTimeMillis()
        assertEquals("b", ask(r)); assertEquals("b", r.winner); assertEquals("b", ask(r)); assertEquals(1, a.calls); assertEquals(0, a.finished); assertTrue(System.currentTimeMillis() - t < 10_000)
    }

    @Test fun limitMovesOnAtOnceAndIsRemembered() {
        val a = Fake("a", error = EngineException.Unavailable("квота", 777_000)); val b = Fake("b")
        assertEquals("b", ask(race(a, b))); assertEquals(777_000L, bad["a"])
    }

    @Test fun allFailedAndOffline() {
        assertFailsWith<EngineException.RateLimited> { ask(race(Fake("a", error = EngineException.Transient("503")), Fake("b", error = EngineException.RateLimited(5000, "ліміт")))) }
        bad.clear(); val b = Fake("b"); assertFailsWith<EngineException.Offline> { ask(race(Fake("a", error = EngineException.Offline("немає мережі")), b)) }; assertEquals(0, b.calls); assertTrue(bad.isEmpty())
    }
}
