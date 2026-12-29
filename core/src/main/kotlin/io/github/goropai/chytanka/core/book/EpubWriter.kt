package io.github.goropai.chytanka.core.book

import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

fun esc(s: String) = buildString(s.length + 16) {
    for (c in s) when {
        c == '&' -> append("&amp;")
        c == '<' -> append("&lt;")
        c == '>' -> append("&gt;")
        c == '"' -> append("&quot;")
        c < ' ' && c != '\n' && c != '\t' && c != '\r' -> Unit
        else -> append(c)
    }
}

/** Новий EPUB 3 із розділів; у нього конвертуються всі інші текстові формати. */
class EpubWriter(out: OutputStream, private val meta: BookMetadata) {
    private class Entry(val id: String, val href: String, val type: String, val props: String = "")
    private class Nav(val title: String, val href: String, val depth: Int)

    private val zip = ZipOutputStream(out.buffered())
    private val entries = ArrayList<Entry>()
    private val spine = ArrayList<String>()
    private val nav = ArrayList<Nav>()
    private val images = HashSet<String>()
    private var coverHref: String? = null

    init {
        stored(zip, "mimetype", "application/epub+zip".toByteArray())
        put("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
        put("OEBPS/style.css", CSS.toByteArray())
        entries += Entry("css", "style.css", "text/css")
    }

    private fun put(name: String, data: ByteArray) {
        zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
    }

    /** Повертає відносне посилання для src. */
    fun image(name: String, data: ByteArray, cover: Boolean = false): String {
        val href = "images/" + name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (images.add(href)) {
            put("OEBPS/$href", data)
            entries += Entry("img${entries.size}", href, sniffImage(data) ?: guessMediaType(name), if (cover && coverHref == null) "cover-image" else "")
            if (cover && coverHref == null) coverHref = href
        }
        return href
    }

    /** [body] - коректний XHTML. Повертає ім'я файлу розділу. */
    fun chapter(title: String?, body: String, depth: Int = 0, name: String = "ch%04d.xhtml".format(spine.size + 1)): String {
        put("OEBPS/$name", page(title ?: meta.title, body).toByteArray())
        val id = "c${spine.size + 1}"
        entries += Entry(id, name, "application/xhtml+xml")
        spine += id
        if (!title.isNullOrBlank()) nav += Nav(title, name, depth)
        return name
    }

    fun navPoint(title: String, href: String, depth: Int) { nav += Nav(title, href, depth) }

    private fun page(title: String, body: String) =
        """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>${esc(title)}</title><link rel="stylesheet" type="text/css" href="style.css"/></head><body>$body</body></html>"""

    fun finish() {
        if (spine.isEmpty()) chapter(meta.title, "<p>(порожній документ)</p>")
        if (nav.isEmpty()) nav += Nav(meta.title, "ch0001.xhtml".takeIf { n -> entries.any { it.href == n } } ?: entries.first { it.id == "c1" }.href, 0)
        put("OEBPS/nav.xhtml", page("Зміст", """<nav epub:type="toc">${navList()}</nav>""").toByteArray())
        entries += Entry("nav", "nav.xhtml", "application/xhtml+xml", "nav")
        val opf = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""")
            append("""<dc:identifier id="uid">urn:uuid:${UUID.nameUUIDFromBytes((meta.title + meta.authors).toByteArray())}</dc:identifier>""")
            append("<dc:title>${esc(meta.title)}</dc:title><dc:language>${esc(meta.language ?: "und")}</dc:language>")
            meta.authors.forEach { append("<dc:creator>${esc(it)}</dc:creator>") }
            meta.description?.let { append("<dc:description>${esc(it)}</dc:description>") }
            meta.series?.let { append("""<meta name="calibre:series" content="${esc(it)}"/>""") }
            meta.seriesIndex?.let { append("""<meta name="calibre:series_index" content="${esc(it)}"/>""") }
            append("""<meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata><manifest>""")
            for (e in entries) append("""<item id="${e.id}" href="${e.href}" media-type="${e.type}"${if (e.props.isEmpty()) "" else " properties=\"${e.props}\""}/>""")
            append("</manifest><spine>")
            spine.forEach { append("""<itemref idref="$it"/>""") }
            append("</spine></package>")
        }
        put("OEBPS/content.opf", opf.toByteArray())
        zip.close()
    }

    private fun navList() = buildString {
        var depth = -1
        for (n in nav) {
            val d = n.depth.coerceIn(0, depth + 1)
            if (d > depth) append("<ol>") else {
                append("</li>"); repeat(depth - d) { append("</ol></li>") }
            }
            depth = d
            append("""<li><a href="${esc(n.href)}">${esc(n.title)}</a>""")
        }
        repeat(depth + 1) { append("</li></ol>") }
    }

    companion object {
        const val CSS = """body{line-height:1.4}h1,h2,h3,h4{line-height:1.2}img{max-width:100%}pre,.code{font-family:monospace;white-space:pre-wrap;font-size:.85em}
table{border-collapse:collapse}td,th{border:1px solid #888;padding:.3em}.epigraph{margin-left:30%;font-style:italic}.verse{margin-left:2em}.author{text-align:right}.center{text-align:center}"""

        fun sniffImage(d: ByteArray): String? = when {
            d.size < 12 -> null
            d[0] == 0xFF.toByte() && d[1] == 0xD8.toByte() -> "image/jpeg"
            d[0] == 0x89.toByte() && d[1] == 'P'.code.toByte() -> "image/png"
            d[0] == 'G'.code.toByte() && d[1] == 'I'.code.toByte() && d[2] == 'F'.code.toByte() -> "image/gif"
            d[0] == 'B'.code.toByte() && d[1] == 'M'.code.toByte() -> "image/bmp"
            d[8] == 'W'.code.toByte() && d[9] == 'E'.code.toByte() -> "image/webp"
            else -> null
        }

        private fun stored(zip: ZipOutputStream, name: String, data: ByteArray) {
            zip.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED; size = data.size.toLong(); compressedSize = size
                crc = CRC32().apply { update(data) }.value
            })
            zip.write(data); zip.closeEntry()
        }

        /** Копія EPUB із заміненими файлами; решта (зображення, шрифти, CSS) переноситься байт у байт. */
        fun rewrite(source: File, target: File, replace: Map<String, ByteArray>) {
            val tmp = File(target.path + ".part")
            ZipFile(source).use { src ->
                ZipOutputStream(tmp.outputStream().buffered()).use { out ->
                    out.setLevel(Deflater.DEFAULT_COMPRESSION)
                    stored(out, "mimetype", "application/epub+zip".toByteArray())
                    val seen = hashSetOf("mimetype")
                    for (e in src.entries()) {
                        if (e.isDirectory || !seen.add(e.name)) continue
                        out.putNextEntry(ZipEntry(e.name))
                        val new = replace[e.name]
                        if (new != null) out.write(new) else src.getInputStream(e).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException("Не вдалося записати ${target.path}")
        }
    }
}
