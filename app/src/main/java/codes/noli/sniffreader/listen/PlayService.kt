package codes.noli.sniffreader.listen

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import codes.noli.sniffreader.MainActivity
import codes.noli.sniffreader.SniffReaderApp
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Keeps the voice going when the app isn't on screen, and lets headsets and the system control it. The voice itself is [Voice]. */
@OptIn(UnstableApi::class)
class PlayService : MediaSessionService() {
    private val c get() = (application as SniffReaderApp).container
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(this, 0, MainActivity.listen(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, c.voice.forSession()).setSessionActivity(open).setCallback(object : MediaSession.Callback {
            /** A headset's play button, with the app closed: what she heard last. The place comes from [Voice], not from here. */
            override fun onPlaybackResumption(s: MediaSession, by: MediaSession.ControllerInfo, isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val answer = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                c.scope.launch(Dispatchers.Main) {
                    if (c.voice.last()) answer.set(MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)) else answer.setException(UnsupportedOperationException("nothing heard yet"))
                }
                return answer
            }
        }).build().also(::addSession)
    }

    override fun onGetSession(by: MediaSession.ControllerInfo): MediaSession? = session

    /** She closed the app from the list of recent ones. While it reads, it goes on. */
    override fun onTaskRemoved(rootIntent: Intent?) { if (c.voice.now.value?.on != true) stopSelf() }

    override fun onDestroy() {
        session?.release()
        session = null
        c.voice.released()
        super.onDestroy()
    }
}
