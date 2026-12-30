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
    /** Зміст із файлу або, якщо він порожній чи коротший, зі сторінки змісту самої книги; коли немає й неї - із заголовків. */
    val toc: List<TocItem> by lazy {
        val own = runCatching(::readToc).getOrDefault(emptyList()); val page = printed.flatMap { it.second }
        if (page.size > own.size * 2) page.distinctBy { Triple(it.title, it.path, it.fragment) } else own.ifEmpty { runCatching(::fromHeadings).getOrDefault(emptyList()) }
    }
    /** Розділи, що містять лише зміст: у тексті їх не показуємо, бо зміст відкривається окремо. */
    val contentsPages: Set<Int> by lazy { printed.map { it.first }.toSet() + spine.indices.filter { AboutBook.contentsFile.containsMatchIn(spine[it].path) } }
    /** Обкладинка, вихідні дані, подяки тощо: їх видно в «Про книгу». */
    val aboutPages: Set<Int> by lazy { runCatching(::findAbout).getOrDefault(emptySet()) }
    /** Показувати ці сторінки в тексті, як у надрукованій книзі. */
    @Volatile var showAll = false
    private val service: Set<Int> by lazy { (contentsPages + aboutPages).takeIf { it.size < spine.size }.orEmpty() }
    val hidden: Set<Int> get() = if (showAll) emptySet() else service
    private val printed: List<Pair<Int, List<TocItem>>> by lazy { runCatching(::findPrinted).getOrDefault(emptyList()) }
    /** Найближчий розділ у напрямку [step], який варто показати; -1, якщо такого немає. */
    fun shown(index: Int, step: Int = 1): Int { var i = index; while (i in spine.indices && i in hidden) i += step; return if (i in spine.indices) i else -1 }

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

    private fun findAbout(): Set<Int> {
        val marked = spine.indices.filter { AboutBook.aboutFile.containsMatchIn(spine[it].path) }.toSet()
        // Книгу з PDF уже розібрано за сторінками.
        if (marked.isNotEmpty() || spine.any { AboutBook.contentsFile.containsMatchIn(it.path) }) return marked
        val guide = xml(opfPath).byLocal("reference").filter { it.attr("type").lowercase() in setOf("cover", "title-page", "copyright-page", "acknowledgements", "acknowledgments", "colophon") }.map { link(opfPath, it.attr("href")).first.lowercase() }.toSet()
        val out = HashSet<Int>(); var main = false
        for (n in spine.indices) {
            if (n in contentsPages) continue
            val back = n >= spine.size - 4; if ((n >= 12 || main) && !back || size(spine[n].path) > 200_000) { if (n < 12) main = true; continue }
            val body = runCatching { xml(spine[n].path).byLocal("body").firstOrNull() }.getOrNull() ?: continue
            val text = body.wholeText(); val head = body.getAllElements().firstOrNull { it.ownText().any(Char::isLetter) }
            val image = body.getAllElements().any { it.local() == "img" || it.local() == "image" }
            val typed = body.getAllElements().take(4).any { e -> e.attr("epub:type").split(' ').any { it in setOf("cover", "titlepage", "copyright-page", "acknowledgments", "colophon") } }
            val short = text.count(Char::isLetter) < 25_000
            if (short && (typed || spine[n].path.lowercase() in guide && !text.contains(Regex("(?s).{6000}"))) || AboutBook.isAbout(text, head?.text(), true, n == 0, image, metadata.title)) out += n
            else if (text.count(Char::isLetter) > 3000) main = true
        }
        return out
    }
    /** Короткі відомості та повні тексти службових сторінок. */
    fun aboutText(n: Int): String = runCatching { chapter(n).blocks.filter { it.isNotBlank() }.joinToString("\n\n") }.getOrDefault("")
    val publisher: String? by lazy { runCatching { xml(opfPath).byLocal("publisher").firstOrNull()?.text()?.trim()?.ifEmpty { null } }.getOrNull() }

    private fun findPrinted(): List<Pair<Int, List<TocItem>>> {
        val opf = xml(opfPath); val declared = HashSet<String>(); navPath?.let { declared += it.lowercase() }
        opf.byLocal("reference").filter { it.attr("type").equals("toc", true) }.forEach { declared += link(opfPath, it.attr("href")).first.lowercase() }
        val out = ArrayList<Pair<Int, List<TocItem>>>()
        for ((n, s) in spine.withIndex()) {
            val named = s.path.lowercase() in declared; val near = n < 12 || n >= spine.size - 3 || out.lastOrNull()?.first == n - 1
            if (!named && !near || size(s.path) > 1_500_000) continue
            val doc = if (named || bytes(s.path)!!.decodeToString().split("<a ").size > 3) xml(s.path) else continue
            val body = doc.byLocal("body").firstOrNull() ?: continue
            val links = body.byLocal("a").filter { it.attr("href").isNotBlank() && ":" !in it.attr("href").substringBefore('/') }
            val items = ArrayList<TocItem>(); fun lists(e: Element) = e.parents().count { it.local() == "ol" || it.local() == "ul" }
            val base = links.minOfOrNull(::lists) ?: 0
            for (a in links) {
                val t = item(s.path, a.text().trim().ifEmpty { continue }, a.attr("href"), lists(a) - base); if (t.spineIndex < 0 || t.spineIndex == n) continue
                val prev = items.lastOrNull()
                // «1», «Назва» та «25» бувають трьома посиланнями в одне місце.
                if (prev != null && prev.path == t.path && prev.fragment == t.fragment) { if (t.title.any(Char::isLetter)) items[items.lastIndex] = prev.copy(title = prev.title + " " + t.title) } else items += t
            }
            val all = body.text().count(Char::isLetter); val linked = links.sumOf { it.text().count(Char::isLetter) }
            val title = body.getAllElements().firstOrNull { it.ownText().any(Char::isLetter) }?.text().orEmpty()
            val share = linked.toFloat() / all.coerceAtLeast(1)
            val follows = out.lastOrNull()?.first == n - 1
            if (items.size >= 3 && items.map { it.path to it.fragment }.distinct().size >= 3 && share >= (if (named || io.github.goropai.chytanka.core.convert.ContentsFinder.isTitle(title)) .4f else if (follows) .8f else if (n < 12) .85f else 2f))
                out += n to items.filter { it.title.any(Char::isLetterOrDigit) && !it.title.trim().matches(Regex("\\d+")) }.let { l -> if (l.any { it.depth > 0 }) l else l.map { it.copy(depth = io.github.goropai.chytanka.core.convert.ContentsFinder.level(it.title) ?: 0) } }
        }
        return out
    }

    private fun fromHeadings(): List<TocItem> = spine.mapIndexedNotNull { n, s ->
        if (n in hidden || size(s.path) > 3_000_000) return@mapIndexedNotNull null
        xml(s.path).getAllElements().firstOrNull { it.local() in setOf("h1", "h2", "h3") && it.text().isNotBlank() }?.let { TocItem(it.text().trim().take(200), s.path, null, if (it.local() == "h1") 0 else 1, n) }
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
