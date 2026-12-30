package io.github.goropai.chytanka.core.translate

import io.github.goropai.chytanka.core.convert.ScanBlock
import io.github.goropai.chytanka.core.convert.ScanBox
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Safelist

/** Читання знімка сторінки мовною моделлю: текст, структура й розташування зображень. */
object PageReader {
    /** Фрагмент сторінки, який треба вирізати; у готовому блоці замінюється на ім'я файлу. */
    class Page(val blocks: List<ScanBlock>, val crops: Map<Int, ScanBox>)

    val system = """
You digitise scanned book pages. You receive the image of one page and return its content as JSON blocks in reading order (finish one column before starting the next; on a two-page spread, finish the left page first).

Transcribe exactly what is printed, in the original language and spelling. Do not translate, summarise, correct the author, or invent text you cannot read. Rejoin words hyphenated at line ends and join the lines of a paragraph, but keep real hyphens.

Block types:
- "heading": a chapter or section title. "level" is 1 for a part or chapter title, 2 for a section, 3 for a subsection. "html" is its text.
- "text": "html" is a fragment built only from p, br, b, i, u, sub, sup, ul, ol, li, blockquote, pre, table, tr, th, td (with colspan and rowspan). Use one block per paragraph, list, table, listing or quotation. Every paragraph is inside <p>. Reproduce tables as real tables and program listings in <pre> with their line breaks and indentation. Put footnotes at the end as paragraphs starting with their mark. Escape &, < and > in text.
- "image": a photo, drawing, diagram, chart, map, or a displayed formula that cannot be written with sub and sup. "box" is [top, left, bottom, right] on a 0-1000 scale and covers the whole figure tightly, with the labels inside it but without its caption. Leave "html" empty; the caption is a separate text block. Do not transcribe text that belongs to the picture.

Skip running headers, running footers, page numbers, library stamps, stains and scanning shadows. Set "continues" to true only on the first text block, when the page begins in the middle of a paragraph that started on the previous page. For a cover or a full-page illustration return a single image block. For a blank page return an empty list.
""".trim()

    val schema: JsonObject = Json.parseToJsonElement("""{"type":"object","properties":{"blocks":{"type":"array","items":{"type":"object","properties":{
"type":{"type":"string","enum":["heading","text","image"]},"level":{"type":"integer"},"html":{"type":"string"},"box":{"type":"array","items":{"type":"integer"}},"continues":{"type":"boolean"}},"required":["type","html"]}}},"required":["blocks"]}""").jsonObject

    fun request(language: String?) = "Transcribe this page." + (language?.let { " The book is mostly in ${Prompts.languages[it]?.second ?: it}." } ?: "")

    private val inline = Safelist.none().addTags("b", "i", "u", "sub", "sup", "br")
    private val body = Safelist.none().addTags("p", "br", "b", "i", "u", "sub", "sup", "ul", "ol", "li", "blockquote", "pre", "table", "tr", "th", "td", "tbody", "thead").addAttributes("td", "colspan", "rowspan").addAttributes("th", "colspan", "rowspan")
    private val block = Regex("^<(p|ul|ol|blockquote|pre|table)[ >]")

    private fun clean(html: String, allowed: Safelist): String {
        val d = Jsoup.parseBodyFragment(html); val c = org.jsoup.safety.Cleaner(allowed).clean(d)
        c.outputSettings().syntax(Document.OutputSettings.Syntax.xml).prettyPrint(false).charset(Charsets.UTF_8)
        return c.body().html().trim()
    }

    /** Розбирає відповідь моделі; [width] і [height] - розміри знімка. */
    fun parse(json: String, width: Int, height: Int): Page {
        val list = runCatching { Json.parseToJsonElement(json).jsonObject.getValue("blocks").jsonArray }.getOrElse { throw EngineException.BadOutput("Непридатна відповідь моделі") }
        val out = ArrayList<ScanBlock>(); val crops = LinkedHashMap<Int, ScanBox>()
        for (e in list) {
            val b = e as? JsonObject ?: continue; val html = b["html"]?.jsonPrimitive?.contentOrNull.orEmpty()
            when (b["type"]?.jsonPrimitive?.contentOrNull) {
                "image" -> {
                    val v = (b["box"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.doubleOrNull }?.takeIf { it.size == 4 } ?: continue
                    fun at(i: Int, size: Int) = (v[i].coerceIn(0.0, 1000.0) * size / 1000).toInt()
                    val m = width / 150; val box = ScanBox((at(1, width) - m).coerceAtLeast(0), (at(0, height) - m).coerceAtLeast(0), (at(3, width) + m).coerceAtMost(width), (at(2, height) + m).coerceAtMost(height))
                    if (box.width > width / 50 + 2 * m && box.height > height / 100 + 2 * m) { crops[out.size] = box; out += ScanBlock("image") }
                }
                "heading" -> clean(html, inline).takeIf { it.isNotBlank() }?.let { out += ScanBlock("heading", it, b["level"]?.jsonPrimitive?.intOrNull ?: 2) }
                else -> clean(html, body).takeIf { it.isNotBlank() }?.let { h -> out += ScanBlock("text", if (block.containsMatchIn(h)) h else "<p>$h</p>", open = out.isEmpty() && b["continues"]?.jsonPrimitive?.booleanOrNull == true) }
            }
        }
        return Page(out, crops)
    }

    /**
     * Орієнтовна вартість однієї сторінки, USD. Знімок і вказівки - близько 1700 токенів; відповідь - близько 1500 разом із розміткою й короткими роздумами.
     */
    fun estimateUsd(m: ModelInfo, pages: Int) = pages * (1700 * m.inputPrice + 1500 * m.outputPrice) / 1_000_000
}
