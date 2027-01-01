package io.github.goropai.chytanka.core.convert

import java.nio.charset.Charset

/** Книги в архівах. Шлях такої книги - «/тека/архів.rar!/тека в архіві/книга.epub». */
object Archives {
    val formats = setOf("zip", "rar", "7z")
    class Item(val name: String, val size: Long, val locked: Boolean = false)

    private val inner = Regex("^(.+?\\.(?:zip|rar|7z))!/(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val volume = Regex("\\.part(\\d+)\\.rar$", RegexOption.IGNORE_CASE)
    private val pages = setOf("txt", "md", "html", "htm", "xhtml")

    /** Архів, у якому варто шукати книги: не fb2.zip і не друга частина багатотомного. */
    fun isArchive(name: String) = Converters.formatOf(name) in formats && (volume.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 1) == 1

    /** Шлях архіву та ім'я книги в ньому; null - звичайний файл. */
    fun split(path: String): Pair<String, String>? = if ("!/" !in path) null else inner.find(path)?.let { it.groupValues[1] to it.groupValues[2] }
    fun join(archive: String, name: String) = "$archive!/$name"

    /** Ім'я наступної частини багатотомного архіву; null, якщо архів з одного файлу. */
    fun volume(name: String, n: Int): String? = volume.find(name)?.let { m -> val d = m.groupValues[1]; name.replaceRange(m.groups[1]!!.range, n.toString().padStart(d.length, '0')) }

    /** Дрібні службові .txt/.html/.md не вважаємо книгами. */
    fun enough(format: String, size: Long) = size > if (format in pages) 8_000L else 200L

    /** Книги серед файлів архіву. Сторінки й тексти беремо, лише коли це не частина проєкту, сайту чи набору даних. */
    fun books(items: List<Item>, known: Set<String>): List<Item> {
        val all = items.filter { i -> i.name.split('/').none { it.startsWith(".") || it == "__MACOSX" } }
        val good = all.filter { i -> Converters.formatOf(i.name).let { it in known && enough(it, i.size) } }
        val (weak, strong) = good.partition { Converters.formatOf(it.name) in pages }
        return strong.ifEmpty { if (all.size > 20) emptyList() else weak.filter { it.name.endsWith(".txt", true) || weak.size == 1 } }
    }

    /** Старі архіви зберігають імена не в UTF-8, а в кодуванні DOS чи Windows, не вказуючи його. */
    fun decodeName(raw: ByteArray): String {
        runCatching { return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString() }
        // Літери є в обох варіантах; правильний - той, де рядкових кириличних більше, а псевдографіки й рідкісних знаків немає.
        fun score(s: String) = s.sumOf { c -> when (c) { in 'а'..'я', in "іїєґё" -> 2; in 'А'..'Я', in "ІЇЄҐЁ" -> 1; else -> if (c.code < 128) 0 else -3 }.toInt() }
        return listOf("IBM866", "windows-1251").map { String(raw, Charset.forName(it)) }.maxBy(::score)
    }

    /** Ім'я для розпакованого файлу: без шляху й знаків, яких не приймає файлова система, не довше за її межу. */
    fun fileName(name: String): String {
        val n = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
        val ext = "." + Converters.formatOf(n); var base = n.dropLast(ext.length).ifBlank { "book" }
        while ((base + ext).toByteArray().size > 200) base = base.dropLast(1)
        return base + ext
    }
}
