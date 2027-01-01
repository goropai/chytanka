package io.github.goropai.chytanka.pdf

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.djvu.Djvu
import java.io.File

/** Книга зі сталими сторінками: PDF або DjVu. */
interface Pages : AutoCloseable {
    val count: Int
    /** Знімок сторінки [n] на білому тлі; [size] за шириною й висотою в пунктах визначає розмір знімка. */
    fun render(n: Int, print: Boolean = false, size: (Float, Float) -> Pair<Int, Int>): Bitmap
    /** Висота сторінки відносно ширини. */
    fun ratio(n: Int): Float

    companion object { fun open(file: File): Pages = if (Converters.formatOf(file.name) == "pdf") PdfPages(file) else DjvuPages(Djvu(file)) }
}

/** PdfRenderer дозволяє відкрити лише одну сторінку одночасно. */
private class PdfPages(file: File) : Pages {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val pdf = try { PdfRenderer(fd) } catch (e: Throwable) { fd.close(); throw e }
    override val count = pdf.pageCount
    override fun ratio(n: Int) = synchronized(pdf) { pdf.openPage(n).use { it.height.toFloat() / it.width } }
    override fun render(n: Int, print: Boolean, size: (Float, Float) -> Pair<Int, Int>) = synchronized(pdf) { pdf.openPage(n).use { p ->
        val (w, h) = size(p.width.toFloat(), p.height.toFloat()); val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); b.eraseColor(-1)
        p.render(b, null, null, if (print) PdfRenderer.Page.RENDER_MODE_FOR_PRINT else PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); b
    } }
    override fun close() = synchronized(pdf) { pdf.close() }
}

class DjvuPages(val doc: Djvu) : Pages {
    override val count = doc.count
    override fun ratio(n: Int) = doc.size(n).let { it.height.toFloat() / it.width }
    override fun render(n: Int, print: Boolean, size: (Float, Float) -> Pair<Int, Int>): Bitmap {
        val s = doc.size(n); val k = 72f / s.dpi.coerceAtLeast(25); val (w, h) = size(s.width * k, s.height * k)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try { doc.draw(n, b) } catch (e: Throwable) { b.recycle(); throw e }
        return b
    }
    override fun close() = doc.close()
}
