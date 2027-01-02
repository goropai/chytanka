import io.github.goropai.chytanka.core.chat.*
import io.github.goropai.chytanka.core.translate.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class DigestTest {
    private val book = BookRef(1, "Маяк", "", "uk")
    private fun text(n: Int) = List(n) { Found(1, "Маяк", it / 2, it % 2, 0, "Розділ ${it / 2 + 1}", "уривок${it + 1} ".repeat(10)) }
    private class Fake(val reply: (String, String) -> String) : LlmEngine {
        override val id = "fake"; override val maxChars = 1000; override val parallelism = 1; val seen = ArrayList<Pair<String, String>>()
        override suspend fun complete(system: String, user: String, schema: JsonObject): LlmReply { seen += system to user; return LlmReply(buildJsonObject { put("answer", reply(system, user)) }.toString(), Usage(10, 2)) }
    }

    @Test fun shortTextIsReadAtOnce() = runBlocking {
        val f = Fake { _, _ -> "Про доглядача [[3]], і ще [[99]]." }; val a = Digest(f, TalkOptions()).run(Digest.Kind.BOOK, book, "", text(4), "Ukrainian")
        assertEquals(1, f.seen.size); assertEquals("Про доглядача ⟦1⟧, і ще .", a.text); assertEquals("Розділ 2", a.sources.single().section)
        assertTrue("[4] уривок4" in f.seen[0].second); assertTrue("Ukrainian" in f.seen[0].first)
    }

    /** Кожен уривок має потрапити рівно в одну частину, а номери - лишитися наскрізними. */
    @Test fun longTextGoesInParts() = runBlocking {
        val f = Fake { s, u -> if ("take notes" in s) "нотатки [[${Regex("\\[(\\d+)]").find(u)!!.groupValues[1]}]]" else "Підсумок [[7]]" }; val steps = ArrayList<String>()
        val a = Digest(f, TalkOptions(), 300).run(Digest.Kind.BOOK, book, "", text(9), "Ukrainian", { i, n -> steps += "$i/$n" })
        assertEquals(listOf("1/3", "2/3", "3/3", "0/3"), steps); assertEquals(4, f.seen.size); assertEquals(7, a.sources.single().let { it.chapter * 2 + it.block + 1 }); assertEquals(40, a.usage.inputTokens)
        for (i in 1..9) assertEquals(1, f.seen.take(3).count { "[$i] " in it.second })
        assertTrue("нотатки [[1]]" in f.seen[3].second)
    }

    @Test fun recapForbidsSpoilers() = runBlocking { val f = Fake { _, _ -> "Так [[1]]" }; Digest(f, TalkOptions()).run(Digest.Kind.RECAP, book, "", text(1), "Ukrainian"); assertTrue("never reveal" in f.seen[0].first) }

    @Test fun sectionFollowsContents() {
        val file = java.io.File.createTempFile("digest", ".epub"); java.util.zip.ZipOutputStream(file.outputStream()).use { z ->
            fun put(n: String, t: String) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() }
            put("META-INF/container.xml", """<container><rootfiles><rootfile full-path="c.opf"/></rootfiles></container>""")
            put("c.opf", """<package version="3.0"><metadata/><manifest><item id="n" href="n.xhtml" properties="nav" media-type="application/xhtml+xml"/><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/><item id="b" href="b.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
            put("n.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="a.xhtml">Один</a><ol><li><a href="a.xhtml#s2">Підрозділ</a></li></ol></li><li><a href="b.xhtml">Два</a></li></ol></nav></body></html>""")
            put("a.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Один</h1><p>перший</p><section id="s2"><h2>Підрозділ</h2><p>другий</p></section></body></html>""")
            put("b.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Два</h1><p>третій</p></body></html>""")
        }
        io.github.goropai.chytanka.core.book.EpubBook(file).use { b ->
            val t = listOf(0 to 0, 0 to 1, 0 to 2, 0 to 3, 1 to 0, 1 to 1).map { (c, k) -> Found(1, "", c, k, 0, "", "$c$k") }
            assertEquals(listOf("Один", "Підрозділ", "Два"), b.toc.map { it.title }); assertEquals(2, Digest.block(b, 0, "s2"))
            assertEquals(listOf("00", "01", "02", "03"), Digest.section(b, 0, t).map { it.text }); assertEquals(listOf("02", "03"), Digest.section(b, 1, t).map { it.text }); assertEquals(listOf("10", "11"), Digest.section(b, 2, t).map { it.text })
        }
        file.delete()
    }
}
