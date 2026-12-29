package io.github.goropai.chytanka.core.convert

/**
 * Маркери списків та орнаменти в PDF часто набрані символьними шрифтами: у тексті від них лишаються керівні символи
 * або коди приватної області, які на екрані стають порожніми прямокутниками. Тут вони замінюються звичайними знаками.
 */
object PdfSymbols {
    private val wingdings = mapOf(
        0x4A to '☺', 0x6C to '●', 0x6E to '■', 0x6F to '□', 0x70 to '□', 0x71 to '❑', 0x72 to '❒', 0x73 to '◆', 0x74 to '◆', 0x75 to '◆', 0x76 to '❖', 0x77 to '◆',
        0x9E to '•', 0x9F to '•', 0xA1 to '○', 0xA7 to '▪', 0xA8 to '□', 0xD8 to '➢', 0xDF to '←', 0xE0 to '→', 0xE1 to '↑', 0xE2 to '↓', 0xE8 to '➔',
        0xF0 to '⇨', 0xFB to '✘', 0xFC to '✔', 0xFD to '☒', 0xFE to '☑',
    )
    private val arrows = mapOf(0x74 to '◀', 0x75 to '▶', 0x76 to '▶', 0x70 to '▲', 0x71 to '▼', 0x7D to '▶', 0x7C to '◀')

    private fun broken(c: Char) = c in '\u0001'..'\u0008' || c in '\u000E'..'\u001F' || c in '\u007F'..'\u009F' && c != '\u0085' || c in '\uE000'..'\uF8FF'

    /** Кількість символів не змінюється. [font] повертає назву шрифту символу з даним номером. */
    fun clean(text: String, font: (Int) -> String): String {
        if (text.none(::broken)) return text
        return buildString(text.length) { text.forEachIndexed { i, c -> append(if (broken(c)) replace(c, font(i).lowercase()) else c) } }
    }

    private fun replace(c: Char, font: String): Char {
        if (c < '\uE000') return if (c < ' ') ' ' else '•' // за стандартом PDF невизначені коди WinAnsi позначають маркер
        val code = c.code and 0xFF
        return when {
            "wingdings3" in font || "wingdings 3" in font || "wingdings-3" in font -> arrows[code]
            "wingdings2" in font || "wingdings 2" in font || "wingdings-2" in font -> null
            "wingdings" in font -> wingdings[code]
            "symbol" in font && code == 0xAE -> '→'
            "symbol" in font && code == 0xA7 -> '♣'
            else -> null
        } ?: '•'
    }
}
