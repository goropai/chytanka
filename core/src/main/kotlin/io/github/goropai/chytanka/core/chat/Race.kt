package io.github.goropai.chytanka.core.chat

import io.github.goropai.chytanka.core.translate.EngineException
import io.github.goropai.chytanka.core.translate.LlmEngine
import io.github.goropai.chytanka.core.translate.LlmReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject

/**
 * Перебір моделей. Якщо перша довго мовчить, підключаємо наступну, не кидаючи попередньої: відповідає та, що першою почала писати.
 * Після збою чи вичерпаного ліміту наступна починає одразу. [bad] пам'ятає між запитаннями, до якого часу модель краще не брати першою.
 */
class Race(
    private val models: List<Pair<String, LlmEngine>>, private val bad: MutableMap<String, Long>, private val first: Long = 12_000, private val next: Long = 6_000, /** Скільки чекати, якщо відповідь обірвалася на півслові. */ private val stall: Long = 30_000,
    private val clock: () -> Long = System::currentTimeMillis, private val onTry: (model: String, before: String?) -> Unit = { _, _ -> },
) : LlmEngine {
    override val id = "auto"; override val maxChars = models.minOf { it.second.maxChars }; override val parallelism = 1
    /** Модель, що відповіла останньою. */
    var winner = models[0].first; private set

    override suspend fun complete(system: String, user: String, schema: JsonObject) = stream(system, user, schema) {}

    /** [part] - модель пише, [result] - закінчила або дала збій. */
    private class Event(val model: String, val part: String?, val result: Result<LlmReply>? = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun stream(system: String, user: String, schema: JsonObject, onPart: (String) -> Unit): LlmReply = coroutineScope {
        val order = models.sortedBy { (m, _) -> bad[m]?.takeIf { it > clock() } ?: 0 }
        val events = Channel<Event>(Channel.UNLIMITED); val running = LinkedHashMap<String, Job>(); val problems = ArrayList<EngineException>(); var i = 0; var writer: String? = null
        fun start() {
            val (m, e) = order[i]; onTry(m, order.getOrNull(i - 1)?.first); i++
            running[m] = launch { events.send(Event(m, null, try { Result.success(e.stream(system, user, schema) { events.trySend(Event(m, it)) }) } catch (x: EngineException) { Result.failure(x) })) }
        }
        fun dropOthers(m: String) { running.keys.filter { it != m }.forEach { bad[it] = clock() + PAUSE; running.remove(it)?.cancel() } }
        start()
        var reply: LlmReply? = null
        while (reply == null) {
            val limit = if (writer != null) stall else if (i == 1) first else next
            val e = if (i == order.size) events.receive() else select<Event?> { events.onReceive { it }; onTimeout(limit) { null } }
            if (e == null) { writer = null; start(); continue }
            val m = e.model; if (m !in running) continue
            // Хто почав писати, той і відповідає: решту зупиняємо, щоб не витрачати їхній ліміт.
            if (e.part != null) { if (writer != m) { writer = m; dropOthers(m) }; onPart(e.part); continue }
            running -= m; reply = e.result!!.getOrNull()
            if (reply != null) { winner = m; bad -= m; dropOthers(m); continue }
            val x = e.result.exceptionOrNull() as EngineException; if (writer == m) writer = null
            if (x is EngineException.Offline) { coroutineContext.cancelChildren(); throw x }
            problems += x; bad[m] = until(x, clock())
            if (i < order.size) start() else if (running.isEmpty()) throw problems.firstOrNull { it is EngineException.RateLimited } ?: problems.firstOrNull { it is EngineException.Transient } ?: problems[0]
        }
        coroutineContext.cancelChildren(); reply
    }

    companion object {
        private const val PAUSE = 600_000L
        fun until(x: EngineException, now: Long) = when (x) { is EngineException.RateLimited -> now + (x.retryAfterMs ?: 60_000); is EngineException.Unavailable -> x.resetAt ?: (now + 6 * PAUSE); else -> now + PAUSE }
    }
}
