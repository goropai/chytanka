package io.github.goropai.chytanka.core.convert

import io.github.goropai.chytanka.core.book.BookMetadata
import io.github.goropai.chytanka.core.book.EpubWriter
import io.github.goropai.chytanka.core.book.esc
import io.github.goropai.chytanka.core.book.guessLanguage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset

/** RTF: текст, жирний/курсив, кодові сторінки шрифтів, PNG/JPEG, таблиці як рядки. */
internal object Rtf {
    private data class State(
        var bold: Boolean = false, var italic: Boolean = false, var skip: Boolean = false, var uc: Int = 1,
        var cs: Charset = Charset.forName("windows-1252"), var size: Int = 24, var pict: Boolean = false, var fontTable: Boolean = false, var outline: Int = -1,
    )

    private val destinations = setOf(
        "stylesheet", "colortbl", "info", "header", "footer", "headerl", "headerr", "headerf", "footerl", "footerr", "footerf", "footnote", "generator", "themedata",
        "datastore", "latentstyles", "colorschememapping", "listtable", "listoverridetable", "rsidtbl", "fldinst", "xmlnstbl", "object", "nonshppict", "bkmkstart", "bkmkend", "listtext", "pntext",
    )

    private fun charsetOf(n: Int): Charset = Charset.forName(when (n) {
        204 -> "windows-1251"; 238 -> "windows-1250"; 161 -> "windows-1253"; 162 -> "windows-1254"; 186 -> "windows-1257"; else -> "windows-1252"
    })

    fun convert(d: ByteArray, source: File, out: File) {
        if (d.size < 5 || String(d, 0, 5, Charsets.ISO_8859_1) != "{\\rtf") throw IOException("Це не RTF: ${source.name}")
        val images = ArrayList<ByteArray>()
        val paras = ArrayList<Triple<String, Int, Int>>() // html, розмір шрифту, рівень
        val fonts = HashMap<Int, Charset>()
        var default = Charset.forName("windows-1252")
        var st = State(); val stack = ArrayDeque<State>()
        val para = StringBuilder(); val bytes = ByteArrayOutputStream(); val hex = StringBuilder()
        var fontId = 0; var maxSize = 0; var pictBin: ByteArray? = null
        fun put(s: String) {
            if (s.isEmpty() || st.skip || st.fontTable || st.pict) return
            if (st.bold) para.append("<b>"); if (st.italic) para.append("<i>")
            para.append(esc(s))
            if (st.italic) para.append("</i>"); if (st.bold) para.append("</b>")
            if (s.isNotBlank()) maxSize = maxOf(maxSize, st.size)
        }
        fun flushBytes() { if (bytes.size() > 0) { val s = String(bytes.toByteArray(), st.cs); bytes.reset(); put(s) } }
        fun endPara() {
            flushBytes()
            val html = para.toString().replace("</i><i>", "").replace("</b><b>", "")
            if (html.isNotBlank()) paras += Triple(html, maxSize, st.outline)
            para.clear(); maxSize = 0
        }
        var i = 0
        while (i < d.size) {
            val c = d[i].toInt().toChar()
            when {
                c == '{' -> { flushBytes(); stack.addLast(st.copy()); i++ }
                c == '}' -> {
                    flushBytes()
                    if (st.pict && stack.lastOrNull()?.pict == false) {
                        val data = pictBin ?: hexBytes(hex)
                        if (!st.skip && EpubWriter.sniffImage(data) != null) { para.append("<img src=\"\u0001${images.size}\u0002\" alt=\"\"/>"); images += data }
                        hex.clear(); pictBin = null
                    }
                    st = stack.removeLastOrNull() ?: st; i++
                }
                c == '\\' && i + 1 < d.size -> {
                    val n = d[i + 1].toInt().toChar()
                    if (n == '\'') {
                        val v = if (i + 3 < d.size) String(d, i + 2, 2, Charsets.ISO_8859_1).toIntOrNull(16) else null
                        if (v != null) bytes.write(v); i += 4
                    } else if (!n.isLetter()) {
                        flushBytes()
                        when (n) { '~' -> put("\u00A0"); '_' -> put("\u2011"); '*' -> st.skip = true; '\\', '{', '}' -> put(n.toString()); '\n', '\r' -> endPara() }
                        i += 2
                        // {\*\shppict {\pict ...}} містить потрібне зображення
                        if (n == '*' && i + 9 < d.size && String(d, i, 9, Charsets.ISO_8859_1) == "\\shppict{") { st.skip = false }
                        else if (n == '*' && i + 8 < d.size && String(d, i, 8, Charsets.ISO_8859_1) == "\\shppict") st.skip = false
                    } else {
                        flushBytes()
                        var j = i + 1
                        while (j < d.size && d[j].toInt().toChar() in 'a'..'z' || j < d.size && d[j].toInt().toChar() in 'A'..'Z') j++
                        val word = String(d, i + 1, j - i - 1, Charsets.ISO_8859_1)
                        val ns = j
                        if (j < d.size && d[j] == '-'.code.toByte()) j++
                        while (j < d.size && d[j].toInt().toChar() in '0'..'9') j++
                        val num = String(d, ns, j - ns, Charsets.ISO_8859_1).toIntOrNull()
                        if (j < d.size && d[j] == ' '.code.toByte()) j++
                        i = j
                        when (word) {
                            "par", "sect", "page", "row" -> endPara()
                            "line" -> if (!st.skip) para.append("<br/>")
                            "tab", "cell" -> put(" ")
                            "b" -> st.bold = num != 0
                            "i" -> st.italic = num != 0
                            "plain" -> { st.bold = false; st.italic = false; st.size = 24 }
                            "pard" -> st.outline = -1
                            "outlinelevel" -> st.outline = num ?: -1
                            "fs" -> st.size = num ?: 24
                            "f" -> { fontId = num ?: 0; if (!st.fontTable) st.cs = fonts[fontId] ?: default }
                            "fcharset" -> if (st.fontTable) fonts[fontId] = charsetOf(num ?: 0)
                            "ansicpg" -> runCatching { Charset.forName("windows-$num") }.getOrNull()?.let { default = it; st.cs = it }
                            "fonttbl" -> st.fontTable = true
                            "pict" -> { st.pict = true; hex.clear() }
                            "bin" -> { val len = (num ?: 0).coerceIn(0, d.size - i); if (st.pict) pictBin = d.copyOfRange(i, i + len); i += len }
                            "uc" -> st.uc = num ?: 1
                            "u" -> {
                                put(((num ?: 63) and 0xFFFF).toChar().toString())
                                var left = st.uc
                                while (left > 0 && i < d.size) {
                                    val x = d[i].toInt().toChar()
                                    if (x == '{' || x == '}') break
                                    if (x == '\\') { if (i + 1 < d.size && d[i + 1] == '\''.code.toByte()) i += 4 else break } else i++
                                    left--
                                }
                            }
                            "emdash" -> put("—"); "endash" -> put("–"); "lquote" -> put("‘"); "rquote" -> put("’")
                            "ldblquote" -> put("“"); "rdblquote" -> put("”"); "bullet" -> put("•")
                            in destinations -> st.skip = true
                        }
                    }
                }
                c == '\r' || c == '\n' -> i++
                else -> { if (st.pict) { if (!c.isWhitespace()) hex.append(c) } else bytes.write(d[i].toInt()); i++ }
            }
        }
        endPara()
        val body = paras.groupingBy { it.second }.eachCount().maxByOrNull { it.value }?.key ?: 24
        EpubWriter(out.outputStream(), BookMetadata(source.nameWithoutExtension, language = guessLanguage(paras.take(400).joinToString(" ") { it.first }))).run {
            val hrefs = images.mapIndexed { n, b -> image("img$n", b) }
            val blocks = paras.map { (html, size, level) ->
                val short = html.replace(Regex("<[^>]+>"), "").length in 1..150
                val tag = when { level in 0..5 -> "h${level + 1}"; short && size >= body + 10 -> "h1"; short && size >= body + 4 -> "h2"; else -> "p" }
                tag to html.replace(Regex("\u0001(\\d+)\u0002")) { hrefs[it.groupValues[1].toInt()] }
            }
            Converters.run { sections(blocks) }
            finish()
        }
    }

    private fun hexBytes(s: CharSequence) = ByteArray(s.length / 2) {
        ((Character.digit(s[it * 2], 16).coerceAtLeast(0) shl 4) or Character.digit(s[it * 2 + 1], 16).coerceAtLeast(0)).toByte()
    }
}
