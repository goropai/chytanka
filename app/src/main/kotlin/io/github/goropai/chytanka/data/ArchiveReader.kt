package io.github.goropai.chytanka.data

import io.github.goropai.chytanka.core.convert.Archives
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** Читає ZIP, RAR (4 і 5) та 7z. Архів ніколи не змінюється. */
object ArchiveReader {
    /** Проходить файли архіву; [each] повертає false, щоб зупинитися. Дані поточного файлу читає [copy]. */
    private fun walk(file: File, each: (archive: Long, item: Archives.Item) -> Boolean) {
        if (!file.exists()) throw IOException("Файл не знайдено: ${file.path}")
        val volumes = generateSequence(1) { it + 1 }.map { n -> Archives.volume(file.name, n)?.let { File(file.parentFile, it) } ?: file.takeIf { n == 1 } }.takeWhile { it?.exists() == true }.map { it!!.path.toByteArray() }.toList().ifEmpty { listOf(file.path.toByteArray()) }
        val a = Archive.readNew()
        try {
            // Без кодування імена з UTF-16, як у RAR 4, не перетворюються і архів не читається.
            Archive.setCharset(a, "UTF-8".toByteArray())
            Archive.readSupportFilterAll(a); Archive.readSupportFormatZip(a); Archive.readSupportFormatRar(a); Archive.readSupportFormatRar5(a); Archive.readSupportFormat7zip(a)
            Archive.readOpenFileNames(a, volumes.toTypedArray(), 65536)
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val e = Archive.readNextHeader(a); if (e == 0L) break
                if (ArchiveEntry.filetype(e) == ArchiveEntry.AE_IFDIR) continue
                val raw = ArchiveEntry.pathname(e); val name = raw?.let(Archives::decodeName) ?: ArchiveEntry.pathnameUtf8(e) ?: continue
                if (!each(a, Archives.Item(name.replace('\\', '/').trimStart('/'), ArchiveEntry.size(e), ArchiveEntry.isEncrypted(e)))) break
            }
        } catch (e: ArchiveException) {
            throw IOException(if (Archive.readHasEncryptedEntries(a) > 0 || listOf("passphrase", "encrypt", "password").any { it in e.message.orEmpty().lowercase() }) LOCKED else "Архів «${file.name}» пошкоджений, неповний або має непідтримуваний тип стиснення", e)
        } finally { Archive.free(a) }
    }

    fun list(file: File): List<Archives.Item> = ArrayList<Archives.Item>().also { l ->
        // Пошкоджений хвіст не має ховати книги, які перед ним.
        try { walk(file) { _, i -> l += i; true } } catch (e: IOException) { if (l.isEmpty()) throw e }
    }

    /** Розпаковує файли [targets] (ім'я в архіві - куди) за один прохід: у суцільних архівах кожен новий прохід починався б з початку. */
    fun extract(file: File, targets: Map<String, File>) {
        val left = targets.toMutableMap(); val buffer = ByteBuffer.allocateDirect(1 shl 18)
        walk(file) { a, item ->
            left.remove(item.name)?.let { to ->
                if (item.locked) throw IOException(LOCKED)
                to.parentFile!!.mkdirs(); val part = File(to.path + ".part")
                try {
                    part.outputStream().channel.use { out -> while (true) {
                        if (Thread.interrupted()) throw InterruptedException()
                        buffer.clear(); Archive.readData(a, buffer); buffer.flip(); if (!buffer.hasRemaining()) break
                        while (buffer.hasRemaining()) out.write(buffer)
                    } }
                    if (!part.renameTo(to)) throw IOException("Не вдалося записати ${to.name}")
                } finally { part.delete() }
            }
            left.isNotEmpty()
        }
        if (left.isNotEmpty()) throw IOException("В архіві «${file.name}» більше немає файлу «${left.keys.first().substringAfterLast('/')}»")
    }

    const val LOCKED = "Архів захищено паролем. Розпакуйте його, щоб читати книгу."
}
