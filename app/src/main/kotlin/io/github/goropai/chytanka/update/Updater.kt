package io.github.goropai.chytanka.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.goropai.chytanka.App
import io.github.goropai.chytanka.BuildConfig
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.core.translate.GeminiEngine
import io.github.goropai.chytanka.core.update.Release
import io.github.goropai.chytanka.core.update.Updates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object Latest : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val release: Release, val progress: Float) : UpdateState
    data class Error(val message: String, val release: Release? = null) : UpdateState
}

/** Оновлення: перевірка, завантаження, звірка SHA-256 і встановлення. Підпис APK додатково перевіряє сама система. */
class Updater(private val app: App) {
    val state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    private val marks = app.getSharedPreferences("updates", Context.MODE_PRIVATE)

    suspend fun check(manual: Boolean) {
        if (state.value is UpdateState.Downloading) return
        if (!manual && (!app.prefs.now.autoUpdate || System.currentTimeMillis() - marks.getLong("checked", 0) < 12 * 3600_000L)) return
        state.value = UpdateState.Checking
        state.value = try {
            val r = withContext(Dispatchers.IO) { Updates(GeminiEngine.client, BuildConfig.UPDATE_REPO).latest() }
            marks.edit().putLong("checked", System.currentTimeMillis()).apply()
            if (r != null && Updates.isNewer(r.version, BuildConfig.VERSION_NAME) && (manual || r.version != app.prefs.now.skippedVersion)) UpdateState.Available(r) else if (manual) UpdateState.Latest else UpdateState.Idle
        } catch (e: CancellationException) { state.value = UpdateState.Idle; throw e } catch (e: Exception) { if (manual) UpdateState.Error("Не вдалося перевірити: ${e.message}") else UpdateState.Idle }
    }

    suspend fun install(r: Release) {
        if (!app.packageManager.canRequestPackageInstalls()) {
            app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            state.value = UpdateState.Error("Дозвольте встановлення з цього джерела й натисніть «Оновити» ще раз", r); return
        }
        state.value = UpdateState.Downloading(r, 0f)
        val apk = File(app.cacheDir, "update.apk")
        try {
            withContext(Dispatchers.IO) {
                if (!r.apkUrl.startsWith("https://")) throw IOException("Небезпечна адреса")
                val digest = MessageDigest.getInstance("SHA-256")
                GeminiEngine.client.newCall(Request.Builder().url(r.apkUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val total = resp.body.contentLength().takeIf { it > 0 } ?: r.size; var got = 0L; val buf = ByteArray(1 shl 16)
                    apk.outputStream().use { out -> resp.body.byteStream().use { i ->
                        while (true) { ensureActive(); val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); digest.update(buf, 0, n); got += n; if (total > 0) state.value = UpdateState.Downloading(r, got.toFloat() / total) }
                    } }
                }
                val sum = digest.digest().joinToString("") { "%02x".format(it) }
                if (r.sha256 != null && !r.sha256.equals(sum, true)) throw IOException("Контрольна сума не збігається")
                val installer = app.packageManager.packageInstaller
                val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName)
                    // Лише з вікном підтвердження: «тихе» оновлення HyperOS відхиляє з «Permission denied».
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                })
                installer.openSession(id).use { s ->
                    s.openWrite("app", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                    s.commit(PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
                }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { state.value = UpdateState.Error("Оновлення не вдалося: ${e.message}", r) } finally { apk.delete() }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> @Suppress("DEPRECATION") i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS -> c.app.updater.state.value = UpdateState.Idle
            else -> c.app.updater.state.value = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).let { m ->
                // Тим самим кодом система позначає і скасування людиною, і власну заборону.
                UpdateState.Error(if (s == PackageInstaller.STATUS_FAILURE_ABORTED && (m == null || "User rejected" in m)) "Встановлення скасовано" else "Система не встановила оновлення: ${m ?: "код $s"}")
            }
        }
    }
}
