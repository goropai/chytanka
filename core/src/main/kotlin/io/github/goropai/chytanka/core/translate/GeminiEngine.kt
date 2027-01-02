package io.github.goropai.chytanka.core.translate

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GeminiEngine(
    private val apiKey: String,
    private val model: String,
    free: Boolean,
    private val baseUrl: String = "https://generativelanguage.googleapis.com",
    /** Тариф Flex: та сама модель за пів ціни, але відповідь може чекати в черзі кілька хвилин. */
    private val flex: Boolean = false,
    /** Рівень роздумів (minimal, low, medium, high); null - стандартний для моделі. Роздуми оплачуються як відповідь. */
    private val thinking: String? = null,
    private val http: OkHttpClient = if (flex) patient else client,
) : LlmEngine {
    override val id = "gemini:$model"
    // Безкоштовний тариф обмежує кількість запитів, тому порції більші, а запити послідовні.
    override val maxChars = if (free) 14_000 else 9_000
    override val parallelism = if (free) 1 else 3

    override suspend fun complete(system: String, user: String, schema: JsonObject) = ask(system, user, null, schema)

    /** Запит із зображенням JPEG. */
    suspend fun look(system: String, user: String, jpeg: ByteArray, schema: JsonObject) = ask(system, user, jpeg, schema)

    override suspend fun stream(system: String, user: String, schema: JsonObject, onPart: (String) -> Unit): LlmReply {
        val chunks = ArrayList<JsonObject>(); val written = StringBuilder()
        val (code, text) = http.await(request(system, user, null, schema, "streamGenerateContent?alt=sse")) { line ->
            if (!line.startsWith("data:")) return@await
            val chunk = runCatching { Json.parseToJsonElement(line.substring(5)).jsonObject }.getOrNull() ?: return@await
            chunks += chunk; val t = textOf(chunk); if (t.isNotEmpty()) { written.append(t); onPart(written.toString()) }
        }
        if (code != 200) throw error(code, text)
        // Помилка посеред потоку приходить з кодом 200.
        chunks.firstNotNullOfOrNull { it["error"] as? JsonObject }?.let { e -> throw error(e["code"]?.jsonPrimitive?.intOrNull ?: 500, buildJsonObject { put("error", e) }.toString()) }
        return reply(chunks)
    }

    private suspend fun ask(system: String, user: String, jpeg: ByteArray?, schema: JsonObject): LlmReply {
        val (code, text) = http.await(request(system, user, jpeg, schema, "generateContent"))
        if (code != 200) throw error(code, text)
        return reply(listOf(runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { throw EngineException.Transient("Gemini: некоректна відповідь") }))
    }

    private fun request(system: String, user: String, jpeg: ByteArray?, schema: JsonObject, method: String): Request {
        val body = buildJsonObject {
            putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", system) } } }
            putJsonArray("contents") { addJsonObject { put("role", "user"); putJsonArray("parts") {
                if (jpeg != null) addJsonObject { putJsonObject("inlineData") { put("mimeType", "image/jpeg"); put("data", java.util.Base64.getEncoder().encodeToString(jpeg)) } }
                addJsonObject { put("text", user) }
            } } }
            putJsonObject("generationConfig") {
                put("responseMimeType", "application/json")
                put("responseJsonSchema", schema)
                put("maxOutputTokens", 60_000)
                if (thinking != null) putJsonObject("thinkingConfig") { put("thinkingLevel", thinking.uppercase()) }
            }
            if (flex) put("serviceTier", "flex")
        }
        return Request.Builder().url("$baseUrl/v1beta/models/$model:$method")
            .header("x-goog-api-key", apiKey).post(body.toString().toRequestBody(JSON_TYPE)).build()
    }

    private fun textOf(root: JsonObject) = ((root["candidates"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts") as? JsonArray).orEmpty().map { it.jsonObject }
        .filter { it["thought"]?.jsonPrimitive?.booleanOrNull != true }.joinToString("") { it["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }

    /** Відповідь цілком або частинами: текст складаємо, а причина завершення й лічильники - в останніх частинах. */
    private fun reply(roots: List<JsonObject>): LlmReply {
        roots.firstNotNullOfOrNull { it["promptFeedback"] }?.jsonObject?.get("blockReason")?.let { throw EngineException.BadOutput("Gemini заблокував фрагмент: ${it.jsonPrimitive.content}") }
        val candidates = roots.mapNotNull { (it["candidates"] as? JsonArray)?.firstOrNull()?.jsonObject }; if (candidates.isEmpty()) throw EngineException.BadOutput("Gemini: порожня відповідь")
        val finish = candidates.lastOrNull { "finishReason" in it }?.get("finishReason")?.jsonPrimitive?.contentOrNull
        if (finish == null && roots.size > 1) throw EngineException.Transient("Gemini: відповідь обірвалася")
        if (finish != null && finish != "STOP") throw EngineException.BadOutput("Gemini зупинився: $finish")
        val out = roots.joinToString("", transform = ::textOf)
        val u = roots.lastOrNull { "usageMetadata" in it }?.get("usageMetadata")?.jsonObject
        fun n(k: String) = u?.get(k)?.jsonPrimitive?.longOrNull ?: 0
        return LlmReply(out, Usage(n("promptTokenCount"), n("candidatesTokenCount") + n("thoughtsTokenCount")))
    }

    private fun error(code: Int, text: String): EngineException {
        val err = runCatching { Json.parseToJsonElement(text).jsonObject["error"]?.jsonObject }.getOrNull()
        val message = err?.get("message")?.jsonPrimitive?.contentOrNull?.take(300) ?: "HTTP $code"
        val details = err?.get("details")?.let { it as? JsonArray }.orEmpty().mapNotNull { it as? JsonObject }
        return when {
            code == 429 -> {
                val daily = details.flatMap { (it["violations"] as? JsonArray).orEmpty() }
                    .any { (it as? JsonObject)?.get("quotaId")?.jsonPrimitive?.contentOrNull?.contains("PerDay") == true }
                val delay = details.firstNotNullOfOrNull { it["retryDelay"]?.jsonPrimitive?.contentOrNull }?.removeSuffix("s")?.toDoubleOrNull()
                if (daily) EngineException.Unavailable("Gemini: вичерпано денну квоту моделі $model", quotaReset())
                else EngineException.RateLimited(delay?.let { (it * 1000).toLong() }, "Gemini: ліміт запитів. $message")
            }
            code == 400 && "API_KEY_INVALID" in text || code == 401 || code == 402 || code == 403 -> EngineException.Unavailable("Gemini: $message")
            code == 404 -> EngineException.Unavailable("Gemini: модель $model недоступна")
            code == 503 && flex -> EngineException.Busy("Gemini: тариф Flex зараз перевантажений")
            code == 503 -> EngineException.Transient("Сервери Gemini зараз перевантажені. Спробуйте пізніше або виберіть іншу модель.")
            code >= 500 || code == 408 -> EngineException.Transient("Gemini: $message")
            else -> EngineException.BadOutput("Gemini: $message")
        }
    }

    companion object {
        /** Денні квоти Gemini відновлюються опівночі за тихоокеанським часом; кілька хвилин додаємо про запас. */
        fun quotaReset(now: Instant = Instant.now()): Long {
            val zone = ZoneId.of("America/Los_Angeles")
            return now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).plusMinutes(5).toInstant().toEpochMilli()
        }

        private val JSON_TYPE = "application/json".toMediaType()
        val client: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(10, TimeUnit.MINUTES).writeTimeout(60, TimeUnit.SECONDS).build()
        }

        private val patient: OkHttpClient by lazy { client.newBuilder().readTimeout(20, TimeUnit.MINUTES).build() }

        /** Моделі, доступні цьому ключу. */
        suspend fun listModels(apiKey: String, baseUrl: String = "https://generativelanguage.googleapis.com"): List<ModelInfo> {
            val (code, text) = client.await(Request.Builder().url("$baseUrl/v1beta/models?pageSize=1000").header("x-goog-api-key", apiKey).build())
            if (code != 200) throw EngineException.Unavailable(if (code == 400 || code == 403 || code == 401) "Ключ Gemini не прийнято" else "Gemini: HTTP $code")
            return Json.parseToJsonElement(text).jsonObject["models"]?.jsonArray.orEmpty().map { it.jsonObject }
                .filter { m -> m["supportedGenerationMethods"]?.jsonArray.orEmpty().any { it.jsonPrimitive.content == "generateContent" } }
                .map { m -> val id = m["name"]!!.jsonPrimitive.content.removePrefix("models/"); ModelInfo(id, m["displayName"]?.jsonPrimitive?.contentOrNull ?: id, 0.0, 0.0) }
                .filter { m -> m.id.startsWith("gemini") && listOf("image", "tts", "live", "audio", "embedding", "transcribe", "robotics", "omni", "computer").none { it in m.id } }
        }
    }
}

/** [onLine] - читати успішну відповідь рядок за рядком, у міру надходження; тоді текст у результаті порожній. */
internal suspend fun OkHttpClient.await(request: Request, onLine: ((String) -> Unit)? = null): Pair<Int, String> = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(
                if (e is java.net.SocketTimeoutException) EngineException.Transient("Час очікування вичерпано", e) else EngineException.Offline("Немає зв'язку: ${e.message}", e),
            )
        }
        override fun onResponse(call: Call, response: Response) {
            val r = runCatching { response.use { r -> if (onLine == null || r.code != 200) r.code to r.body.string() else { val s = r.body.source(); while (true) { val l = s.readUtf8Line() ?: break; if (cont.isActive) onLine(l) }; 200 to "" } } }
            if (cont.isActive) r.fold({ cont.resume(it) }, { cont.resumeWithException(EngineException.Transient("З'єднання перервано", it)) })
        }
    })
}
