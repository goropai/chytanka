package io.github.goropai.chytanka.core.book

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Знайдена обкладинка: [thumb] для списку, [image] для збереження. */
data class CoverHit(val title: String, val author: String, val thumb: String, val image: String, val source: String)

/** Шукає обкладинки у відкритих каталогах, яким не потрібен ключ. Надсилає лише назву й першого автора. */
class CoverFinder(http: OkHttpClient, private val apple: String = "https://itunes.apple.com", private val library: String = "https://openlibrary.org", private val images: String = "https://covers.openlibrary.org") {
    private val http = http.newBuilder().callTimeout(25, TimeUnit.SECONDS).build()

    suspend fun find(title: String, author: String): List<CoverHit> {
        val name = title.substringBefore(": ").trim(); val by = author.substringBefore(',').trim()
        return search(name, by).ifEmpty { if (by.isEmpty()) emptyList() else search(name, "") }
    }

    private suspend fun search(name: String, by: String): List<CoverHit> = coroutineScope {
        val q = "$name $by".trim()
        val all = listOf(async { attempt { apple(q) } }, async { attempt { library(q) } }).awaitAll()
        if (all.all { it.isFailure }) throw IOException("Каталоги обкладинок недоступні. Перевірте з'єднання з інтернетом.", all[0].exceptionOrNull())
        val want = words(name)
        // Каталоги додають і схоже за темою: лишаємо видання, у назві яких є принаймні половина слів.
        all.flatMap { it.getOrDefault(emptyList()) }.distinctBy { it.thumb }
            .map { h -> h to words(h.title).let { w -> want.count { it in w }.toFloat() / maxOf(1, want.size) } }.filter { it.second >= .5f }
            .sortedByDescending { (h, s) -> s + if (by.isNotEmpty() && words(by).any { it in words(h.author) }) .4f else 0f }.map { it.first }.take(30)
    }

    private suspend fun <T> attempt(f: suspend () -> T): Result<T> = try { Result.success(f()) } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); Result.failure(e) } catch (e: Exception) { Result.failure(e) }

    private suspend fun apple(q: String): List<CoverHit> {
        val url = "$apple/search".toHttpUrl().newBuilder().addQueryParameter("term", q).addQueryParameter("media", "ebook").addQueryParameter("country", "us").addQueryParameter("limit", "25").build()
        return json(url.toString())["results"]?.jsonArray.orEmpty().mapNotNull { r -> val o = r.jsonObject
            val art = o.text("artworkUrl100") ?: return@mapNotNull null
            CoverHit(o.text("trackName").orEmpty(), o.text("artistName").orEmpty(), art.replace("100x100", "300x300"), art.replace("100x100", "1000x1000"), "Apple Books") }
    }

    private suspend fun library(q: String): List<CoverHit> {
        val url = "$library/search.json".toHttpUrl().newBuilder().addQueryParameter("q", q).addQueryParameter("fields", "title,author_name,cover_i").addQueryParameter("limit", "25").build()
        return json(url.toString())["docs"]?.jsonArray.orEmpty().mapNotNull { r -> val o = r.jsonObject
            val id = o["cover_i"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
            CoverHit(o.text("title").orEmpty(), (o["author_name"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty(), "$images/b/id/$id-M.jpg?default=false", "$images/b/id/$id-L.jpg?default=false", "Open Library") }
    }

    private suspend fun json(url: String) = Json.parseToJsonElement(bytes(url).decodeToString()).jsonObject
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\d]+")).filter { it.isNotEmpty() }.toSet()

    suspend fun bytes(url: String): ByteArray = runInterruptible(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Сервер відповів: HTTP ${r.code}")
            val src = r.body.source(); if (src.request(MAX + 1)) throw IOException("Зображення завелике"); src.readByteArray()
        }
    }

    private companion object { const val MAX = 12_000_000L }
}
