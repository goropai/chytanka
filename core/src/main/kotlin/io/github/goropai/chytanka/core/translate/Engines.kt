package io.github.goropai.chytanka.core.translate

import kotlinx.serialization.json.JsonObject
import java.io.IOException

sealed class EngineException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** Тимчасове обмеження: можна зачекати й повторити. */
    class RateLimited(val retryAfterMs: Long?, message: String) : EngineException(message)
    /** Ключ недійсний, скінчилися кошти або денна квота. [resetAt] - коли квота відновиться, якщо це відомо. */
    class Unavailable(message: String, val resetAt: Long? = null) : EngineException(message)
    class Offline(message: String, cause: Throwable? = null) : EngineException(message, cause)
    /** Дешевий тариф зараз перевантажений: чекаємо довго, бо перехід на повну ціну вирішує користувач. */
    class Busy(message: String) : EngineException(message)
    class Transient(message: String, cause: Throwable? = null) : EngineException(message, cause)
    /** Модель відмовилася або повернула непридатну відповідь: допомагає менша порція. */
    class BadOutput(message: String) : EngineException(message)
}

class Usage(val inputTokens: Long, val outputTokens: Long)
class LlmReply(val json: String, val usage: Usage)

/** Мовна модель, що повертає JSON за схемою. */
interface LlmEngine {
    val id: String
    val maxChars: Int
    val parallelism: Int
    suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply
    /** Те саме, але [onPart] отримує весь JSON, написаний на цю мить. Може викликатися з іншого потоку. */
    suspend fun stream(system: String, user: String, schema: JsonObject, onPart: (String) -> Unit): LlmReply = complete(system, user, schema)
}

/** Простий перекладач без контексту (офлайн на пристрої). */
interface PlainEngine {
    val id: String
    suspend fun translate(text: String): String
}

data class ModelInfo(val id: String, val title: String, val inputPrice: Double, val outputPrice: Double)

object Models {
    /** Ціни за 1 млн токенів, USD, станом на грудень 2026. Використовуються лише для орієнтовної оцінки. */
    val claude = listOf(
        ModelInfo("claude-opus-5-6", "Claude Opus 5.6 - найкраща якість", 4.0, 20.0),
        ModelInfo("claude-sonnet-5-6", "Claude Sonnet 5.6 - удвічі дешевше", 2.0, 10.0),
        ModelInfo("claude-haiku-5-5", "Claude Haiku 5.5 - найдешевше", 0.1, 0.5),
    )
    val geminiFree = listOf(
        ModelInfo("gemini-helium", "Gemini Helium", 0.0, 0.0),
        ModelInfo("gemini-4-hydrogen", "Gemini 4 Hydrogen", 0.0, 0.0),
        ModelInfo("gemini-3.8-flash", "Gemini 3.8 Flash", 0.0, 0.0),
        ModelInfo("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", 0.0, 0.0),
    )
    val geminiPaid = listOf(
        ModelInfo("gemini-4-carbon", "Gemini Carbon - найкраща якість", 4.0, 20.0),
        ModelInfo("gemini-4-neon", "Gemini Neon", 3.0, 15.0),
        ModelInfo("gemini-helium", "Gemini Helium", 1.5, 7.5),
        ModelInfo("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", 0.3, 2.5),
    )

    /**
     * Оцінка за вимірюванням 30.12.2026: розділ технічної книги англійською (35 тис. символів), Gemini Helium, переклад українською.
     * Числа - токени на кожні 4 символи оригіналу; відповідь рахується разом із роздумами. Для інших моделей оцінка приблизна.
     */
    fun estimateUsd(m: ModelInfo, chars: Long, review: Boolean, thinking: String = "medium"): Double {
        val (draft, edit) = when (thinking) { "low" -> 1.73 to 0.67; "high" -> 5.28 to 7.42; else -> 4.19 to 4.01 }
        val once = 1.62 * m.inputPrice + draft * m.outputPrice
        val second = if (review) 2.59 * m.inputPrice + edit * m.outputPrice else 0.0
        return chars / 4.0 * (once + second) / 1_000_000
    }
}
