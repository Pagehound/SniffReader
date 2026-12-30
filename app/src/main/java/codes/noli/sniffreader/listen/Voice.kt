package codes.noli.sniffreader.listen

import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.domain.isFolderAudio
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import codes.noli.sniffreader.data.ListeningSync
import codes.noli.sniffreader.data.SettingsStore
import codes.noli.sniffreader.data.Voices
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.ListeningPoint
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.remote.RefusedException
import codes.noli.sniffreader.data.pagehound.PagehoundError
import codes.noli.sniffreader.data.pagehound.ProgressCheckpoint
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.AutoAudio
import codes.noli.sniffreader.domain.ListeningRules
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs

/** Why nothing can be heard. */
enum class VoiceTrouble { FOLDER, OFFLINE, SIGN_IN_AGAIN, GONE, FORMAT, OTHER }

internal fun pagehoundTrouble(error: Throwable): VoiceTrouble? {
    val remote = generateSequence(error) { it.cause }.filterIsInstance<PagehoundError>().firstOrNull() ?: return null
    return when (remote.code) {
        401 -> VoiceTrouble.SIGN_IN_AGAIN
        403, 404, 410 -> VoiceTrouble.GONE
        else -> VoiceTrouble.OTHER
    }
}


enum class StopAfter(val minutes: Int?) { NEVER(null), MIN_15(15), MIN_30(30), MIN_60(60), CHAPTER(null) }

/** What's in the player, for the screens. [at] is brought up to date every 10 seconds, and whenever she does something. */
data class Playing(
    val itemId: String, val bookId: Long, val title: String, val authors: List<String>, val narrators: List<String>, val cover: String?,
    val chapters: List<AudioChapter>, val length: Double,
    val at: Double = 0.0,
    val on: Boolean = false,
    val stopAfter: StopAfter = StopAfter.NEVER,
    val trouble: VoiceTrouble? = null,
    /** Another device is elsewhere. Asked while it's silent. */
    val question: ServerListening? = null,
    /** It was heard to the end, just now. */
    val ended: Boolean = false,
) {
    val chapter get() = AudioRules.chapterAt(chapters, at)
    val left get() = AudioRules.left(chapters, at, length)
}

/**
 * The voice that reads to her. There's one, whatever screen is open. Everything here runs on the main thread.
 *
 * The saved second is the truth, and the player only a copy: every start begins at the saved second, wherever the player
 * was, and what the player says counts only until something else changes the place.
 */
@OptIn(UnstableApi::class)
class Voice(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: LibraryDao,
    private val dao: AudioDao,
    private val accounts: AccountStore,
    private val absAccounts: AbsAccountStore,
    private val listening: ListeningSync,
    private val store: AudioStore,
    private val settings: SettingsStore,
    private val asleep: Asleep = AlwaysAwake,
    private val newPlayer: () -> Player = { exoPlayer(context, store) },
) : Voices {
    private val _now = MutableStateFlow<Playing?>(null)
    /** Null: she isn't listening to anything. */
    val now: StateFlow<Playing?> = _now

    /** One thing she asks for at a time. */
    private val doing = Mutex()
    /** For tests. */
    internal val isBusy get() = doing.isLocked
    private var exo: Player? = null
    private var files: List<AudioFile> = emptyList()
    /** Does the player have the files of [now]? Not before it's played the first time, and not after trouble. */
    private var loaded = false
    private var playbackKey: String? = null
    /** A local seek is tentative until the target file has supplied enough verified audio to play. */
    private data class Seek(val item: String, val at: Double, val revision: Long)
    private var seeking: Seek? = null
    /** What the place's revision was when we last said something about it. */
    private var revision = 0L
    private var ticking: Job? = null
    private var stopping: Job? = null
    private var sentAt = 0L

    override fun isOn(itemId: String) = _now.value?.itemId == itemId

    /** The second it's at, more often than [now] says it. */
    fun where(): Double = _now.value?.takeUnless { it.on }?.at ?: position()

    // Periodic checkpoints while she reads ahead must not override her deliberate turn.
    private var readingAhead = false
    internal fun turnedPage(book: Long) {
        if (now.value?.bookId == book && now.value?.on == true) readingAhead = true
    }

    internal suspend fun readingPoint(r: RecordingEntity, fromPlayer: Boolean): ListeningPoint? =
        withContext(Dispatchers.Main.immediate) {
            doing.withLock {
                val n = now.value
                val saved = listening.state(r.accountKey, r.itemId)
                if (n != null && playbackKey == r.accountKey && n.bookId != r.bookId && n.itemId != r.itemId)
                    return@withLock saved.seconds?.let { ListeningPoint(it, saved.localRevision) }
                if (n != null && (playbackKey != r.accountKey || n.bookId != r.bookId || n.itemId != r.itemId ||
                    files != AudioText.files(r.files) || n.ended || n.question != null || n.trouble != null ||
                    seeking != null || n.on && readingAhead && !fromPlayer)) return@withLock null
                if (n?.on == true) {
                    if (saved.localRevision != revision || !loaded) return@withLock null
                    ListeningPoint(position(), revision, live = true)
                } else saved.seconds?.let { ListeningPoint(it, saved.localRevision) }
            }
        }

    // ---- what she does ----

    fun listen(bookId: Long) = act { start(bookId) }

    /** Opening a bookmark or changing views isn't Play. Keep the live player, sleep timer and
     * last fraction of a second when it's already this recording. */
    suspend fun openPaused(bookId: Long, expected: String? = null): Boolean = withContext(Dispatchers.Main.immediate) {
        doing.withLock {
            val key = accounts.current()?.key ?: return@withLock false
            val r = dao.recordingOf(key, bookId) ?: return@withLock false
            if (expected != null && r.itemId != expected || r.itemId.isFolderAudio && r.audio != DownloadState.READY) return@withLock false
            if (playbackKey != key || !isOn(r.itemId)) {
                if (_now.value != null) silenceNow()
                open(r)
            }
            _now.value?.bookId == bookId && isOn(r.itemId)
        }
    }

    /** Start the recording we actually checked, only while the reader still has permission. */
    suspend fun playAlong(itemId: String): Boolean = withContext(Dispatchers.Main.immediate) {
        doing.withLock {
            val n = _now.value?.takeIf { it.itemId == itemId && it.question == null } ?: return@withLock false
            if (listening.native?.hasConsent(n.bookId) != true) return@withLock false
            if (!n.on) resume(asks = true)
            if (_now.value?.on != true) return@withLock false
            scope.launch(Dispatchers.IO) { store.leaveOnly(itemId) }
            true
        }
    }

    /** An explicit choice of the mapped passage, never a seek in a replacement recording. */
    suspend fun seekFromPage(itemId: String, second: Double): Boolean = withContext(Dispatchers.Main.immediate) {
        doing.withLock {
            val n = _now.value?.takeIf { it.itemId == itemId && it.question == null } ?: return@withLock false
            if (n.length <= OnePlace.BEFORE_END || second !in 0.0..n.length - OnePlace.BEFORE_END ||
                listening.native?.hasConsent(n.bookId) != true) return@withLock false
            move { second }
            _now.value?.at == second
        }
    }

    fun toggle() = act { if (_now.value?.on == true) halt() else resume(asks = true) }
    fun pause() = act { halt() }
    /** The same, and returns once its place is saved. */
    suspend fun hush(expectedItem: String? = null) = withContext(Dispatchers.Main) {
        doing.withLock { if (_now.value?.on == true && (expectedItem == null || isOn(expectedItem))) halt() }
    }
    fun skip(by: Int) = act { move { it + by } }
    fun goTo(second: Double) = act { move { second } }
    /** The start of the next chapter, or of this one, or of the one before. */
    fun chapter(by: Int) = act { val n = _now.value ?: return@act; move { AudioRules.beside(n.chapters, it, by) } }
    fun stopAfter(what: StopAfter) = act { _now.value = _now.value?.copy(stopAfter = what); stopAt = 0; stopLeft = null; arm() }
    fun speed(speed: Float) = act { settings.update { it.copy(listening = it.listening.copy(speed = speed)) }; exo?.playbackParameters = PlaybackParameters(speed); arm() }
    /** [shown]: what she was asked about. If it's another place by now, she's asked again. */
    fun answer(shown: ServerListening, there: Boolean) = act {
        val n = _now.value?.takeIf { it.question == shown } ?: return@act
        val s = listening.answer(n.itemId, shown, there) ?: return@act // Not saved: the question stays.
        _now.value = n.copy(question = null, at = silentAt(s, n))
        if (s.status != ReadStatus.FINISHED) resume() // That's what she had come for.
    }
    /** She has seen that it's over, or closes it. */
    fun close() = act { silenceNow() }

    /** The reader already showed this finish. A newer play or finish belongs to its own screen. */
    suspend fun dismissFinished(shown: Playing): Boolean = withContext(Dispatchers.Main.immediate) {
        doing.withLock {
            if (!shown.ended || _now.value !== shown) return@withLock false
            silenceNow()
            true
        }
    }

    private fun act(block: suspend () -> Unit) { scope.launch(Dispatchers.Main.immediate) { doing.withLock { try { block() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; SrLog.w("voice", "it didn't work", e) } } } }

    override suspend fun silence(itemId: String?) = withContext(Dispatchers.Main) { doing.withLock { if (itemId == null || isOn(itemId)) silenceNow() } }

    /** Keep the player lock through the mark. A headset resume cannot slip between
     * the final checkpoint and the status change. A failed checkpoint aborts the edit. */
    internal suspend fun beforeProgress(
        item: String?, expected: Long?, checkpoint: ProgressCheckpoint? = null, apply: suspend (Long?) -> Boolean,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        doing.withLock {
            val n = now.value
            if (item == null || n?.itemId != item) return@withLock apply(null)
            if (seeking != null || n.on && revision != expected) return@withLock false
            val drained = if (n.on) {
                exo?.pause()
                val saved = write(item, position(), checkpoint)
                // Do not let sync promote the checkpoint between the pause and the mark.
                halt(reports = false, send = false)
                if (saved != Saved.YES) {
                    listening.send(item)
                    return@withLock false
                }
                revision
            } else null
            silenceNow()
            try { apply(drained) } finally { if (drained != null) listening.send(item) }
        }
    }

    /** On the device: how loud, from 0 to 10. The Go 7 has no volume buttons left while a book is open. */
    private val manager by lazy { context.getSystemService(AudioManager::class.java) }
    fun volume(): Int = Math.round(manager.getStreamVolume(AudioManager.STREAM_MUSIC) * 10f / manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
    fun louder(by: Int): Int { manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (by > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0); return volume() }

    // ---- playing ----

    /** Which recording she heard last, for a headset button when nothing is open. */
    suspend fun last(): Boolean = doing.withLock {
        if (_now.value != null) return@withLock true
        val key = accounts.current()?.key ?: return@withLock false
        val item = dao.states(key).filter { it.lastListenedAt != null }.maxByOrNull { it.lastListenedAt!! }?.itemId ?: return@withLock false
        dao.recording(key, item)?.let { open(it) }
        _now.value != null
    }

    private suspend fun start(bookId: Long) {
        val key = accounts.current()?.key ?: return
        val r = dao.recordingOf(key, bookId) ?: return
        if (!isOn(r.itemId)) { silenceNow(); open(r) } else if (_now.value?.on == true) return
        // Another device may have gone on. A second for the answer, as with a page; a later one is asked about when she pauses.
        val asked = scope.launch { try { listening.ask(r.itemId) } catch (e: ServerException) { SrLog.w("voice", "started without the server: ${e.message}") } }
        withContext(Dispatchers.Default) { withTimeoutOrNull(1_000) { asked.join() } }
        val s = listening.state(key, r.itemId)
        _now.value = _now.value?.let { it.copy(at = ListeningRules.begin(s, it.length), question = s.conflict, ended = false) }
        if (s.conflict == null) resume(asks = true)
        scope.launch(Dispatchers.IO) {
            store.leaveOnly(r.itemId)
        }
    }

    private suspend fun open(r: RecordingEntity) {
        readingAhead = false
        playbackKey = r.accountKey
        val s = listening.state(r.accountKey, r.itemId)
        val book = library.book(r.accountKey, r.bookId)
        files = AudioText.files(r.files)
        loaded = false
        _now.value = Playing(r.itemId, r.bookId, book?.title ?: r.title, (book?.authors ?: r.authors).lines().filter { it.isNotEmpty() }, r.narrators.lines().filter { it.isNotEmpty() },
            r.coverFile ?: book?.coverFile, AudioText.chapters(r.chapters), r.seconds, ListeningRules.begin(s, r.seconds), question = s.conflict)
        // Its ebook may have turned up just now, or the recording may be gone. Whoever changes that looks at [isOn] under the same lock.
        listening.locked(r.itemId) { dao.recording(r.accountKey, r.itemId)?.bookId }.let { id -> _now.value = if (id == null) null else _now.value?.copy(bookId = id) }
        if (_now.value == null) return // It has just gone from the server.
        // While it's silent, the place may still move: her phone's arrives, or a question about it. What she sees is what counts.
        asking?.cancel()
        asking = scope.launch(Dispatchers.Main) {
            dao.observeState(r.accountKey, r.itemId).map { it?.toState() }.distinctUntilChanged().collect { act {
                val n = _now.value?.takeIf { !it.on && it.itemId == r.itemId } ?: return@act
                val s = listening.state(r.accountKey, r.itemId)
                _now.value = n.copy(question = s.conflict, at = silentAt(s, n))
            } }
        }
    }
    private var asking: Job? = null

    /** Where it is while it's silent. */
    private fun silentAt(s: ListeningState, n: Playing) =
        if (n.ended || loaded && s.status == ReadStatus.FINISHED && ListeningRules.isEnd(s.seconds ?: 0.0, n.length))
            n.length else ListeningRules.begin(s, n.length)

    /** [asks]: when another device is elsewhere and she doesn't know yet, she's asked first. Not through a headset. */
    private suspend fun resume(asks: Boolean = false) {
        val n = _now.value ?: return
        if (seeking != null) return
        val key = accounts.current()?.key ?: return
        if (n.itemId.isFolderAudio && dao.recording(key, n.itemId)?.audio != DownloadState.READY) {
            _now.value = n.copy(trouble = VoiceTrouble.FOLDER)
            return
        }
        val start = listening.started(n.itemId, n.length) ?: return // From here on, no other place is just taken.
        var plays = false
        try {
            if (asks && start.state.conflict != null && n.question == null) { _now.value = n.copy(question = start.state.conflict); return }
            plays = play(n, key, start)
        } finally { if (!plays) listening.playing = null }
    }

    private suspend fun play(n: Playing, key: String, start: ListeningSync.Start): Boolean {
        val at = start.at
        revision = start.state.localRevision
        val p = player()
        if (!loaded) { p.setMediaItems(items(n) ?: return false); p.playbackParameters = PlaybackParameters(settings.listening().speed) }
        // Not if it's there already: every jump costs a moment of silence.
        if (!loaded || p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED || abs(position() - at) > .5) jump(at)
        loaded = true
        // Wi-Fi has to stay awake until all of it is here.
        val here = dao.recording(key, n.itemId)?.audio == DownloadState.READY
        (p as? ExoPlayer)?.setWakeMode(if (here || n.itemId.isFolderAudio) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        if (settings.listening().asleep) asleep.begin() else asleep.end()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        readingAhead = false
        _now.value = n.copy(at = at, on = true, trouble = null, ended = false)
        p.play()
        sentAt = System.currentTimeMillis()
        try { context.startService(Intent(context, PlayService::class.java)) } catch (e: IllegalStateException) { SrLog.w("voice", "the service didn't start: ${e.message}") } // From a headset it's running already.
        tick()
        arm()
        ahead(n.itemId, at, first = true)
        return true
    }

    private var reading: Job? = null
    /** What it needs for the next hour, in case the network goes: then the device sleeps, or she leaves the house. */
    private fun ahead(itemId: String, at: Double, first: Boolean) {
        if (itemId.isFolderAudio || reading?.isActive == true) return
        reading = scope.launch(Dispatchers.IO) {
            if (first) { delay(5_000); if (settings.listening().auto != AutoAudio.OFF) store.apply(itemId) } // The first seconds belong to the player.
            store.readAhead(itemId, at)
        }
    }

    private suspend fun items(n: Playing): List<MediaItem>? {
        val her = if (n.itemId.isFolderAudio) null else absAccounts.current() ?: return null
        val about = MediaMetadata.Builder().setTitle(n.title).setArtist(n.authors.joinToString(", ")).setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .apply { n.cover?.let { setArtworkUri(Uri.fromFile(File(it))) } }.build()
        return files.map { f -> store.place(her, n.itemId, f).let { MediaItem.Builder().setMediaId("${n.itemId}/${f.ino}").setUri(it.uri).setCustomCacheKey(it.key).setMediaMetadata(about).build() } }
    }

    /** [reports]: the last second still has to be saved. Otherwise the saved place stands, and the player goes there the next time it starts. */
    private suspend fun halt(reports: Boolean = true, send: Boolean = true) {
        val n = _now.value ?: return
        exo?.pause()
        ticking?.cancel(); hold()
        if (n.on && reports && seeking == null) report()
        readingAhead = false
        seeking = null
        listening.playing = null
        asleep.end()
        val s = accounts.current()?.key?.let { listening.state(it, n.itemId) }
        _now.value = _now.value?.copy(on = false, question = s?.conflict, at = s?.let { silentAt(it, n) } ?: n.at)
        if (n.on && send) listening.send(n.itemId)
    }

    /** She goes to another place, playing or not. [to]: from the second she's at. Null: there's nothing there. */
    private suspend fun move(to: (Double) -> Double?) {
        val n = _now.value ?: return
        /** Null: nowhere to go. On from the credits would lead back, and take the end back with it. */
        fun target(from: Double): Double? { val want = to(from) ?: return null; val at = want.coerceIn(0.0, ListeningRules.lastJump(n.length)); return at.takeIf { want <= from || at > from } }
        if (n.itemId.isFolderAudio) {
            if (n.trouble != null || !loaded) return
            val key = accounts.current()?.key ?: return
            if (dao.recording(key, n.itemId)?.audio != DownloadState.READY) return lost(n.itemId)
            val silent = if (n.on) null else listening.state(key, n.itemId)
            val at = target(seeking?.at ?: silent?.let { silentAt(it, n) } ?: position()) ?: return
            val pending = Seek(n.itemId, at, silent?.localRevision ?: revision)
            seeking = pending
            jump(at)
            // A jump within the buffer doesn't necessarily produce a new READY callback.
            if (exo?.playbackState == Player.STATE_READY) reached(pending)
            return
        }
        if (n.on) {
            val at = target(position()) ?: return
            if (!save(n.itemId, at)) return halt(reports = false)
            readingAhead = false
            if (loaded) jump(at)
            _now.value = _now.value?.copy(at = at, ended = false)
            tick(); arm(); reading?.cancel(); ahead(n.itemId, at, first = true)
            return
        }
        // Silent, the saved place is the one she sees and moves from. Her phone may have changed it since it was paused.
        val key = accounts.current()?.key ?: return
        repeat(3) {
            val s = listening.state(key, n.itemId)
            val at = target(silentAt(s, n)) ?: return
            val after = listening.heard(n.itemId, at, s.localRevision) ?: return@repeat
            revision = after.localRevision
            if (loaded) jump(at)
            _now.value = _now.value?.copy(at = at, ended = false)
            return listening.send(n.itemId)
        }
    }

    private suspend fun reached(pending: Seek) {
        if (seeking !== pending || currentItem() != pending.item || exo?.playbackState != Player.STATE_READY) return
        seeking = null
        val after = listening.heard(pending.item, pending.at, pending.revision) ?: return halt(reports = false)
        revision = after.localRevision
        readingAhead = false
        _now.value = _now.value?.copy(at = pending.at, ended = false)
        if (_now.value?.on == true) { tick(); arm() }
    }

    private fun jump(at: Double) {
        val i = files.indexOfLast { it.start <= at + .001 }.coerceAtLeast(0)
        exo?.seekTo(i, ((at - files[i].start) * 1000).toLong())
    }

    /** In the whole recording, whatever file it's in. */
    private fun position(): Double {
        val p = exo
        if (p == null || !loaded || files.isEmpty() || seeking != null) return _now.value?.at ?: 0.0
        return files[p.currentMediaItemIndex.coerceIn(files.indices)].start + p.currentPosition.coerceAtLeast(0) / 1000.0
    }

    /** Saves where the voice is. False when that didn't count: something else has changed the place, so the voice stops. */
    private suspend fun report(at: Double = position()): Boolean {
        val n = _now.value ?: return false
        if (!save(n.itemId, at)) return false
        _now.value = _now.value?.copy(at = at)
        return true
    }

    /** LATER: something else has changed the place, and that one counts. FAILED: a full disk, say. */
    private enum class Saved { YES, LATER, FAILED }
    private suspend fun write(itemId: String, at: Double, checkpoint: ProgressCheckpoint? = null): Saved {
        val s = try { listening.heard(itemId, at, revision, checkpoint) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; SrLog.w("voice", "its place wasn't saved", e); return Saved.FAILED }
        if (s == null) { SrLog.i("voice", "its place was changed by something else"); return Saved.LATER }
        revision = s.localRevision
        return Saved.YES
    }
    /** False when the place isn't the voice's any more. If it only couldn't be saved, the voice goes on, and the next time tries again. */
    private suspend fun save(itemId: String, at: Double) = write(itemId, at) != Saved.LATER

    /** The end was heard. It's only over once that's saved, for the book too. */
    private suspend fun over() {
        val n = _now.value?.takeIf { it.on } ?: return
        when (write(n.itemId, n.length)) {
            // The file may be shorter than the server says. Its own last second would take the end back.
            Saved.YES -> { halt(reports = false); _now.value = _now.value?.copy(ended = true, at = n.length) }
            Saved.LATER -> halt(reports = false)
            Saved.FAILED -> { ticking?.cancel(); ticking = scope.launch(Dispatchers.Main) { delay(TICK); act { over() } } }
        }
    }

    /** Every 10 seconds it saves where it is, and every 5 minutes it tells the server. */
    private fun tick() {
        ticking?.cancel()
        ticking = scope.launch(Dispatchers.Main) {
            while (true) {
                delay(TICK)
                if (exo?.isPlaying != true) continue
                doing.withLock {
                    if (_now.value?.on != true) return@launch
                    if (seeking != null) return@withLock
                    if (!report()) { act { halt(reports = false) }; return@launch } // Not here: it ends this.
                    if (System.currentTimeMillis() - sentAt >= SEND) { sentAt = System.currentTimeMillis(); _now.value?.let { listening.send(it.itemId); ahead(it.itemId, it.at, first = false) } }
                }
            }
        }
    }

    // ---- stop after ----

    private var stopAt = 0L // On the clock that doesn't jump.
    /** What's left of it while it's silent. She asked for so many minutes of listening. */
    private var stopLeft: Long? = null
    private fun hold() { stopping?.cancel(); if (stopAt > 0) { stopLeft = (stopAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0); stopAt = 0 } }

    private fun arm() {
        stopping?.cancel()
        val n = _now.value?.takeIf { it.on } ?: return
        val what = n.stopAfter
        if (what.minutes == null) { stopAt = 0; stopLeft = null } else if (stopAt == 0L) { stopAt = android.os.SystemClock.elapsedRealtime() + (stopLeft ?: (what.minutes * 60_000L)); stopLeft = null }
        if (what == StopAfter.NEVER) return
        // Fixed now: a moment later than its end, she'd be in the next chapter.
        val end = position().let { it + AudioRules.left(n.chapters, it, n.length) }
        stopping = scope.launch(Dispatchers.Main) {
            while (true) {
                val left = if (what.minutes != null) stopAt - android.os.SystemClock.elapsedRealtime()
                    else ((end - position()) * 1000 / (exo?.playbackParameters?.speed ?: 1f)).toLong()
                // Looked at again on the way: a slow server makes it later.
                if (left <= 120) break
                delay(if (left > TICK) TICK else left)
            }
            stopping = null // [halt] stops that one, and this has to finish.
            doing.withLock { halt(); stopAt = 0; stopLeft = null; _now.value = _now.value?.copy(stopAfter = StopAfter.NEVER) }
        }
    }

    // ---- the player ----

    private fun player(): Player = exo ?: newPlayer().also { it.addListener(watch); exo = it }

    /** Delayed callbacks for a retired playlist must never affect its replacement. */
    private fun currentItem(): String? = _now.value?.itemId?.takeIf { item ->
        exo?.currentMediaItem?.mediaId?.startsWith("$item/") == true
    }

    private val watch = object : Player.Listener {
        /** Another app took over, or the headset was pulled out. */
        override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) {
            if (!on && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) pause()
        }

        override fun onPlaybackStateChanged(state: Int) {
            val item = currentItem() ?: return
            if (state == Player.STATE_READY) seeking?.let { pending -> act { reached(pending) } }
            if (state == Player.STATE_ENDED && loaded) act {
                if (item != currentItem() || !loaded || exo?.playbackState != Player.STATE_ENDED) return@act
                // Variable-rate MP3 metadata can overestimate length. Premature EOF in a verified
                // track is an I/O error. A clean end of the last decoded track is conclusive.
                if (item.isFolderAudio && (seeking != null || exo?.currentMediaItemIndex != files.lastIndex)) lost(item)
                else over()
            }
        }

        override fun onPlayerError(e: PlaybackException) {
            val item = currentItem() ?: return
            val why = generateSequence<Throwable>(e) { it.cause }.toList()
            val failure = why.filterIsInstance<AudioUnavailable>().firstOrNull()
            val trouble = pagehoundTrouble(e) ?: when {
                item.isFolderAudio && (e.errorCode in 2000..2999 || failure != null) -> VoiceTrouble.FOLDER
                why.any { it is RefusedException } -> VoiceTrouble.SIGN_IN_AGAIN
                why.any { it is HttpDataSource.InvalidResponseCodeException && it.responseCode in listOf(404, 410) } || e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> VoiceTrouble.GONE
                e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> VoiceTrouble.OTHER // It may be starting up.
                e.errorCode in 2000..2999 -> VoiceTrouble.OFFLINE
                e.errorCode in 3000..4999 -> VoiceTrouble.FORMAT
                else -> VoiceTrouble.OTHER
            }
            SrLog.w("voice", "$trouble: ${e.errorCodeName}", e.cause.takeUnless { item.isFolderAudio })
            act {
                if (_now.value?.itemId != item) return@act
                if (trouble == VoiceTrouble.FOLDER) lost(item, failure?.current ?: { true })
                else { halt(reports = !item.isFolderAudio); loaded = false; _now.value = _now.value?.copy(trouble = trouble) }
            }
        }

        /** A file without a sound this device knows plays on in silence. */
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            val item = currentItem() ?: return
            if (!tracks.isEmpty && tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO } && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)) act {
                if (currentItem() != item) return@act
                halt(reports = !item.isFolderAudio)
                loaded = false
                _now.value = _now.value?.copy(trouble = VoiceTrouble.FORMAT)
            }
        }
    }

    private suspend fun lost(item: String, current: () -> Boolean = { true }) {
        halt(reports = false)
        loaded = false
        playbackKey?.let { store.unavailable(it, item, current) }
        _now.value = _now.value?.copy(trouble = if (current()) VoiceTrouble.FOLDER else null)
    }

    private suspend fun silenceNow() {
        if (_now.value?.on == true) halt()
        seeking = null
        ticking?.cancel(); stopping?.cancel(); reading?.cancel(); asking?.cancel(); stopAt = 0; stopLeft = null
        exo?.run { stop(); clearMediaItems() }
        loaded = false
        listening.playing = null
        _now.value = null
        playbackKey = null
        context.stopService(Intent(context, PlayService::class.java))
    }

    /** The service is gone. Once nothing plays, nobody needs the player for now. She may just be going from one book to the next. */
    internal fun released() = act { if (_now.value?.on != true) { exo?.release(); exo = null; loaded = false; seeking = null } }

    /** What the service shows to headsets and to the system. What they ask for goes the same way as what she taps. */
    internal fun forSession(): Player = object : ForwardingPlayer(player()) {
        private val extra = intArrayOf(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_BACK, COMMAND_SEEK_FORWARD, COMMAND_PLAY_PAUSE)
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().addAll(*extra).build()
        override fun isCommandAvailable(command: Int) = command in extra || super.isCommandAvailable(command)
        /** While it plays the player still hears of it: another app may have silenced it for a moment. */
        override fun play() { act { if (_now.value?.on == true) exo?.play() else resume() } }
        override fun pause() { this@Voice.pause() }
        override fun setPlayWhenReady(on: Boolean) { if (on) play() else pause() }
        override fun stop() { pause() }
        override fun seekBack() = step(-1)
        override fun seekForward() = step(1)
        override fun seekToNext() = step(1)
        override fun seekToPrevious() = step(-1)
        override fun seekToNextMediaItem() = step(1)
        override fun seekToPreviousMediaItem() = step(-1)
        override fun seekTo(ms: Long) { files.getOrNull(currentMediaItemIndex)?.let { goTo(it.start + ms / 1000.0) } }
        override fun seekTo(i: Int, ms: Long) { files.getOrNull(i)?.let { goTo(it.start + ms.coerceAtLeast(0) / 1000.0) } }
        // The saved place decides what's played and from where. After a headset wakes us, Media3 would set both itself.
        override fun setMediaItems(items: List<MediaItem>) {}
        override fun setMediaItems(items: List<MediaItem>, reset: Boolean) {}
        override fun setMediaItems(items: List<MediaItem>, i: Int, ms: Long) {}
        override fun prepare() {}
    }

    /** A headset's next and previous: like her skip buttons, because that's what hands-free means in a book. */
    private fun step(by: Int) { act { val skip = settings.listening().skip; move { it + by * skip } } }

    companion object {
        private const val TICK = 10_000L
        private const val SEND = 5 * 60_000L

        private fun exoPlayer(context: Context, store: AudioStore): Player = ExoPlayer.Builder(context, DefaultMediaSourceFactory(store.source()))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true).build()

        /** Is the same recording still in the player? For whoever only needs to know that. */
        fun StateFlow<Playing?>.itemId() = map { it?.itemId }.distinctUntilChanged()
    }
}
