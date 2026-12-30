import io.github.goropai.chytanka.core.book.CoverFinder
import kotlinx.coroutines.runBlocking
import mockwebserver3.*
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.test.*

class CoverFinderTest {
    private fun run(apple: List<MockResponse>, library: List<MockResponse>, check: suspend (CoverFinder, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { a -> MockWebServer().use { l -> a.start(); l.start(); apple.forEach(a::enqueue); library.forEach(l::enqueue)
            val u = { s: MockWebServer -> s.url("/").toString().trimEnd('/') }
            check(CoverFinder(OkHttpClient(), u(a), u(l), "http://img"), a) } }
    }
    private val shelf = """{"results":[{"trackName":"Ідіот","artistName":"Ф. Достоєвський","artworkUrl100":"http://x/1/100x100bb.jpg"},{"trackName":"Тигролови","artistName":"Іван БАГРЯНИЙ","artworkUrl100":"http://x/2/100x100bb.jpg"},{"trackName":"Без картинки"}]}"""

    @Test fun mergesCataloguesAndDropsOtherBooks() = run(listOf(MockResponse(body = shelf)), listOf(MockResponse(body = """{"docs":[{"title":"Тигролови","author_name":["Хтось"],"cover_i":7},{"title":"Тигролови"}]}"""))) { f, a ->
        val r = f.find("Тигролови: роман", "Іван Багряний, Інший Автор")
        assertEquals(listOf("http://x/2/300x300bb.jpg", "http://img/b/id/7-M.jpg?default=false"), r.map { it.thumb }); assertEquals("http://x/2/1000x1000bb.jpg", r[0].image)
        assertEquals("Тигролови Іван Багряний", a.takeRequest().url.queryParameter("term"))
    }
    @Test fun oneCatalogueIsEnoughAndAuthorIsDroppedWhenNothingFound() = run(listOf(MockResponse(body = """{"results":[]}"""), MockResponse(body = shelf)), listOf(MockResponse(500), MockResponse(500))) { f, a ->
        assertEquals(1, f.find("Тигролови", "I. Bahrianyi").size); a.takeRequest(); assertEquals("Тигролови", a.takeRequest().url.queryParameter("term"))
    }
    @Test fun bothDownIsAnError() = run(listOf(MockResponse(500)), listOf(MockResponse(503))) { f, _ -> assertFailsWith<IOException> { f.find("Книга", "") } }
}
