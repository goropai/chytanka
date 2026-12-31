package io.github.goropai.chytanka.audio

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.goropai.chytanka.MainActivity
import io.github.goropai.chytanka.app
import io.github.goropai.chytanka.data.AudioBook
import io.github.goropai.chytanka.data.Library
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** Відтворення аудіокниг із запам'ятовуванням місця. */
class AudioService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this).setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_LOCAL).setSeekBackIncrementMs(15_000).setSeekForwardIncrementMs(30_000)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true).build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = save(player)
            // Саме відкриття книги ще не є прослуховуванням.
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) { if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) save(player) }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) save(player) }
            // Пошкоджена доріжка не повинна зупиняти всю книгу.
            override fun onPlayerError(error: PlaybackException) { if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.prepare() } }
        })
        session = MediaSession.Builder(this, player).setSessionActivity(PendingIntent.getActivity(this, 7, Intent(this, MainActivity::class.java).putExtra("audio", true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
            .setCallback(object : MediaSession.Callback {
                // Через Binder адреса файла не передається: відновлюємо її з mediaId, і лише для власного інтерфейсу.
                override fun onAddMediaItems(s: MediaSession, c: MediaSession.ControllerInfo, items: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
                    if (c.packageName != packageName) Futures.immediateFailedFuture(UnsupportedOperationException())
                    else Futures.immediateFuture(items.map { it.buildUpon().setUri(Uri.fromFile(File(it.mediaId.substringAfter('|')))).build() }.toMutableList())
            }).build()
        scope.launch { while (true) { delay(5_000); if (player.isPlaying) save(player) } }
    }

    private fun save(p: Player) {
        val id = p.currentMediaItem?.mediaId?.substringBefore('|')?.toLongOrNull() ?: return
        val track = p.currentMediaItemIndex; val pos = p.currentPosition; val finished = p.playbackState == Player.STATE_ENDED
        app.scope.launch { if (finished) app.dao.audioPosition(id, 0, 0, System.currentTimeMillis(), true) else app.dao.audioPosition(id, track, pos, System.currentTimeMillis(), false) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session
    override fun onTaskRemoved(rootIntent: Intent?) { val p = session?.player; if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf() }
    override fun onDestroy() { session?.run { if (player.currentMediaItemIndex > 0 || player.currentPosition > 0) save(player); player.release(); release() }; session = null; scope.cancel(); super.onDestroy() }

    companion object {
        fun connect(c: Context): ListenableFuture<MediaController> = MediaController.Builder(c, SessionToken(c, ComponentName(c, AudioService::class.java))).buildAsync()

        /** Готує книгу без запуску; якщо вона вже грає, відтворення триває. */
        fun load(player: Player, book: AudioBook) {
            if (player.currentMediaItem?.mediaId?.substringBefore('|') != book.id.toString()) {
                val files = Library.tracks(File(book.path))
                if (files.isEmpty()) return
                player.pause()
                player.setMediaItems(files.map { f ->
                    MediaItem.Builder().setMediaId("${book.id}|${f.path}").setMediaMetadata(MediaMetadata.Builder().setTitle(f.nameWithoutExtension).setAlbumTitle(book.title).setArtist(book.author.ifBlank { book.title })
                        .setArtworkUri(book.cover?.let { Uri.fromFile(File(it)) }).build()).build()
                }, book.track.coerceIn(files.indices), book.position)
                player.setPlaybackSpeed(book.speed); player.prepare()
            }
        }
    }
}

/** Таймер сну, спільний для аудіокниг і читання вголос. */
object SleepTimer {
    val until = MutableStateFlow<Long?>(null)
    private var job: Job? = null
    fun set(c: Context, minutes: Int?, pause: () -> Unit) {
        job?.cancel(); until.value = minutes?.let { System.currentTimeMillis() + it * 60_000L }
        if (minutes != null) job = c.app.scope.launch { delay(minutes * 60_000L); until.value = null; pause() }
    }
}
