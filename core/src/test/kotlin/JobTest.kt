import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.core.translate.*
import io.github.goropai.chytanka.core.update.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import kotlin.test.*

/** Замість моделі: додає [uk] до кожного фрагмента, зберігаючи мітки. */
class FakeLlm(override val id: String = "fake", val fail: (Int) -> EngineException? = { null }, val mangle: (String) -> String = { it }) : LlmEngine {
    override val maxChars = 3000
    override val parallelism = 2
    var calls = 0
    val sizes = ArrayList<Int>()
    override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply {
        val n = synchronized(this) { calls++ }
        fail(n)?.let { throw it }
        val o = Json.parseToJsonElement(user).jsonObject
        val segs = o["segments"]?.jsonArray ?: return LlmReply("""{"style":"plain","terms":[{"source":"Chapter","target":"Розділ"}]}""", Usage(1, 1))
        synchronized(this) { sizes += segs.size }
        return LlmReply(buildJsonObject {
            putJsonArray("segments") { segs.forEach { s -> addJsonObject { put("id", s.jsonObject["id"]!!); put("text", mangle("[uk]" + (s.jsonObject["draft"] ?: s.jsonObject["text"])!!.jsonPrimitive.content)) } } }
            putJsonArray("terms") {}
        }.toString(), Usage(10, 20))
    }
}

class JobTest {
    private val dir: File = Files.createTempDirectory("job").toFile()
    private val plain = object : PlainEngine { override val id = "ml"; override suspend fun translate(text: String) = "[ml]$text" }

    @BeforeTest fun book() {
        val md = File(dir, "b.md").apply { writeText("# Title\n\nIntro **bold** and `code()` here.\n\n" + (1..12).joinToString("\n\n") { "## Chapter $it\n\n" + (1..20).joinToString("\n\n") { p -> "Paragraph number $p of the chapter with enough words." } } + "\n\n```\nval x = 1\n```\n") }
        Converters.toEpub(md, File(dir, "source.epub"))
    }
    @AfterTest fun clean() { dir.deleteRecursively() }

    private fun text() = EpubBook(File(dir, "result.epub")).use { b -> b.spine.indices.joinToString("\n") { b.chapter(it).blocks.joinToString("\n") } }

    @Test fun translatesEverythingButCode() = runBlocking {
        val job = TranslationJob(dir, TranslationOptions(source = "en"))
        var last: Progress? = null
        job.run(FakeLlm(), null) { last = it }
        assertEquals(last!!.total, last!!.done)
        val t = text()
        assertTrue("[uk]Intro bold and code() here." in t); assertTrue("\nval x = 1" in t && "[uk]val x" !in t); assertEquals(0, Regex("(?m)^Paragraph").findAll(t).count())
        EpubBook(job.result).use { b -> assertEquals("uk", b.metadata.language); assertEquals("[uk]Title", b.metadata.title); assertEquals("[uk]Chapter 1", b.toc[1].title) }
    }

    @Test fun quotaStopsWithoutSwitchingThenUserChoosesOffline() = runBlocking {
        val x = assertFailsWith<EngineException.Unavailable> { TranslationJob(dir, TranslationOptions(source = "en")).run(FakeLlm(fail = { if (it > 3) EngineException.Unavailable("quota", 42) else null }), plain) {} }
        assertEquals(42, x.resetAt)
        val stopped = TranslationJob(dir, TranslationOptions(source = "en"))
        assertEquals(0, stopped.offlineUnits); assertTrue(File(dir, "units.jsonl").readLines().isNotEmpty())
        stopped.run(null, plain) {}
        assertTrue("[ml]" in text() && "[uk]" in text())
        val again = TranslationJob(dir, TranslationOptions(source = "en", improveOffline = true)); var first: Progress? = null
        assertTrue(again.offlineUnits > 0)
        again.run(FakeLlm(), plain) { if (first == null) first = it }
        assertTrue(first!!.done < first!!.total); assertEquals(0, again.offlineUnits); assertTrue("[ml]" !in text())
    }

    @Test fun refusedFragmentsUsePhoneOrStayOriginal() = runBlocking {
        val refuse: (Int) -> EngineException? = { if (it > 3) EngineException.BadOutput("refused") else null }
        val a = File(dir, "a").apply { mkdirs() }; File(dir, "source.epub").copyTo(File(a, "source.epub"))
        val job = TranslationJob(a, TranslationOptions(source = "en")); var last: Progress? = null
        job.run(FakeLlm(fail = refuse), null) { last = it }
        assertEquals(last!!.total, last!!.done); assertTrue(job.offlineUnits > 0)
        TranslationJob(dir, TranslationOptions(source = "en")).run(FakeLlm(fail = refuse), plain) {}
        assertTrue("[ml]" in text())
    }

    @Test fun quotaResetIsNextPacificMidnight() {
        assertEquals(java.time.Instant.parse("2026-12-30T08:05:00Z").toEpochMilli(), GeminiEngine.quotaReset(java.time.Instant.parse("2026-12-29T20:00:00Z")))
        assertEquals(java.time.Instant.parse("2026-12-30T08:05:00Z").toEpochMilli(), GeminiEngine.quotaReset(java.time.Instant.parse("2026-12-30T07:59:00Z")))
    }

    @Test fun resumesWithoutRepeatingWork() = runBlocking {
        assertFailsWith<EngineException.Unavailable> { TranslationJob(dir, TranslationOptions(source = "en")).run(FakeLlm(fail = { if (it > 4) EngineException.Unavailable("x") else null }), null) {} }
        val saved = File(dir, "units.jsonl").readLines().size
        File(dir, "units.jsonl").appendText("{\"key\":\"обірв")
        assertTrue(saved > 0)
        val llm = FakeLlm(); TranslationJob(dir, TranslationOptions(source = "en")).run(llm, null) {}
        assertEquals(TranslationJob(dir, TranslationOptions()).measure().first, llm.sizes.sum() + saved + reused())
    }
    private fun reused() = File(dir, "units.jsonl").readLines().count { l -> ("nav.xhtml" in l) }

    @Test fun refusalSplitsBatch() = runBlocking {
        TranslationJob(dir, TranslationOptions(source = "en", review = true)).run(FakeLlm(fail = { if (it == 1) EngineException.BadOutput("refused") else null }), null) {}
        assertTrue("[uk][uk]Paragraph" in text()); assertEquals(0, TranslationJob(dir, TranslationOptions()).offlineUnits)
    }

    /** Розділи справді йдуть у кількох потоках, як на телефоні. */
    @Test fun parallelChaptersKeepProgressConsistent() = runBlocking(Dispatchers.Default) {
        val md = File(dir, "big.md").apply { writeText((1..60).joinToString("\n\n") { "# Chapter $it\n\n" + (1..60).joinToString("\n\n") { p -> "Paragraph number $p of the chapter $it with enough words." } }) }
        repeat(2) { n ->
            val d = File(dir, "par$n").apply { mkdirs() }; Converters.toEpub(md, File(d, "source.epub"))
            val llm = object : LlmEngine by FakeLlm() { override val parallelism = 8; override val maxChars = 100 }
            val seen = java.util.Collections.synchronizedList(ArrayList<Progress>())
            val job = TranslationJob(d, TranslationOptions(source = "en")); job.run(llm, plain) { seen += it }
            assertEquals(seen.last().total, seen.last().done)
            assertEquals(seen.map { it.done }.sorted(), seen.map { it.done }); assertEquals(seen.map { it.inputTokens }.sorted(), seen.map { it.inputTokens })
            assertEquals(job.measure().first, File(d, "units.jsonl").readLines().size)
        }
    }

    @Test fun brokenMarkersNeverLoseContent() = runBlocking {
        TranslationJob(dir, TranslationOptions(source = "en")).run(FakeLlm(mangle = { it.replace(Regex("</?[gcx]\\d+/?>"), "") }), null) {}
        assertTrue("code()" in text())
    }

    @Test fun geminiRequestAndErrors() = runBlocking {
        MockWebServer().use { s ->
            s.start(); val e = GeminiEngine("KEY", "gemini-helium", true, s.url("/").toString().trimEnd('/'))
            s.enqueue(MockResponse(body = """{"candidates":[{"content":{"parts":[{"text":"hm","thought":true},{"text":"{\"a\":1}"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":7}}"""))
            s.enqueue(MockResponse(429, body = """{"error":{"message":"slow","details":[{"violations":[{"quotaId":"GenerateRequestsPerMinutePerProject"}]},{"retryDelay":"12.5s"}]}}"""))
            s.enqueue(MockResponse(429, body = """{"error":{"message":"day","details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProject-FreeTier"}]}]}}"""))
            s.enqueue(MockResponse(400, body = """{"error":{"message":"bad","details":[{"reason":"API_KEY_INVALID"}]}}"""))
            s.enqueue(MockResponse(body = """{"candidates":[{"finishReason":"PROHIBITED_CONTENT"}]}"""))
            assertEquals("{\"a\":1}", e.complete("s", "u", Prompts.translationSchema).json)
            val r = s.takeRequest(); assertEquals("KEY", r.headers["x-goog-api-key"]); assertEquals("/v1beta/models/gemini-helium:generateContent", r.url.encodedPath)
            assertEquals(12500, assertFailsWith<EngineException.RateLimited> { e.complete("s", "u", Prompts.translationSchema) }.retryAfterMs)
            assertNotNull(assertFailsWith<EngineException.Unavailable> { e.complete("s", "u", Prompts.translationSchema) }.resetAt)
            assertFailsWith<EngineException.Unavailable> { e.complete("s", "u", Prompts.translationSchema) }
            assertFailsWith<EngineException.BadOutput> { e.complete("s", "u", Prompts.translationSchema) }
        }
    }

    @Test fun geminiSendsPageImage() = runBlocking {
        MockWebServer().use { s ->
            s.start(); s.enqueue(MockResponse(body = """{"candidates":[{"content":{"parts":[{"text":"{\"blocks\":[]}"}]},"finishReason":"STOP"}]}"""))
            GeminiEngine("KEY", "gemini-helium", true, s.url("/").toString().trimEnd('/')).look(PageReader.system, "u", byteArrayOf(1, 2, 3), PageReader.schema)
            val parts = Json.parseToJsonElement(s.takeRequest().body!!.utf8()).jsonObject["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
            assertEquals("AQID", parts[0].jsonObject["inlineData"]!!.jsonObject["data"]!!.jsonPrimitive.content); assertEquals("u", parts[1].jsonObject["text"]!!.jsonPrimitive.content)
        }
    }

    @Test fun geminiFlexAndThinking() = runBlocking {
        MockWebServer().use { s ->
            s.start(); val url = s.url("/").toString().trimEnd('/')
            s.enqueue(MockResponse(503, body = """{"error":{"message":"overloaded"}}""")); s.enqueue(MockResponse(503, body = "{}"))
            assertFailsWith<EngineException.Busy> { GeminiEngine("KEY", "gemini-helium", false, url, flex = true, thinking = "low").complete("s", "u", Prompts.translationSchema) }
            val b = Json.parseToJsonElement(s.takeRequest().body!!.utf8()).jsonObject
            assertEquals("flex", b["serviceTier"]!!.jsonPrimitive.content)
            assertEquals("LOW", b["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject["thinkingLevel"]!!.jsonPrimitive.content)
            assertFailsWith<EngineException.Transient> { GeminiEngine("KEY", "gemini-helium", false, url).complete("s", "u", Prompts.translationSchema) }
            val plainBody = Json.parseToJsonElement(s.takeRequest().body!!.utf8()).jsonObject
            assertTrue("serviceTier" !in plainBody && "thinkingConfig" !in plainBody["generationConfig"]!!.jsonObject)
        }
    }

    /** Оцінка має відтворювати виміряну вартість розділу: Helium за тарифом Flex, 35 455 символів. */
    @Test fun estimateMatchesMeasuredChapter() {
        val flex = Models.geminiPaid.first { it.id == "gemini-helium" }.let { it.copy(inputPrice = it.inputPrice / 2, outputPrice = it.outputPrice / 2) }
        for ((level, once, both) in listOf(Triple("low", .0682, .1073), Triple("medium", .1501, .3006), Triple("high", .1863, .4503))) {
            assertEquals(once, Models.estimateUsd(flex, 35_455, false, level), once * .03); assertEquals(both, Models.estimateUsd(flex, 35_455, true, level), both * .03)
        }
    }

    /** Редактор повертає лише виправлене: решта чернетки має зберегтися. */
    @Test fun reviewKeepsSegmentsItDidNotReturn() = runBlocking {
        val base = FakeLlm()
        val llm = object : LlmEngine by base {
            override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply {
                val segs = Json.parseToJsonElement(user).jsonObject["segments"]?.jsonArray
                if (segs == null || segs.none { "draft" in it.jsonObject }) return base.complete(system, user, schema)
                val fix = segs.map { it.jsonObject }.filter { "number 7 " in it["source"]!!.jsonPrimitive.content }
                return LlmReply(buildJsonObject { putJsonArray("segments") { fix.forEach { s -> addJsonObject { put("id", s["id"]!!); put("text", "[ред]" + s["draft"]!!.jsonPrimitive.content) } } }; putJsonArray("terms") {} }.toString(), Usage(1, 1))
            }
        }
        TranslationJob(dir, TranslationOptions(source = "en", review = true)).run(llm, null) {}
        val lines = text().lines().filter { "Paragraph number" in it }
        assertEquals(240, lines.size); assertEquals(12, lines.count { it.startsWith("[ред][uk]") }); assertEquals(228, lines.count { it.startsWith("[uk]") })
    }

    @Test fun claudeStreamingAndErrors() = runBlocking {
        MockWebServer().use { s ->
            s.start(); val e = ClaudeEngine("KEY", "claude-opus-5-6", s.url("/").toString().trimEnd('/'))
            fun ev(t: String, d: String) = "event: $t\ndata: $d\n\n"
            s.enqueue(MockResponse.Builder().addHeader("content-type", "text/event-stream").body(
                ev("message_start", """{"type":"message_start","message":{"id":"m","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":5,"output_tokens":1}}}""") +
                ev("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""") +
                ev("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"{\"a\":1}"}}""") +
                ev("content_block_stop", """{"type":"content_block_stop","index":0}""") +
                ev("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":9}}""") +
                ev("message_stop", """{"type":"message_stop"}""")).build())
            s.enqueue(MockResponse(401, body = """{"type":"error","error":{"type":"authentication_error","message":"bad key"}}"""))
            s.enqueue(MockResponse(400, body = """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low"}}"""))
            val r = e.complete("sys", "user", Prompts.translationSchema)
            assertEquals("{\"a\":1}", r.json); assertEquals(9, r.usage.outputTokens)
            val req = s.takeRequest(); val b = Json.parseToJsonElement(req.body!!.utf8()).jsonObject
            assertEquals("KEY", req.headers["x-api-key"]); assertEquals("default", b["fallbacks"]!!.jsonPrimitive.content)
            assertEquals("json_schema", b["output_config"]!!.jsonObject["format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("object", b["output_config"]!!.jsonObject["format"]!!.jsonObject["schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertFailsWith<EngineException.Unavailable> { e.complete("s", "u", Prompts.translationSchema) }
            assertFailsWith<EngineException.Unavailable> { e.complete("s", "u", Prompts.translationSchema) }
        }
    }

    @Test fun updates() = runBlocking {
        assertTrue(Updates.isNewer("v1.10.0", "1.9.9")); assertFalse(Updates.isNewer("1.0", "1.0.0")); assertFalse(Updates.isNewer("0.9", "1.0"))
        MockWebServer().use { s ->
            s.start(); s.enqueue(MockResponse(body = """{"tag_name":"v2.0.0","body":"n","assets":[{"name":"a.apk","browser_download_url":"http://x/a.apk","size":3,"digest":"sha256:ab"}]}"""))
            val r = Updates(OkHttpClient(), "o/r", s.url("/").toString().trimEnd('/')).latest()!!
            assertEquals("2.0.0", r.version); assertEquals("ab", r.sha256)
        }
    }
}
