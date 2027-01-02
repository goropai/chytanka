package io.github.goropai.chytanka.core.chat

import io.github.goropai.chytanka.core.translate.EngineException
import io.github.goropai.chytanka.core.translate.LlmEngine
import io.github.goropai.chytanka.core.translate.LlmReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject

/**
 * Перебір моделей. Якщо перша довго мовчить, підключаємо наступну, не кидаючи попередньої: відповідає та, що встигла раніше.
 * Після збою чи вичерпаного ліміту наступна починає одразу. [bad] пам'ятає між запитаннями, до якого часу модель краще не брати першою.
 */
class Race(
    private val models: List<Pair<String, LlmEngine>>, private val bad: MutableMap<String, Long>, private val first: Long = 12_000, private val next: Long = 6_000,
    private val clock: () -> Long = System::currentTimeMillis, private val onTry: (model: String, before: String?) -> Unit = { _, _ -> },
) : LlmEngine {
    override val id = "auto"; override val maxChars = models.minOf { it.second.maxChars }; override val parallelism = 1
    /** Модель, що відповіла останньою. */
    var winner = models[0].first; private set

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply = coroutineScope {
        val order = models.sortedBy { (m, _) -> bad[m]?.takeIf { it > clock() } ?: 0 }
        val done = Channel<Pair<String, Result<LlmReply>>>(Channel.UNLIMITED); val waiting = ArrayList<String>(); val problems = ArrayList<EngineException>(); var i = 0
        fun start() {
            val (m, e) = order[i]; onTry(m, order.getOrNull(i - 1)?.first); i++; waiting += m
            launch { done.send(m to try { Result.success(e.complete(system, user, schema)) } catch (x: EngineException) { Result.failure(x) }) }
        }
        start()
        var reply: LlmReply? = null
        while (reply == null) {
            val r = if (i == order.size) done.receive() else select<Pair<String, Result<LlmReply>>?> { done.onReceive { it }; onTimeout(if (i == 1) first else next) { null } }
            if (r == null) { start(); continue }
            val (m, result) = r; waiting -= m; reply = result.getOrNull()
            if (reply != null) { winner = m; bad -= m; waiting.forEach { bad[it] = clock() + PAUSE }; continue }
            val x = result.exceptionOrNull() as EngineException
            if (x is EngineException.Offline) { coroutineContext.cancelChildren(); throw x }
            problems += x; bad[m] = until(x, clock())
            if (i < order.size) start() else if (waiting.isEmpty()) throw problems.firstOrNull { it is EngineException.RateLimited } ?: problems.firstOrNull { it is EngineException.Transient } ?: problems[0]
        }
        coroutineContext.cancelChildren(); reply
    }

    companion object {
        private const val PAUSE = 600_000L
        fun until(x: EngineException, now: Long) = when (x) { is EngineException.RateLimited -> now + (x.retryAfterMs ?: 60_000); is EngineException.Unavailable -> x.resetAt ?: (now + 6 * PAUSE); else -> now + PAUSE }
    }
}
