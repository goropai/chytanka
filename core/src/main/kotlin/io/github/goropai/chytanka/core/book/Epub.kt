package io.github.goropai.chytanka.core.book

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

data class BookMetadata(
    val title: String,
    val authors: List<String> = emptyList(),
    val language: String? = null,
    val series: String? = null,
    val seriesIndex: String? = null,
    val description: String? = null,
)

data class ManifestItem(val id: String, val path: String, val mediaType: String, val properties: Set<String>)

/** Пункт змісту. [spineIndex] = -1, якщо посилання веде за межі книги. */
data class TocItem(val title: String, val path: String, val fragment: String?, val depth: Int, val spineIndex: Int)

/** Книга-архів. Замість технічного повідомлення бібліотеки пояснює, що сталося. */
fun openZip(file: File): ZipFile = try { ZipFile(file) } catch (e: IOException) {
    throw IOException(if (!file.exists()) "Файл не знайдено: ${file.path}" else "Файл «${file.name}» пошкоджений або завантажений не повністю. Спробуйте завантажити його ще раз.", e)
}

/** Читання EPUB 2/3. Єдина модель книги для читалки, озвучення, пошуку й перекладу. */
class EpubBook(val file: File) : Closeable {
    private val zip = openZip(file)
    private val names: Map<String, String> = zip.entries().asSequence().filter { !it.isDirectory }
        .associate { it.name.lowercase() to it.name }

    val opfPath: String
    val metadata: BookMetadata
    val manifest: List<ManifestItem>
    val spine: List<ManifestItem>
    val coverPath: String?
    val navPath: String?
    val ncxPath: String?
    val toc: List<TocItem>

    init {
        try {
            opfPath = locateOpf()
            val opf = xml(opfPath)
            manifest = opf.byLocal("item").mapNotNull { e ->
                val href = e.attr("href").ifBlank { return@mapNotNull null }
                ManifestItem(
                    e.attr("id"), realPath(resolve(opfPath, href).first), e.attr("media-type"),
                    e.attr("properties").split(' ').filter { it.isNotBlank() }.toSet(),
                )
            }
            val byId = manifest.associateBy { it.id }
            val fromSpine = opf.byLocal("itemref").mapNotNull { byId[it.attr("idref")] }.filter { exists(it.path) }
            spine = fromSpine.ifEmpty { manifest.filter { it.isHtml() && exists(it.path) } }
            if (spine.isEmpty()) throw IOException("EPUB без тексту: ${file.name}")
            metadata = readMetadata(opf)
            navPath = manifest.firstOrNull { "nav" in it.properties }?.path?.takeIf(::exists)
            val ncxId = opf.byLocal("spine").firstOrNull()?.attr("toc")
            ncxPath = (byId[ncxId] ?: manifest.firstOrNull { it.mediaType == NCX_TYPE })?.path?.takeIf(::exists)
            coverPath = findCover(opf, byId)
            toc = readToc()
        } catch (e: Exception) {
            zip.close()
            throw if (e is IOException) e else IOException("Пошкоджений EPUB: ${file.name}", e)
        }
    }

    fun exists(path: String) = path.lowercase() in names
    fun entryNames(): Collection<String> = names.values
    private fun realPath(path: String) = names[path.lowercase()] ?: path

    fun bytes(path: String): ByteArray? =
        names[path.lowercase()]?.let { n -> zip.getInputStream(zip.getEntry(n)).use { it.readBytes() } }

    fun size(path: String): Long = names[path.lowercase()]?.let { zip.getEntry(it).size } ?: 0

    fun mediaType(path: String): String =
        manifest.firstOrNull { it.path.equals(path, true) }?.mediaType?.takeIf { it.isNotBlank() } ?: guessMediaType(path)

    fun xml(path: String): Document {
        val data = bytes(path) ?: throw IOException("Немає файлу $path у ${file.name}")
        return parseXml(data)
    }

    fun spineIndexOf(path: String) = spine.indexOfFirst { it.path.equals(path, true) }

    /** Перетворює посилання всередині [from] на (шлях у архіві, фрагмент). */
    fun link(from: String, href: String): Pair<String, String?> = resolve(from, href).let { realPath(it.first) to it.second }

    private fun locateOpf(): String {
        val container = bytes("META-INF/container.xml")
        val declared = container?.let { parseXml(it).byLocal("rootfile").firstOrNull()?.attr("full-path") }
        return declared?.takeIf(::exists)?.let(::realPath)
            ?: names.values.firstOrNull { it.endsWith(".opf", true) }
            ?: throw IOException("Це не EPUB: ${file.name}")
    }

    private fun readMetadata(opf: Document): BookMetadata {
        fun dc(name: String) = opf.byLocal(name).map { it.text().trim() }.filter { it.isNotEmpty() }
        fun meta(name: String) = opf.byLocal("meta")
            .firstOrNull { it.attr("name") == name || it.attr("property") == name }
            ?.let { m -> m.attr("content").ifBlank { m.text() } }?.takeIf { it.isNotBlank() }
        return BookMetadata(
            title = dc("title").firstOrNull() ?: file.nameWithoutExtension,
            authors = dc("creator"),
            language = dc("language").firstOrNull()?.let(::normalizeLanguage),
            series = meta("calibre:series") ?: meta("belongs-to-collection"),
            seriesIndex = meta("calibre:series_index") ?: meta("group-position"),
            description = dc("description").firstOrNull()?.let { Jsoup.parse(it).text() },
        )
    }

    private fun findCover(opf: Document, byId: Map<String, ManifestItem>): String? {
        val declared = manifest.firstOrNull { "cover-image" in it.properties }
            ?: opf.byLocal("meta").firstOrNull { it.attr("name") == "cover" }?.let { byId[it.attr("content")] }
        declared?.takeIf { it.mediaType.startsWith("image/") && exists(it.path) }?.let { return it.path }
        val first = runCatching { xml(spine.first().path) }.getOrNull()
        val img = first?.byLocal("img")?.firstOrNull()?.attr("src")
            ?: first?.byLocal("image")?.firstOrNull()?.let { it.attr("xlink:href").ifBlank { it.attr("href") } }
        if (!img.isNullOrBlank()) link(spine.first().path, img).first.takeIf(::exists)?.let { return it }
        return manifest.firstOrNull { it.mediaType.startsWith("image/") && "cover" in it.path.lowercase() }?.path?.takeIf(::exists)
    }

    private fun readToc(): List<TocItem> {
        val fromNav = navPath?.let { p -> runCatching { readNav(p) }.getOrNull() }.orEmpty()
        if (fromNav.isNotEmpty()) return fromNav
        return ncxPath?.let { p -> runCatching { readNcx(p) }.getOrNull() }.orEmpty()
    }

    private fun item(from: String, title: String, href: String, depth: Int): TocItem {
        val (path, frag) = link(from, href)
        return TocItem(title.ifBlank { path.substringAfterLast('/') }, path, frag, depth, spineIndexOf(path))
    }

    private fun readNav(path: String): List<TocItem> {
        val navs = xml(path).byLocal("nav")
        val nav = navs.firstOrNull { it.attr("epub:type").contains("toc") } ?: navs.firstOrNull() ?: return emptyList()
        val out = ArrayList<TocItem>()
        fun walk(list: Element, depth: Int) {
            for (li in list.children().filter { it.local() == "li" }) {
                val label = li.children().firstOrNull { it.local() == "a" || it.local() == "span" }
                if (label != null && label.attr("href").isNotBlank()) out += item(path, label.text(), label.attr("href"), depth)
                li.children().filter { it.local() == "ol" || it.local() == "ul" }.forEach { walk(it, depth + 1) }
            }
        }
        nav.children().filter { it.local() == "ol" || it.local() == "ul" }.forEach { walk(it, 0) }
        return out
    }

    private fun readNcx(path: String): List<TocItem> {
        val out = ArrayList<TocItem>()
        fun walk(parent: Element, depth: Int) {
            for (p in parent.children().filter { it.local() == "navpoint" }) {
                val label = p.children().firstOrNull { it.local() == "navlabel" }?.text().orEmpty()
                val src = p.children().firstOrNull { it.local() == "content" }?.attr("src").orEmpty()
                if (src.isNotBlank()) out += item(path, label, src, depth)
                walk(p, depth + 1)
            }
        }
        xml(path).byLocal("navmap").firstOrNull()?.let { walk(it, 0) }
        return out
    }

    override fun close() = zip.close()

    companion object {
        const val NCX_TYPE = "application/x-dtbncx+xml"
    }
}

fun ManifestItem.isHtml() = mediaType == "application/xhtml+xml" || mediaType == "text/html"

fun parseXml(data: ByteArray): Document =
    Jsoup.parse(data.inputStream(), null, "", Parser.xmlParser()).also { it.outputSettings().prettyPrint(false) }

fun Element.local() = tagName().substringAfterLast(':').lowercase()
fun Element.byLocal(name: String): List<Element> = getAllElements().filter { it.local() == name }

fun resolve(from: String, href: String): Pair<String, String?> {
    val frag = href.substringAfter('#', "").ifEmpty { null }?.let(::percentDecode)
    val raw = percentDecode(href.substringBefore('#').substringBefore('?'))
    if (raw.isEmpty()) return from to frag
    val parts = ArrayDeque<String>()
    if (!raw.startsWith("/")) from.substringBeforeLast('/', "").split('/').filterTo(parts) { it.isNotEmpty() }
    for (p in raw.split('/')) when (p) {
        "", "." -> Unit
        ".." -> parts.removeLastOrNull()
        else -> parts.addLast(p)
    }
    return parts.joinToString("/") to frag
}

/** Декодує %XX, не чіпаючи «+» і некоректні послідовності. */
fun percentDecode(s: String): String {
    if ('%' !in s) return s
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < s.length) {
        val hex = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
        if (hex != null) { out.write(hex); i += 3 } else {
            val cp = s.codePointAt(i)
            out.write(String(Character.toChars(cp)).toByteArray()); i += Character.charCount(cp)
        }
    }
    return out.toString("UTF-8")
}

fun guessMediaType(path: String) = when (path.substringAfterLast('.', "").lowercase()) {
    "xhtml", "html", "htm", "xml" -> "application/xhtml+xml"
    "css" -> "text/css"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "svg" -> "image/svg+xml"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ncx" -> EpubBook.NCX_TYPE
    else -> "application/octet-stream"
}

private val languageNames = mapOf(
    "eng" to "en", "english" to "en", "rus" to "ru", "русский" to "ru", "російська" to "ru",
    "ukr" to "uk", "українська" to "uk", "ua" to "uk", "deu" to "de", "ger" to "de", "fra" to "fr", "fre" to "fr",
    "pol" to "pl", "spa" to "es", "ita" to "it",
)

/** «en-US», «eng», «Русский» → двобуквений код. */
fun normalizeLanguage(raw: String): String? {
    val s = raw.trim().lowercase()
    languageNames[s]?.let { return it }
    return s.substringBefore('-').substringBefore('_').let { languageNames[it] ?: it }.takeIf { it.length in 2..3 && it != "und" }
}

/** Мова за алфавітом, якщо метадані порожні. */
fun guessLanguage(text: String): String? {
    val sample = text.take(20_000)
    val letters = sample.count { it.isLetter() }
    if (letters < 40) return null
    val cyr = sample.count { it in '\u0400'..'\u04FF' }
    if (cyr * 2 < letters) {
        val words = sample.lowercase().split(Regex("[^\\p{L}]+"))
        val en = words.count { it in setOf("the", "and", "of", "to", "is", "in", "that") }
        return if (en * 20 > words.size) "en" else null
    }
    val uk = sample.lowercase().count { it in "іїєґ" }
    val ru = sample.lowercase().count { it in "ыэъё" }
    return if (uk > ru) "uk" else "ru"
}
