package io.github.goropai.chytanka

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import io.github.goropai.chytanka.data.Db
import io.github.goropai.chytanka.data.Library
import io.github.goropai.chytanka.data.Prefs
import io.github.goropai.chytanka.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val db by lazy { Db.open(this) }
    val dao by lazy { db.books() }
    val prefs by lazy { Prefs(this) }
    val library by lazy { Library(this, dao) }
    val chats by lazy { io.github.goropai.chytanka.chat.Chats(this) }
    val updater by lazy { Updater(this) }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_TTS, "Читання вголос", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_JOB, "Переклад і розпізнавання книг", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_DONE, "Завершені переклади й розпізнавання", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    /** Тимчасова тека перекладу: у filesDir, щоб система не стерла незбережену роботу разом із кешем. */
    fun jobDir(id: Long) = File(filesDir, "translations/$id")

    companion object { const val CHANNEL_TTS = "tts"; const val CHANNEL_JOB = "job"; const val CHANNEL_DONE = "done" }
}

val Context.app get() = applicationContext as App
