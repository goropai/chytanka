package io.github.goropai.chytanka.core.translate

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.PaymentRequiredException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.helpers.BetaMessageAccumulator
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

class ClaudeEngine(apiKey: String, private val model: String, baseUrl: String? = null) : LlmEngine {
    override val id = "claude:$model"
    override val maxChars = 9_000
    override val parallelism = 3

    private val client: AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).apply { baseUrl?.let { baseUrl(it) } }.build()

    override suspend fun complete(system: String, user: String, schema: JsonObject) = stream(system, user, schema) {}

    override suspend fun stream(system: String, user: String, schema: JsonObject, onPart: (String) -> Unit): LlmReply {
        val format = BetaJsonOutputFormat.builder().schema(
            BetaJsonOutputFormat.Schema.builder().apply { schema.forEach { (k, v) -> putAdditionalProperty(k, JsonValue.from(v.plain())) } }.build(),
        ).build()
        val params = MessageCreateParams.builder().model(model).maxTokens(64_000)
            .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(system).cacheControl(BetaCacheControlEphemeral.builder().build()).build()))
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).format(format).build())
            .addUserMessage(user)
            .apply {
                // Якщо класифікатор безпеки відхилить фрагмент, сервер сам повторить запит на запасній моделі.
                if (!model.contains("haiku")) { addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01); fallbacksDefault() }
            }.build()
        val message = try {
            runInterruptible(Dispatchers.IO) {
                val acc = BetaMessageAccumulator.create(); val written = StringBuilder()
                client.beta().messages().createStreaming(params).use { s -> s.stream().forEach { e ->
                    acc.accumulate(e)
                    // Запасна модель починає новий блок і пише відповідь спочатку.
                    if (e.contentBlockStart().isPresent) written.clear()
                    e.contentBlockDelta().orElse(null)?.delta()?.text()?.orElse(null)?.let { written.append(it.text()); onPart(written.toString()) }
                } }
                acc.message()
            }
        } catch (e: AnthropicException) {
            currentCoroutineContext().ensureActive()
            throw map(e)
        }
        val stop = message.stopReason().orElse(null)
        if (stop != BetaStopReason.END_TURN) throw EngineException.BadOutput("Claude зупинився: $stop")
        // Після переходу на запасну модель придатний лише останній текстовий блок.
        val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.lastOrNull().orEmpty()
        val u = message.usage()
        val input = u.inputTokens() + u.cacheReadInputTokens().orElse(0L) + u.cacheCreationInputTokens().orElse(0L)
        return LlmReply(text, Usage(input, u.outputTokens()))
    }

    private fun map(e: AnthropicException): EngineException {
        val msg = "Claude: ${e.message?.take(300)}"
        return when (e) {
            is UnauthorizedException, is PermissionDeniedException, is PaymentRequiredException -> EngineException.Unavailable(msg)
            is NotFoundException -> EngineException.Unavailable("Claude: модель $model недоступна")
            is RateLimitException -> EngineException.RateLimited(e.headers().values("retry-after").firstOrNull()?.toLongOrNull()?.times(1000), msg)
            is InternalServerException -> EngineException.Transient(msg, e)
            is BadRequestException -> if ("credit balance" in e.message.orEmpty()) EngineException.Unavailable("Claude: недостатньо коштів на рахунку") else EngineException.BadOutput(msg)
            is AnthropicServiceException -> if (e.statusCode() in 400..499) EngineException.BadOutput(msg) else EngineException.Transient(msg, e)
            is AnthropicIoException -> EngineException.Offline(msg, e)
            else -> EngineException.Transient(msg, e)
        }
    }

    private fun JsonElement.plain(): Any? = when (this) {
        is JsonObject -> mapValues { it.value.plain() }
        is JsonArray -> map { it.plain() }
        is JsonNull -> null
        is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: content.toDouble()
    }
}
