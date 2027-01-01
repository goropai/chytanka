package io.github.goropai.chytanka.djvu

import android.graphics.Bitmap
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Файл DjVu. Сторінки можна читати кількома потоками; закриття чекає, доки вони закінчать. */
class Djvu(file: File) : AutoCloseable {
    private var handle = open(file.path)
    private val lock = ReentrantReadWriteLock()
    init { if (handle == 0L) throw IOException("файл пошкоджено або це не DjVu") }

    private inline fun <T> use(f: (Long) -> T): T = lock.read { if (handle == 0L) throw IOException("Файл закрито"); f(handle) }

    val count = count(handle)
    /** Ширина, висота в пікселях і роздільність. */
    class Size(val width: Int, val height: Int, val dpi: Int)
    fun size(n: Int): Size = use { h -> size(h, n)?.let { Size(it[0], it[1], it[2]) } } ?: throw IOException("Сторінку ${n + 1} пошкоджено")
    /** Малює сторінку на весь [to] (ARGB_8888). */
    fun draw(n: Int, to: Bitmap) { if (!use { draw(it, n, to) }) throw IOException("Сторінку ${n + 1} не вдалося намалювати") }

    /** Слово текстового шару з рамкою в пікселях сторінки; [placed] - чи знаємо місце рядка, а не лише абзацу. */
    class Word(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int, val placed: Boolean)
    /** Рядки текстового шару; порожньо, якщо його немає. */
    fun text(n: Int): List<List<Word>> {
        val rows = ArrayList<ArrayList<Word>>(); var fresh = true
        for (l in (use { text(it, n) } ?: return emptyList()).decodeToString().split('\n')) {
            val f = l.split('\t', limit = 6); if (f.size < 6) { fresh = true; continue }
            val text = f[5].trim(); if (text.isEmpty()) continue
            val type = f[0].toInt(); val x = f[1].toInt(); val y = f[2].toInt(); val r = f[3].toInt(); val b = f[4].toInt()
            if (fresh || type < LINE) rows += ArrayList<Word>(); fresh = false
            // Рядок без поділу на слова: рамки слів рахуємо за кількістю літер.
            val step = (r - x).toFloat() / text.length
            space.findAll(text).forEach { m -> rows.last() += Word(m.value, (x + m.range.first * step).toInt(), y, (x + (m.range.last + 1) * step).toInt(), b, type >= LINE) }
        }
        return rows.filter { it.isNotEmpty() }
    }

    class Mark(val title: String, val page: Int, val depth: Int)
    fun outline(): List<Mark> = use { outline(it) }?.decodeToString().orEmpty().split('\n').mapNotNull { l -> l.split('\t', limit = 3).takeIf { it.size == 3 }?.let { Mark(it[2].trim(), it[1].toInt(), it[0].toInt()) } }

    override fun close() = lock.write { if (handle != 0L) close(handle); handle = 0 }

    private companion object {
        const val LINE = 5
        val space = Regex("\\S+")
        init { System.loadLibrary("chytanka_djvu") }
        @JvmStatic external fun open(path: String): Long
        @JvmStatic external fun close(h: Long)
        @JvmStatic external fun count(h: Long): Int
        @JvmStatic external fun size(h: Long, n: Int): IntArray?
        @JvmStatic external fun draw(h: Long, n: Int, to: Bitmap): Boolean
        @JvmStatic external fun text(h: Long, n: Int): ByteArray?
        @JvmStatic external fun outline(h: Long): ByteArray?
    }
}
