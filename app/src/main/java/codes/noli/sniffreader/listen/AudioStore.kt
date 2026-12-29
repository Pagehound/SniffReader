package codes.noli.sniffreader.listen

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import codes.noli.sniffreader.BuildConfig
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.Sounds
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.account.AbsAccount
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.pagehound.NativeMedia
import codes.noli.sniffreader.data.pagehound.PagehoundError
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.RefusedException
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AudioDownloads
import codes.noli.sniffreader.domain.AudioFacts
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.AutoAudio
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.coroutines.resume

enum class AudioResult { READY, RETRY, FAILED, DROPPED }

/**
 * The audio on the device: one place that the player, the downloads and the ear all read and fill, so nothing is fetched
 * twice and listening starts at once. It never empties itself.
 *
 * What isn't on the device plays from the server. A recording that's READY or on its way stays: she asked for it, or the
 * setting did. Of any other one there's at most what was just played and the hour after it, and that goes when she
 * listens to another book.
 */
@OptIn(UnstableApi::class)
class AudioStore(
    private val context: Context,
    private val folder: File,
    private val dao: AudioDao,
    private val abs: AbsClient,
    private val accounts: AccountStore,
    private val absAccounts: AbsAccountStore,
    private val files: LibraryFiles,
    private val library: LibraryDao,
    private val work: WorkQueue,
    private val setting: suspend () -> AutoAudio,
) : Sounds {
    var native: NativeMedia? = null
    val index = codes.noli.sniffreader.data.folder.AudioIndex(context)
    private val cache by lazy { SimpleCache(folder, NoOpCacheEvictor(), StandaloneDatabaseProvider(context)) }
    private val internet by lazy { OkHttpDataSource.Factory(abs.signedIn) }

    /** Files are known by account, recording, file and size, not by an address. */
    private fun key(her: AbsAccount, itemId: String, f: AudioFile) =
        if (itemId.startsWith("ph:")) NativeMedia.key(itemId, f) else "${her.key}|$itemId|${f.ino}|${f.size}"

    /**
     * For the player: reads what's here, and the rest from the server. It keeps nothing itself. It opens a file to its
     * end, and would hold all of it locked: whatever [readAhead] and the downloads get for that file would be thrown away.
     */
    fun source(): DataSource.Factory = DataSource.Factory {
        FolderSource(index) { HostedSource() }
    }

    fun folderSource(): DataSource.Factory = DataSource.Factory { FolderSource(index) { throw codes.noli.sniffreader.data.folder.AudioUnavailable() } }

    suspend fun unavailable(key: String, itemId: String, current: () -> Boolean) {
        if (itemId.isFolderAudio && accounts.current()?.key == key) dao.markUnavailable(key, itemId, current)
    }

    /** The ear opens only the pieces it needs, under the player's same grant. */
    fun ear(): DataSource.Factory = DataSource.Factory { HostedSource(ear = true) }

    /** Only what's here. There's no server behind it, so a recording that was just removed isn't fetched again. */
    fun here(): DataSource.Factory = DataSource.Factory { HostedSource(offline = true) }

    private fun disk() = CacheDataSource.Factory().setCache(cache).setCacheWriteDataSinkFactory(null)

    /** Decide at open, before even looking in SimpleCache. A playlist can outlive its grant. */
    private inner class HostedSource(private val offline: Boolean = false, private val ear: Boolean = false) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var source: DataSource? = null
        private var endUri: Uri? = null

        private suspend fun choose(spec: DataSpec): Pair<DataSource, Long?> {
            val media = native
            if (spec.uri.scheme == PAGEHOUND) {
                val track = media?.audio(spec) ?: throw PagehoundError(401)
                if (!track.download) {
                    if (offline) throw PagehoundError(403)
                    return track.upstream().createDataSource() to null
                }
                return disk().apply { if (!offline) setUpstreamDataSourceFactory(track.upstream()) }.createDataSource() to track.size
            }
            // Old recordings can be heard from their original cache. Never contact the former host.
            if (media != null || !BuildConfig.DEBUG || offline) {
                if (spec.key?.startsWith("pagehound:") == true) throw PagehoundError(403)
                val size = if (spec.uri.scheme == OFFLINE) spec.uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } else null
                return disk().createDataSource() to size
            }
            return CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(internet).apply {
                if (!ear || !files.hasSpace()) setCacheWriteDataSinkFactory(null)
            }.createDataSource() to null
        }

        override fun open(dataSpec: DataSpec): Long {
            val (selected, size) = runBlocking { choose(dataSpec) }
            // CacheWriter saves bounded ranges. Media3 may not know the file length, so an open-ended
            // read would ask the upstream for another span after the very last cached byte.
            val request = if (size == null) dataSpec else {
                val left = size - dataSpec.position
                if (left < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                if (left == 0L) { endUri = dataSpec.uri; return 0L }
                if (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > left) dataSpec.subrange(0, left) else dataSpec
            }
            source = selected
            listeners.forEach(selected::addTransferListener)
            return selected.open(request)
        }

        override fun addTransferListener(listener: TransferListener) { listeners += listener; source?.addTransferListener(listener) }
        override fun getUri() = source?.uri ?: endUri
        override fun getResponseHeaders() = source?.responseHeaders.orEmpty()
        override fun read(buffer: ByteArray, offset: Int, length: Int) = source?.read(buffer, offset, length)
            ?: if (length == 0) 0 else C.RESULT_END_OF_INPUT
        override fun close() { try { source?.close() } finally { source = null; endUri = null } }
    }

    /** Where a file is, and what it's called in here. */
    class Place(val uri: Uri, val key: String)
    fun place(her: AbsAccount?, itemId: String, f: AudioFile): Place {
        if (itemId.isFolderAudio) return Place(Uri.parse("${FolderSource.SCHEME}://track/${f.ino}"), f.ino)
        requireNotNull(her)
        if (itemId.startsWith("ph:")) return Place(Uri.parse("$PAGEHOUND://track/${f.ino}/$itemId"), key(her, itemId, f))
        if (native != null || !BuildConfig.DEBUG) return Place(Uri.parse("$OFFLINE://track/${f.size}"), key(her, itemId, f))
        return Place(Uri.parse(abs.file(her, itemId, f.ino)), key(her, itemId, f))
    }

    private fun isHere(her: AbsAccount, r: RecordingEntity) = r.files.isNotBlank() && AudioText.files(r.files).all { f -> f.size > 0 && cache.isCached(key(her, r.itemId, f), 0, f.size) }
    private fun cached(her: AbsAccount?, itemId: String, f: AudioFile) =
        if (her == null || f.size <= 0) 0L else cache.getCachedBytes(key(her, itemId, f), 0, f.size)

    private fun cachedTrack(key: String, size: Long) = DataSourceInputStream(disk().createDataSource(),
        DataSpec.Builder().setUri(Uri.EMPTY).setKey(key).setLength(size).build())

    /** For the migration preview. A missing span is never fetched, including during a read. */
    suspend fun legacyTrack(r: RecordingEntity, index: Int): InputStream? = withContext(Dispatchers.IO) {
        if (r.itemId.isFolderAudio || r.itemId.startsWith("ph:") || accounts.current()?.key != r.accountKey ||
            dao.recording(r.accountKey, r.itemId)?.files != r.files) return@withContext null
        val her = absAccounts.current() ?: return@withContext null
        val f = AudioText.files(r.files).getOrNull(index) ?: return@withContext null
        val key = key(her, r.itemId, f)
        if (f.size > 0 && cache.isCached(key, 0, f.size)) cachedTrack(key, f.size) else null
    }

    /** A cheap replacement check between full content checks. Include every span in track order. */
    private suspend fun stamp(r: RecordingEntity, state: DownloadState): String? {
        if (native?.allowed(r) != true) return null
        val row = dao.recording(r.accountKey, r.itemId) ?: return null
        if (row.files != r.files || row.audio != state) return null
        val parts = mutableListOf(r.files)
        for (f in AudioText.files(r.files)) {
            val key = NativeMedia.key(r.itemId, f)
            if (!cache.isCached(key, 0, f.size)) return null
            for (span in cache.getCachedSpans(key)) {
                val file = span.file ?: return null
                if (file.length() != span.length) return null
                parts += "${file.name}:${span.position}:${span.length}:${file.lastModified()}"
            }
        }
        return NativeMedia.generation(parts)
    }

    suspend fun nativeStamp(r: RecordingEntity): String? = withContext(Dispatchers.IO) { stamp(r, DownloadState.READY) }
    suspend fun verifiedNative(r: RecordingEntity): String? = withContext(Dispatchers.IO) { verify(r, DownloadState.READY) }

    private suspend fun verify(r: RecordingEntity, state: DownloadState): String? {
        val before = stamp(r, state) ?: return null
        val context = currentCoroutineContext()
        for (f in AudioText.files(r.files)) {
            val key = NativeMedia.key(r.itemId, f)
            val hash = try { cachedTrack(key, f.size).use { NativeMedia.digest(f.size, it) { context.ensureActive() } } }
                catch (_: IOException) { return null }
            if (hash != f.ino.substringAfterLast('.')) {
                if (state == DownloadState.WAITING) cache.removeResource(key)
                return null
            }
        }
        return before.takeIf { stamp(r, state) == before }
    }

    private suspend fun canDownload(r: RecordingEntity) = native?.allowed(r) ?: BuildConfig.DEBUG

    // ---- what she does ----

    /** Get audiobook. */
    suspend fun get(itemId: String) = withContext(Dispatchers.IO + NonCancellable) { arranging.withLock {
        if (itemId.isFolderAudio) return@withLock
        val account = accounts.current() ?: return@withLock
        val r = dao.recording(account.key, itemId) ?: return@withLock
        if (!canDownload(r)) return@withLock
        dao.setChoice(account.key, itemId, Choice.WANTED, if (r.audio == DownloadState.READY) r.audio else DownloadState.WAITING)
        if (r.audio != DownloadState.READY) work.downloadAudio(account.key)
    } }

    /** Remove audiobook. It doesn't come back by itself. Her place and everything else about it stay. The voice has to be silent before. */
    suspend fun remove(itemId: String) = withContext(Dispatchers.IO + NonCancellable) { arranging.withLock {
        if (itemId.isFolderAudio) return@withLock
        val account = accounts.current() ?: return@withLock
        dao.setChoice(account.key, itemId, Choice.REMOVED, DownloadState.ABSENT)
        stop(itemId)
        empty(itemId)
    } }

    /** Another book is played now: what was only fetched for playing the last one goes. */
    suspend fun leaveOnly(itemId: String) = withContext(Dispatchers.IO) {
        val account = accounts.current() ?: return@withContext
        for (r in dao.recordings(account.key)) if (!r.itemId.isFolderAudio && r.itemId != itemId && r.audio == DownloadState.ABSENT) empty(r.itemId)
    }

    private fun empty(itemId: String) { for (k in cache.keys.filter { "|$itemId|" in it }) cache.removeResource(k) }

    // ---- automatic downloads ----

    private suspend fun facts(accountKey: String): List<AudioFacts> {
        val allowed = native?.downloadable(accountKey)
        if (allowed?.isEmpty() == true || allowed == null && !BuildConfig.DEBUG) return emptyList()
        val names = SeriesNames(library.series(accountKey).associate { it.seriesId to it.name })
        val books = library.books(accountKey).associateBy { it.bookId }
        val states = dao.states(accountKey).associateBy { it.itemId }
        val her = absAccounts.current()
        /** What's still to come. */
        fun missing(r: RecordingEntity) = AudioText.files(r.files).sumOf { f -> f.size - cached(her, r.itemId, f) }
        return dao.recordings(accountKey).filter { !it.itemId.isFolderAudio && (allowed == null || it.itemId in allowed) }.map { r ->
            val s = states[r.itemId]?.toState() ?: ListeningState()
            AudioFacts(r.itemId, books[r.bookId]?.let { names.idOf(it.seriesId, it.ownSeries, r.series) }, r.choice, r.audio == DownloadState.READY, s.status == ReadStatus.READING && (s.seconds ?: 0.0) > 0, s.isDone,
                missing(r), s.lastListenedAt ?: 0, r.addedAt)
        }
    }

    /** What the setting and her own choices ask for. What's here already is never removed by it. [playing]: what's fetched for that one stays. */
    suspend fun apply(playing: String? = null) = withContext(Dispatchers.IO) { arranging.withLock {
        val key = accounts.current()?.key ?: return@withLock
        val all = facts(key)
        val wanted = AudioDownloads.plan(all, setting(), files.free()).map { it.itemId }.toSet()
        var waiting = false
        for (r in dao.recordings(key)) when {
            r.itemId.isFolderAudio -> continue
            native != null && !r.itemId.startsWith("ph:") -> continue
            r.audio == DownloadState.READY -> {}
            r.itemId in wanted -> { if (r.audio != DownloadState.WAITING) dao.setAudio(key, r.itemId, DownloadState.WAITING); waiting = true }
            r.audio != DownloadState.ABSENT -> { dao.setAudio(key, r.itemId, DownloadState.ABSENT); stop(r.itemId); if (r.itemId != playing) empty(r.itemId) }
        }
        if (waiting) work.downloadAudio(key)
    } }
    /** A plan and what she asks for herself, one after the other. Never taken inside a transaction. */
    private val arranging = Mutex()

    // ---- downloads ----

    /** Only a whole-book download appears here. Streaming and analysis can fill the same cache independently. */
    private inner class Transfer(val her: AbsAccount, val recording: RecordingEntity) {
        var verifiedStamp: String? = null
        val tracks = AudioText.files(recording.files)
        val saved = tracks.map { cached(her, recording.itemId, it) }
        val initial = AudioDownload(recording.accountKey, recording.itemId, saved.sum(),
            if (tracks.all { it.size > 0 }) tracks.sumOf { it.size } else 0L, active = true)
        val progress = MutableStateFlow(initial)
    }

    private val active = MutableStateFlow<Transfer?>(null)

    /** Give the e-ink screen at most one update a second. A change of book or a stop is immediate. */
    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    val downloading: Flow<AudioDownload?> = active.transformLatest { transfer ->
        if (transfer == null) emit(null)
        else transfer.progress.collect { emit(it); delay(1_000) }
    }

    /** Reopen a queued or interrupted download, even after a restart. No progress writes to the library. */
    suspend fun saved(accountKey: String, itemId: String): AudioDownload? = withContext(Dispatchers.IO) {
        if (itemId.isFolderAudio) return@withContext null
        val her = absAccounts.current() ?: return@withContext null
        val r = dao.recording(accountKey, itemId) ?: return@withContext null
        if (!canDownload(r)) return@withContext null
        Transfer(her, r).initial.copy(active = false)
    }

    /** Cancellation covers both the read-ahead writer and an explicit download of the same recording. */
    private class Fetching(val itemId: String, val key: String, val writer: CacheWriter, val track: NativeMedia.Track?) {
        @Volatile var discard = false
        fun cancel(remove: Boolean) {
            if (remove) discard = true
            writer.cancel()
            track?.cancel()
        }
    }
    private val fetching = ConcurrentHashMap.newKeySet<Fetching>()
    private fun stop(itemId: String) { for (job in fetching) if (job.itemId == itemId) job.cancel(remove = true) }

    /** Gets every recording that waits for it, one after the other. What's here already isn't fetched again, however often this is cut off. */
    suspend fun download(accountKey: String, attempt: Int = 1): AudioResult = withContext(Dispatchers.IO) {
        var failed = false
        while (true) {
            val account = accounts.current()?.takeIf { it.key == accountKey } ?: return@withContext AudioResult.DROPPED
            val her = absAccounts.current() ?: return@withContext AudioResult.DROPPED
            val media = native
            if (media != null && media.audioGrant(accountKey)?.expired != false) return@withContext AudioResult.DROPPED
            val waiting = dao.recordings(account.key).filter { !it.itemId.isFolderAudio && it.audio == DownloadState.WAITING &&
                (media == null || it.itemId.startsWith("ph:")) }.associateBy { it.itemId }
            // In the order of the plan. Everything she asked for is in it.
            val next = AudioDownloads.plan(facts(account.key), setting(), files.free()).firstNotNullOfOrNull { waiting[it.itemId] }
            if (next == null) {
                if (waiting.isNotEmpty()) apply(playing()) // Not wanted any more, or no room now: then they don't wait either.
                return@withContext if (failed) AudioResult.FAILED else AudioResult.READY
            }
            if (!canDownload(next)) return@withContext AudioResult.DROPPED
            // After a few tries she's told. The next sync starts over, and goes on where it was.
            val transfer = Transfer(her, next)
            active.value = transfer
            val fetched = try { fetch(transfer) } finally { active.compareAndSet(transfer, null) }
            val result = if (fetched == AudioResult.RETRY && attempt >= MAX_ATTEMPTS) AudioResult.FAILED else fetched
            SrLog.i("audio", "recording ${next.itemId.take(8)}: download $result")
            when (result) {
                AudioResult.READY, AudioResult.FAILED -> {
                    val state = if (result == AudioResult.READY) DownloadState.READY else DownloadState.FAILED
                    if (media != null) media.finish(next, state, transfer.verifiedStamp)
                    else dao.changeAudio(accountKey, next.itemId, DownloadState.WAITING, state)
                    if (result == AudioResult.READY) dao.clearTries(accountKey, next.itemId) else failed = true
                }
                // Cut off by her: then it isn't waiting any more, and the next one gets its turn.
                AudioResult.RETRY, AudioResult.DROPPED -> if (dao.recording(accountKey, next.itemId)?.audio == DownloadState.WAITING) return@withContext result
            }
            if (dao.recording(accountKey, next.itemId)?.audio == DownloadState.ABSENT) empty(next.itemId) // She has removed it in the meantime.
        }
        error("never") // The loop only ends with a result.
    }

    /**
     * About the next hour of what's playing, from [at] on. The Go 7 turns Wi-Fi off when it sleeps, and the voice mustn't
     * stop with it. Also for one that's on its way: its download begins at the front, and not on every network.
     */
    suspend fun readAhead(itemId: String, at: Double) = withContext(Dispatchers.IO) {
        if (itemId.isFolderAudio) return@withContext
        val account = accounts.current() ?: return@withContext
        val her = absAccounts.current() ?: return@withContext
        val r = dao.recording(account.key, itemId)?.takeIf { it.audio != DownloadState.READY } ?: return@withContext
        if (!canDownload(r)) return@withContext
        var left = AHEAD
        for (f in AudioText.files(r.files)) {
            if (f.start + f.seconds <= at || left <= 0 || f.size <= 0 || f.seconds <= 0) continue
            val from = ((at - f.start).coerceAtLeast(0.0))
            val seconds = minOf(left, f.seconds - from)
            left -= seconds
            // Audiobooks have the same bitrate throughout, so a time is a place in the file. A little earlier, to be sure.
            val first = ((from - 60).coerceAtLeast(0.0) / f.seconds * f.size).toLong()
            val length = (((from + seconds) / f.seconds * f.size).toLong() - first).coerceAtMost(f.size - first)
            val where = place(her, itemId, f)
            if (length <= 0 || cache.isCached(where.key, first, length)) continue
            if (!files.hasSpace()) return@withContext
            get(itemId, DataSpec.Builder().setUri(where.uri).setKey(where.key).setPosition(first).setLength(length).build())?.let { SrLog.i("audio", "reading ahead was cut off: ${it.javaClass.simpleName}"); return@withContext }
        }
    }

    /** Fills the cache with it. What went wrong, or null. Cancelling stops it at once. */
    private suspend fun get(itemId: String, what: DataSpec, progress: CacheWriter.ProgressListener? = null): Exception? {
        val media = native
        val track = try { media?.audio(what) } catch (e: IOException) { return e }
        val upstream = if (track != null) {
            if (!track.download) return PagehoundError(403)
            track.upstream(save = true)
        } else if (BuildConfig.DEBUG) internet else return PagehoundError(403)
        val writer = CacheWriter(CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream).createDataSource(), what, null, progress)
        val room = Room(writer)
        val job = Fetching(itemId, requireNotNull(what.key), writer, track)
        fetching.add(job)
        val trouble = try {
            suspendCancellableCoroutine { done ->
                done.invokeOnCancellation { job.cancel(remove = false) }
                thread(name = "audio-download") {
                    val failure = try { writer.cache(); null } catch (e: Exception) { e }
                    room.over = true
                    fetching.remove(job)
                    if (job.discard) cache.removeResource(job.key)
                    if (done.isActive) done.resume(failure)
                }
                room.start()
            }
        } finally {
            // A revoked grant or a replacement can arrive while the last cache span is being closed.
            if (media != null) withContext(NonCancellable) {
                val allowed = try { media.audio(what).download } catch (_: IOException) { false }
                if (!allowed) { job.cancel(remove = true); cache.removeResource(job.key) }
            }
        }
        return if (room.full) NoRoom() else trouble
    }
    private class NoRoom : IOException()

    private suspend fun fetch(transfer: Transfer): AudioResult {
        val her = transfer.her
        val r = transfer.recording
        var saved = transfer.initial.saved
        for ((index, f) in transfer.tracks.withIndex()) {
            val at = place(her, r.itemId, f)
            val otherTracks = saved - transfer.saved[index]
            if (f.size > 0 && cache.isCached(at.key, 0, f.size)) {
                saved = otherTracks + f.size
                continue
            }
            if (!files.hasSpace()) return AudioResult.FAILED
            // In pieces: each is locked while it's written, and what's read ahead mustn't be thrown away for the whole file.
            var trouble: Exception? = null
            for (from in 0 until f.size.coerceAtLeast(1) step PIECE) {
                val length = if (f.size > 0) minOf(PIECE, f.size - from) else C.LENGTH_UNSET.toLong()
                if (f.size > 0 && cache.isCached(at.key, from, length)) continue
                if (dao.recording(r.accountKey, r.itemId)?.audio != DownloadState.WAITING) return AudioResult.DROPPED // She has removed it between two of them.
                // CacheWriter counts bytes already present in this piece, including any fetched ahead.
                // Count everything outside it once, including later tracks and the rest of this file.
                val outside = if (f.size > 0) otherTracks + cached(her, r.itemId, f) - cache.getCachedBytes(at.key, from, length) else otherTracks
                val spec = DataSpec.Builder().setUri(at.uri).setKey(at.key).setPosition(from).setLength(length).build()
                trouble = get(r.itemId, spec) { _, inPiece, _ ->
                    transfer.progress.value = transfer.initial.copy(saved = outside + inPiece)
                }
                if (trouble != null) break
            }
            saved = otherTracks + cached(her, r.itemId, f)
            when (trouble) {
                null -> {}
                is NoRoom -> return AudioResult.FAILED
                is PagehoundError -> return when (trouble.code) {
                    401 -> AudioResult.DROPPED
                    403, 404 -> { empty(r.itemId); AudioResult.FAILED }
                    else -> AudioResult.RETRY
                }
                is HttpDataSource.InvalidResponseCodeException -> { SrLog.w("audio", "the server answered ${trouble.responseCode}"); return if (trouble.responseCode in 400..499) AudioResult.FAILED else AudioResult.RETRY }
                is IOException -> {
                    if (generateSequence<Throwable>(trouble) { it.cause }.any { it is RefusedException }) return AudioResult.DROPPED // It goes on once she has signed in again.
                    SrLog.w("audio", "download cut off: ${trouble.javaClass.simpleName}")
                    return if (files.hasSpace()) AudioResult.RETRY else AudioResult.FAILED
                }
                else -> { SrLog.w("audio", "download failed", trouble); return AudioResult.RETRY }
            }
        }
        // The size the server names is the one that counts. If what arrived is another one, the list is old.
        if (!isHere(her, r)) return AudioResult.RETRY
        if (native != null) transfer.verifiedStamp = verify(r, DownloadState.WAITING) ?: return AudioResult.RETRY
        return AudioResult.READY
    }

    /** Stops a download before the device is full. The voice can go on from the server then. */
    private inner class Room(private val writer: CacheWriter) {
        @Volatile var over = false
        @Volatile var full = false
        fun start() = thread(name = "audio-room", isDaemon = true) {
            while (!over) { Thread.sleep(2_000); if (!over && !files.hasSpace()) { full = true; writer.cancel(); return@thread } }
        }
    }

    // ---- for [Recordings] ----

    override suspend fun changed(old: RecordingEntity) = withContext(Dispatchers.IO) {
        if (old.itemId.isFolderAudio) return@withContext
        stop(old.itemId)
        empty(old.itemId)
        val now = dao.recording(old.accountKey, old.itemId) ?: return@withContext
        if (now.audio == DownloadState.READY) dao.setChoice(now.accountKey, now.itemId, Choice.WANTED, DownloadState.WAITING) // It was here, so it comes again.
    }

    override suspend fun tidy(accountKey: String) {
        withContext(Dispatchers.IO) {
            val account = accounts.current()?.takeIf { it.key == accountKey } ?: return@withContext
            val her = absAccounts.current() ?: return@withContext
            val media = native
            val binding = account.binding
            val permitted = media?.downloadable(accountKey)
            val all = dao.recordings(accountKey).filterNot { it.itemId.isFolderAudio }.filter { r ->
                if (permitted == null) return@filter true
                if (!r.itemId.startsWith("ph:")) return@filter false
                if (r.itemId in permitted) return@filter true
                stop(r.itemId)
                if (r.audio != DownloadState.ABSENT) dao.setAudio(accountKey, r.itemId, DownloadState.ABSENT)
                false
            }
            val known = all.flatMap { r -> AudioText.files(r.files).map { key(her, r.itemId, it) } }.toSet()
            fun obsolete(key: String) = key !in known && (media == null || key.startsWith("pagehound:$binding|"))
            for (job in fetching) if (obsolete(job.key)) job.cancel(remove = true)
            if (folder.exists()) for (k in cache.keys.toList()) if (obsolete(k)) cache.removeResource(k)
            for (r in all) if (r.audio == DownloadState.READY && !isHere(her, r)) dao.setChoice(accountKey, r.itemId, Choice.WANTED, DownloadState.WAITING)
        }
        apply(playing())
    }
    /** What the voice is on. Set by whoever makes both. */
    var playing: () -> String? = { null }

    suspend fun clearNative(binding: String) = withContext(Dispatchers.IO) {
        val prefix = "pagehound:$binding|"
        for (job in fetching) if (job.key.startsWith(prefix)) job.cancel(remove = true)
        if (folder.exists()) for (k in cache.keys.toList()) if (k.startsWith(prefix)) cache.removeResource(k)
    }

    override suspend fun wipe() = withContext(Dispatchers.IO) { for (job in fetching) job.cancel(remove = true); for (k in cache.keys.toList()) cache.removeResource(k) }

    private companion object { const val PAGEHOUND = "sniff-pagehound"; const val OFFLINE = "sniff-offline"; const val AHEAD = 3_600.0; const val PIECE = 16L * 1024 * 1024; const val MAX_ATTEMPTS = 5 }
}
