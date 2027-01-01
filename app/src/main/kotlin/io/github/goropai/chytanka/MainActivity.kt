package io.github.goropai.chytanka

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import io.github.goropai.chytanka.data.Library
import io.github.goropai.chytanka.core.convert.Converters
import io.github.goropai.chytanka.translate.TranslateService
import io.github.goropai.chytanka.ui.AppUi
import io.github.goropai.chytanka.ui.Keys
import io.github.goropai.chytanka.ui.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private val routes = MutableSharedFlow<Route>(replay = 1, extraBufferCapacity = 4)
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handle(intent)
        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        // Переклад, перерваний системою, продовжується під час наступного запуску.
        lifecycleScope.launch { if (app.dao.nextJob() != null) TranslateService.kick(this@MainActivity) else TranslateService.arm(this@MainActivity) }
        app.scope.launch { app.updater.check(false) }
        setContent { AppUi(routes) }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handle(intent) }

    private fun handle(i: Intent) {
        when {
            i.action == Intent.ACTION_VIEW && i.data != null -> import(i.data!!)
            i.getBooleanExtra("audio", false) -> routes.tryEmit(Route.Audio)
            i.getBooleanExtra("translations", false) -> routes.tryEmit(Route.Translations)
            i.getLongExtra("ocr", 0) > 0 -> routes.tryEmit(Route.Ocr(i.getLongExtra("ocr", 0)))
            i.getLongExtra("open", 0) > 0 -> routes.tryEmit(Route.Read(i.getLongExtra("open", 0)))
        }
        i.data = null; i.removeExtra("open"); i.removeExtra("audio"); i.removeExtra("ocr"); i.removeExtra("translations")
    }

    /** Файл з іншого застосунку копіюємо до власної теки, бо доступ до нього тимчасовий. */
    private fun import(uri: Uri) = lifecycleScope.launch {
        val book = runCatching { withContext(Dispatchers.IO) {
            val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Книга"
            val safe = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").takeLast(150)
            val type = contentResolver.getType(uri).orEmpty()
            val full = if (Converters.formatOf(safe) in Library.formats) safe else safe + when { "epub" in type -> ".epub"; "pdf" in type -> ".pdf"; "djvu" in type -> ".djvu"; "fictionbook" in type -> ".fb2"; "mobi" in type -> ".mobi"; "word" in type -> ".docx"; "rtf" in type -> ".rtf"; else -> ".txt" }
            val out = File(File(filesDir, "imported").apply { mkdirs() }, full)
            contentResolver.openInputStream(uri)!!.use { i -> out.outputStream().use { i.copyTo(it) } }
            app.library.add(out)
        } }.getOrNull()
        if (book != null) routes.emit(if (book.paged) Route.Pdf(book.id) else Route.Read(book.id)) else android.widget.Toast.makeText(this@MainActivity, "Не вдалося відкрити файл", android.widget.Toast.LENGTH_LONG).show()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val d = when (e.keyCode) { KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 1; KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP -> -1; else -> 0 }
        if (d != 0 && Keys.active) { if (e.action == KeyEvent.ACTION_DOWN) Keys.page.tryEmit(d); return true }
        return super.dispatchKeyEvent(e)
    }
}
