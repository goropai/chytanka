import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.chapter
import io.github.goropai.chytanka.core.convert.FolderBook
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class FolderBookTest {
    private fun tree(vararg names: String, body: (String) -> String = { "<p>$it</p>" }): Pair<File, List<File>> {
        val root = Files.createTempDirectory("fb").toFile().canonicalFile
        return root to names.map { n -> File(root, n).apply { parentFile.mkdirs(); writeText(body(n)) } }
    }

    @Test fun findsWholeCourseInReadingOrder() {
        val (root, files) = tree("Books/docker/10. Финал/10.1 Всё.html", "Books/docker/2. Образы/2.1 Слои.html", "Books/docker/1. Начало/1.1  Тест/Ответы.html", "Books/docker/1. Начало/1.1  Тест/Вопрос 2 из 2.html",
            "Books/docker/1. Начало/1.1  Тест/Вопрос 1 из 2.html", "Books/docker/1. Начало/1.1 Что это.html", "Books/Роман.epub", "Books/нотатки.txt")
        val found = FolderBook.find(root, files, setOf(root, File(root, "Books")))
        assertEquals(listOf(File(root, "Books/docker")), found.keys.toList())
        assertEquals(listOf("1.1 Что это", "Вопрос 1 из 2", "Вопрос 2 из 2", "Ответы", "2.1 Слои", "10.1 Всё"), found.values.first().map { it.nameWithoutExtension })
    }

    @Test fun leavesOrdinaryFoldersAlone() {
        val (root, files) = tree("Documents/Робота/договір.docx", "Documents/Робота/звіт.docx", "Documents/Робота/1. план.docx", "Documents/1. Дім/рахунок.docx", "Documents/1. Дім/лист.docx", "Documents/1. Дім/ремонт.docx",
            "Books/Серія/1. А.epub", "Books/Серія/2. Б.epub", "Books/Серія/3. В.epub", "Books/Серія/1. А.txt", "Books/2024/2024-01.txt", "Books/2024/2024-02.txt", "Books/2024/2024-03.txt", "Download/1.html", "Download/2.html", "Download/3.html")
        assertEquals(emptySet(), FolderBook.find(root, files, setOf(root, File(root, "Documents"), File(root, "Books"), File(root, "Download"))).keys)
    }

    @Test fun joinsPagesWithoutSiteMenus() {
        val menu = "<div class='m'><a class='l'>Меню один</a><a class='l'>Порты</a></div>"; val ad = "<p>Скачано с сайта <a href='https://x.y'>x.y</a></p>"
        val (root, files) = tree("k/1. Начало/1.1 Порты.html", "k/1. Начало/1.1 Тест/Вопрос 1.html", "k/1. Начало/1.1 Тест/Вопрос 2.html", "k/1. Начало/1.1 Тест/Ответы.html", "k/2. Далее/2.1 Сети.html", "k/2. Далее/2.2 Тома.html") { n ->
            val text = "Довгий текст уроку про $n. ".repeat(20)
            "<html lang='ru'><head><style>.a{content:'</p>'}</style></head><body><header>Шапка</header><main>$menu" + when {
                "Вопрос" in n -> "<h3>Что верно?</h3><button><i></i><span>Вариант $n</span></button><button>Проверить</button>"
                "Ответы" in n -> "<div><div class='row'><span><svg><path d='M9 16.17L4.83 12'/></svg></span><div>Верный</div></div><div class='row'><span></span><div>Неверный</div></div></div>"
                else -> "<article>$ad<h1>${n.substringAfterLast(' ').removeSuffix(".html")}</h1>$ad<p>$text Помилка <code>ValueError</code>.</p>$ad<pre>a\n  b<button>Проверить</button></pre></article>"
            } + "<button>Проверить</button></main></body></html>"
        }
        val out = File(root, "o.epub"); val dir = File(root, "k")
        FolderBook.convert(dir, FolderBook.find(root, files, setOf(root)).getValue(dir), "k", emptyList(), out)
        EpubBook(out).use { b ->
            assertEquals("ru", b.metadata.language); assertEquals(4, b.spine.size)
            assertEquals(listOf("1. Начало", "1.1 Порты", "1.1 Тест", "2. Далее", "2.1 Сети", "2.2 Тома"), b.toc.map { it.title })
            assertEquals(listOf(0, 0, 1, 2, 2, 3), b.toc.map { it.spineIndex })
            val all = b.spine.indices.joinToString("\n") { b.chapter(it).blocks.joinToString("\n") }
            for (s in listOf("Меню", "Шапка", "Скачано", "Проверить", "content")) assertFalse(s in all, "$s\n$all")
            assertEquals("Порты", b.chapter(0).blocks.first()); assertTrue("a\n  b" in all && "ValueError" in all, all)
            assertTrue("✓ Верный" in all && "\nНеверный" in all && "• Вариант k/1. Начало/1.1 Тест/Вопрос 2.html" in all, all)
        }
    }

    /** Перевірка на справжніх теках: CHYTANKA_FOLDERS=<шлях>;<шлях>. */
    @Test fun realFolders() {
        for (p in System.getenv("CHYTANKA_FOLDERS")?.split(';').orEmpty()) {
            val dir = File(p); val t = System.currentTimeMillis(); val found = FolderBook.find(dir.parentFile, dir.walkTopDown().filter { it.isFile }.toList(), setOf(dir.parentFile))
            val out = File(dir.parentFile, dir.name + ".out.epub"); FolderBook.convert(dir, found.getValue(dir), dir.name, emptyList(), out)
            EpubBook(out).use { b -> File(dir.parentFile, dir.name + ".out.txt").writeText("${System.currentTimeMillis() - t} мс, ${out.length()} байт, розділів ${b.spine.size}\n" + b.toc.joinToString("\n") { "  ".repeat(it.depth) + it.title + " → " + it.spineIndex } + "\n" + b.spine.indices.joinToString("") { "\n##### $it\n" + b.chapter(it).blocks.joinToString("\n") }) }
        }
    }
}
