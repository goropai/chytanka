package io.github.goropai.chytanka.core.book

import kotlin.math.abs

class Place(val chapter: Int, val block: Int, val offset: Int)

/** Переносить місця зі старого перетворення книги в нове: шукає той самий текст, бо межі абзаців могли змінитися. */
class Relocator(old: EpubBook, new: EpubBook) {
    /** Лише літери й цифри всієї книги; starts - де починається кожен блок. */
    private class Text(b: EpubBook) {
        val blocks = b.spine.indices.map { b.chapter(it).blocks }
        val chapters = blocks.runningFold(0) { n, l -> n + l.size }
        val flat = blocks.flatten()
        val starts = IntArray(flat.size + 1)
        val letters = buildString { flat.forEachIndexed { i, t -> starts[i] = length; t.forEach { if (it.isLetterOrDigit()) append(it) } }; starts[flat.size] = length }

        fun index(p: Place): Int? {
            val t = blocks.getOrNull(p.chapter)?.getOrNull(p.block) ?: return null
            return starts[chapters[p.chapter] + p.block] + t.take(p.offset.coerceAtLeast(0)).count { it.isLetterOrDigit() }
        }

        fun place(index: Int, end: Boolean): Place {
            val n = if (end) index - 1 else index
            var i = starts.binarySearch(n.coerceAtLeast(0)).let { if (it >= 0) it else -it - 2 }
            while (i < flat.size - 1 && starts[i + 1] <= n) i++ // порожні блоки
            i = i.coerceIn(0, flat.size - 1)
            var left = n - starts[i]; val t = flat[i]
            val o = t.indices.firstOrNull { t[it].isLetterOrDigit() && left-- == 0 } ?: 0
            val c = blocks.indices.last { chapters[it] <= i && blocks[it].isNotEmpty() }
            return Place(c, i - chapters[c], if (end) o + 1 else o)
        }
    }
    private val a = Text(old); private val b = Text(new)

    private fun find(from: Int): Int? {
        val guess = (from.toLong() * b.letters.length / a.letters.length.coerceAtLeast(1)).toInt()
        for (size in intArrayOf(60, 24)) {
            val s = a.letters.substring(from, minOf(from + size, a.letters.length)); if (s.length < 12) continue
            val next = b.letters.indexOf(s, guess); val prev = b.letters.lastIndexOf(s, guess)
            listOf(next, prev).filter { it >= 0 }.minByOrNull { abs(it - guess) }?.let { return it }
        }
        return null
    }

    /** Якщо самого уривка вже немає (зміст перенесено з тексту), беремо найближчий наступний. */
    fun move(p: Place): Place? = a.index(p)?.let { from -> (0..60).firstNotNullOfOrNull { k -> (from + k * 100).takeIf { it < a.letters.length }?.let(::find) } }?.let { b.place(it, false) }

    /** Уривок від [from] до [to]. */
    fun move(from: Place, to: Place): Pair<Place, Place>? {
        val x = a.index(from) ?: return null; val y = a.index(to) ?: return null; val n = find(x) ?: return null
        if (y <= x || n + y - x > b.letters.length) return null
        return b.place(n, false) to b.place(n + y - x, true)
    }
}
