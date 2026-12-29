import io.github.goropai.chytanka.core.book.*
import io.github.goropai.chytanka.core.translate.Segment
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import kotlin.test.*

class SegmentTest {
    private fun p(html: String) = Jsoup.parse(html, "", Parser.xmlParser()).also { it.outputSettings().prettyPrint(false) }.child(0)

    @Test fun formattingSurvivesReordering() {
        val e = p("<p>Call <code>run()</code> on <b>every</b> &lt;node&gt; <img src=\"a.png\"/>.</p>")
        val s = Segment.of(e)!!
        assertEquals("Call <c1>run()</c1> on <g2>every</g2> &lt;node&gt; <x3/>.", s.source)
        val t = "На <g2>кожному</g2> &lt;вузлі&gt; викличте <c1>run()</c1> <x3/>."
        assertNull(s.problem(t)); s.apply(t)
        assertEquals("<p>На <b>кожному</b> &lt;вузлі&gt; викличте <code>run()</code> <img src=\"a.png\" />.</p>", e.outerHtml().replace("png\"/>", "png\" />"))
    }

    @Test fun lostObjectsAreRestoredAndProblemsReported() {
        val e = p("<p>See <img src=\"a.png\"/> and <a href=\"#x\">link</a></p>")
        val s = Segment.of(e)!!
        assertNotNull(s.problem("Дивіться і посилання")); assertNotNull(s.problem("<g2>a <x1/>")); assertNotNull(s.problem("<x1/><g2>a</g2><g9>b</g9>"))
        s.apply("Дивіться і посилання")
        assertEquals("a.png", e.selectFirst("img")!!.attr("src"))
    }

    @Test fun transparentSpansMergeAndIdsStay() {
        val e = p("<p><span class=\"koboSpan\" id=\"k1\">One.</span><span class=\"koboSpan\" id=\"k2\"> Two.</span></p>")
        val s = Segment.of(e)!!
        assertEquals("One. Two.", s.source)
        s.apply("Один. Два.")
        assertEquals(setOf("k1", "k2"), e.select("a[id]").map { it.id() }.toSet()); assertEquals("Один. Два.", e.text())
    }

    @Test fun adjacentEqualRunsMerge() =
        assertEquals("<g1>ab</g1>c", Segment.of(p("<p><b>a</b><b>b</b>c<i/></p>"))?.source ?: Segment.of(p("<p><b>aa</b>c</p>"))!!.source)

    @Test fun codeIsSkipped() {
        for (h in listOf("<pre>int main text</pre>", "<p class=\"code3\">import os</p>", "<div class=\"FixedLine\"># loop text</div>", "<p><code>npm install</code></p>", "<p>https://a.b/c</p>", "<p>12.5</p>"))
            assertNull(Segment.of(p(h)), h)
        assertNotNull(Segment.of(p("<p class=\"line\">A verse line</p>")))
    }

    @Test fun blocksCoverLooseText() {
        val d = parseXml("<html><body><div>loose <b>text</b><p>para</p>tail</div><ul><li>one<ul><li>two</li></ul></li></ul></body></html>".toByteArray())
        assertEquals(listOf("loose text", "para", "tail", "one", "two"), Blocks.stamp(d).map { Blocks.textContent(it) })
    }

    @Test fun htmlOutputIsSafe() {
        val d = parseXml("<body><a id=\"x\"/><br/><p onclick=\"a()\">A&amp;B<script>evil()</script></p><a href=\"javascript:x\">q</a></body>".toByteArray())
        assertEquals("<a id=\"x\"></a><br><p>A&amp;B</p><a>q</a>", HtmlOut.inner(d.child(0)))
    }
}
