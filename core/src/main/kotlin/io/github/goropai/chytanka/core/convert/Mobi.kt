package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.normalizeLanguage
import io.github.goropai.chytanka.core.book.guessLanguage
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset

/** MOBI/PRC (Mobipocket 6) без DRM. З AZW3 читається частина MOBI 6 або, якщо її немає, текст KF8. */
internal object Mobi {
    fun convert(source: File, out: File) {
        val d = source.readBytes()
        fun u16(o: Int) = ((d[o].toInt() and 255) shl 8) or (d[o + 1].toInt() and 255)
        fun u32(o: Int) = (u16(o).toLong() shl 16 or u16(o + 2).toLong()).toInt()
        if (d.size < 100 || String(d, 60, 8, Charsets.ISO_8859_1) !in setOf("BOOKMOBI", "TEXtREAd")) throw IOException("Це не MOBI: ${source.name}")
        val n = u16(76)
        val off = IntArray(n + 1) { if (it < n) u32(78 + it * 8) else d.size }
        val r0 = off[0]
        val compression = u16(r0); val textRecs = u16(r0 + 8)
        if (u16(r0 + 12) != 0) throw IOException("Книга захищена DRM")
        if (compression != 1 && compression != 2) throw IOException("Стиснення HUFF/CDIC у MOBI не підтримується")
        val isMobi = String(d, r0 + 16, 4, Charsets.ISO_8859_1) == "MOBI"
        val headLen = if (isMobi) u32(r0 + 20) else 0
        val cs: Charset = if (isMobi && u32(r0 + 28) == 65001) Charsets.UTF_8 else Charset.forName("windows-1252")
        val firstImage = if (headLen >= 96) u32(r0 + 108) else -1
        val extra = if (headLen >= 228) u16(r0 + 242) else 0
        val fullName = if (isMobi) String(d, r0 + u32(r0 + 84), u32(r0 + 88), cs) else source.nameWithoutExtension
        val exth = HashMap<Int, MutableList<ByteArray>>()
        if (isMobi && u32(r0 + 128) and 0x40 != 0) {
            var p = r0 + 16 + headLen
            if (String(d, p, 4, Charsets.ISO_8859_1) == "EXTH") {
                val cnt = u32(p + 8); p += 12
                repeat(cnt) { val len = u32(p + 4); if (len >= 8) exth.getOrPut(u32(p)) { ArrayList() } += d.copyOfRange(p + 8, p + len); p += len.coerceAtLeast(8) }
            }
        }
        val text = ByteArrayOutputStream()
        for (r in 1..textRecs.coerceAtMost(n - 1)) {
            var end = off[r + 1]
            // Хвостові записи, які не належать до тексту.
            for (bit in 15 downTo 1) if (extra shr bit and 1 == 1) {
                var size = 0; var shift = 0; var p = end - 1
                while (p > off[r]) { val b = d[p].toInt() and 255; size = size or ((b and 0x7F) shl shift); shift += 7; p--; if (b and 0x80 != 0 || shift >= 28) break }
                end -= size
            }
            if (extra and 1 == 1) end -= (d[end - 1].toInt() and 3) + 1
            if (end <= off[r]) continue
            if (compression == 1) text.write(d, off[r], end - off[r]) else palmDoc(d, off[r], end, text)
        }
        val raw = text.toByteArray()
        // filepos - байтові зміщення, тому якорі вставляємо до декодування.
        val asLatin = String(raw, Charsets.ISO_8859_1)
        val targets = Regex("filepos=[\"']?0*(\\d+)").findAll(asLatin).mapNotNull { it.groupValues[1].toIntOrNull() }.filter { it in 1 until raw.size }.toSortedSet()
        val marked = ByteArrayOutputStream(raw.size + targets.size * 24)
        var last = 0
        for (t in targets) {
            // Не розриваємо тег, якщо зміщення потрапило всередину.
            var pos = t; val lt = asLatin.lastIndexOf('<', t - 1); val gt = asLatin.lastIndexOf('>', t - 1)
            if (lt > gt) pos = lt
            if (pos < last) pos = last
            marked.write(raw, last, pos - last); marked.write("<a id=\"fp$t\"></a>".toByteArray()); last = pos
        }
        marked.write(raw, last, raw.size - last)
        val html = String(marked.toByteArray(), cs)
        val meta = BookMetadata(
            title = exth[503]?.firstOrNull()?.toString(cs) ?: fullName.ifBlank { source.nameWithoutExtension },
            authors = exth[100].orEmpty().map { it.toString(cs) },
            language = exth[524]?.firstOrNull()?.toString(cs)?.let(::normalizeLanguage) ?: guessLanguage(Jsoup.parse(html.take(200_000)).text()),
            description = exth[103]?.firstOrNull()?.toString(cs)?.let { Jsoup.parse(it).text() },
        )
        EpubWriter(out.outputStream(), meta).run {
            fun record(idx: Int): ByteArray? = if (firstImage > 0 && firstImage + idx in 0 until n) d.copyOfRange(off[firstImage + idx], off[firstImage + idx + 1]) else null
            exth[201]?.firstOrNull()?.let { b -> val v = b.fold(0) { a, x -> (a shl 8) or (x.toInt() and 255) }; record(v)?.takeIf { EpubWriter.sniffImage(it) != null }?.let { chapter(null, "<p class=\"center\"><img src=\"${image("img$v", it, true)}\" alt=\"\"/></p>") } }
            val pages = html.split(Regex("(?i)<mbp:pagebreak[^>]*/?>(\\s*</mbp:pagebreak>)?")).filter { it.isNotBlank() }
            val docs = pages.map { Jsoup.parse(it) }.filter { it.body().childNodeSize() > 0 && (it.text().isNotBlank() || it.select("img").isNotEmpty()) }
            val start = if (exth[201] != null && record(0) != null) 2 else 1
            val fileOf = HashMap<String, String>()
            docs.forEachIndexed { i, doc -> doc.select("a[id^=fp]").forEach { fileOf[it.id()] = "ch%04d.xhtml".format(start + i) } }
            for (doc in docs) {
                doc.select("script,style,guide,reference").remove()
                for (img in doc.select("img")) {
                    val idx = img.attr("recindex").toIntOrNull()?.minus(1)
                    val data = idx?.let(::record)?.takeIf { EpubWriter.sniffImage(it) != null }
                    if (data == null) img.remove() else { val h = image("img$idx", data); img.clearAttributes().attr("src", h).attr("alt", "") }
                }
                for (a in doc.select("a[filepos]")) {
                    val id = "fp" + a.attr("filepos").trimStart('0'); a.clearAttributes()
                    fileOf[id]?.let { a.attr("href", "$it#$id") }
                }
                val title = doc.selectFirst("h1,h2,h3")?.text()?.take(200)
                chapter(title, doc.body().childNodes().joinToString("") { Converters.xhtml(it) }, 0, "ch%04d.xhtml".format(start + docs.indexOf(doc)))
            }
            finish()
        }
    }

    private fun palmDoc(d: ByteArray, from: Int, to: Int, out: ByteArrayOutputStream) {
        val buf = ByteArray(16384); var o = 0; var i = from
        while (i < to && o < buf.size - 80) {
            val c = d[i++].toInt() and 255
            when {
                c in 1..8 -> repeat(c) { if (i < to) buf[o++] = d[i++] }
                c < 0x80 -> buf[o++] = c.toByte()
                c >= 0xC0 -> { buf[o++] = 32; buf[o++] = (c xor 0x80).toByte() }
                i < to -> {
                    val m = (c shl 8) or (d[i++].toInt() and 255); val dist = (m shr 3) and 0x7FF; val len = (m and 7) + 3
                    if (dist in 1..o) repeat(len) { buf[o] = buf[o - dist]; o++ }
                }
            }
        }
        out.write(buf, 0, o)
    }
}
