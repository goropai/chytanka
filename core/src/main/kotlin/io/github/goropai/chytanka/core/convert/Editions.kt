package io.github.goropai.chytanka.core.convert

/** Та сама книга в кількох форматах: файли з однаковим іменем в одній теці. */
object Editions {
    private val order = listOf("epub", "fb2", "fb2.zip", "azw3", "azw", "mobi", "docx", "rtf", "html", "htm", "md", "txt")

    /** Однаковий для всіх форматів однієї книги. */
    fun key(path: String): String {
        val name = path.substringAfterLast('/'); val base = name.replace(Regex("(\\.fb2)?\\.[^.]+$", RegexOption.IGNORE_CASE), "").trim().ifEmpty { name }
        return path.substringBeforeLast('/', "") + "/" + base.lowercase()
    }

    /** Що менше, то зручніший формат для читання; сторінки PDF і DjVu - останні. */
    fun rank(format: String) = order.indexOf(format).let { if (it >= 0) it else if (format == "pdf") order.size + 1 else if (format in Converters.pagedFormats) order.size + 2 else order.size }

    /** Групи в порядку першої появи, усередині - від найзручнішого формату. */
    fun <T> group(items: List<T>, path: (T) -> String, format: (T) -> String): List<List<T>> =
        items.groupBy { key(path(it)) }.values.map { g -> if (g.size > 1) g.sortedBy { rank(format(it)) } else g }
}
