package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.domain.isFolderAudio
import androidx.room.withTransaction
import codes.noli.sniffreader.data.account.AbsAccount
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.account.leadsHome
import codes.noli.sniffreader.data.account.serverAddresses
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.AudioMetaEntity
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.RecordingFacts
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundError
import codes.noli.sniffreader.data.pagehound.PagehoundStore
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.data.remote.ServerRecording
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.Pairing
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.Called
import codes.noli.sniffreader.domain.sortTitle
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

private fun lines(s: String) = s.lines().filter { it.isNotEmpty() }

/** Explicit choices survive a missing file, but neither side survives forgetting its folder. */
internal const val FOLDER_MATCHES = "folder:matches"

/**
 * Folder recordings and their matches. A recording without an ebook gets a book row of its own.
 * Pagehound owns hosted pairs. The legacy transport is disabled in the native app.
 */
class Recordings(
    private val db: SniffDb,
    private val dao: LibraryDao,
    private val audio: AudioDao,
    private val abs: AbsClient,
    private val accounts: AccountStore,
    private val absAccounts: AbsAccountStore,
    private val covers: Covers,
    private val files: LibraryFiles,
    private val progress: ProgressSync,
    private val listening: ListeningSync,
    private val sounds: Sounds,
    private val voice: Voices,
    private val work: WorkQueue,
    /** Whoever signs in next doesn't get this one's automatic downloads. */
    private val forgetSettings: suspend () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    var store: PagehoundStore? = null
    private val syncing = Mutex()
    /** Which book a recording is changes only with this held. A book that's open or playing is left as it is until it's closed. */
    private val arranging = Mutex()

    // ---- signing in ----

    /** An account that works, but isn't saved yet. */
    class Checked internal constructor(internal val server: String, internal val username: String, internal val password: String, internal val tokens: AbsClient.Tokens) {
        internal val key get() = AbsAccount(server, username, password, "").key
    }

    /** Throws [ServerException] when it doesn't. Nothing changes here. */
    suspend fun check(server: String, username: String, password: String): Checked = withContext(Dispatchers.IO) {
        if (accounts.nativeOnly) throw ServerException.NoPermission()
        val address = find(serverAddresses(server))
        Checked(address, username.trim(), password, abs.login(address, username.trim(), password))
    }

    /** Puts it in place. Whoever was there before has to be signed out already. A sync has to follow. */
    internal suspend fun save(c: Checked) {
        if (accounts.nativeOnly) throw ServerException.NoPermission()
        abs.use(absAccounts.save(c.server, c.username, c.password, c.tokens.refresh), c.tokens)
        SrLog.i("audio", "signed in")
        work.hourlySync()
    }

    /** The first address where an Audiobookshelf answers. See LibraryRepository.find. */
    private suspend fun find(addresses: List<String>): String {
        var why: ServerException.Unreachable? = null
        for (a in addresses) {
            why?.let { if (!leadsHome(a)) throw ServerException.Unreachable(it.why, onlyHttps = true) }
            return try { abs.entrance(a) } catch (e: ServerException.Unreachable) { why = why ?: e; continue }
        }
        throw why ?: ServerException.BadAnswer("not a server address")
    }

    /** Recordings, their places and the books that are only audio go. Ebooks and their places stay. */
    internal suspend fun signOut() {
        if (accounts.nativeOnly) return
        stopSource(local = false)
        absAccounts.clear() // First: from here on everything that still runs sees that it's too late.
        abs.forget()
        clean()
        SrLog.i("audio", "signed out")
    }

    /** What signing out left behind. Again at the next start, if it was cut short. */
    internal suspend fun clean() {
        if (accounts.nativeOnly || !absAccounts.isCleaning()) return
        work.cancelAudio()
        if (accounts.current()?.hasServer != true) work.cancelHourly()
        syncing.withLock { arranging.withLock {
            removeSource(local = false)
            sounds.wipe()
            files.deleteAudioCovers()
        } }
        forgetSettings()
        absAccounts.cleaned() // Last. Without it the next start does all of this again.
    }

    /**
     * She has signed out of the books, and the audiobooks stay: every recording becomes a book of its own, and everything
     * that belongs only to the books goes. [also] runs in the same transaction.
     */
    internal suspend fun withoutBooks(key: String, also: suspend () -> Unit) {
        if (accounts.nativeOnly) return
        if (audio.recordings(key).any { it.owned && voice.isOn(it.itemId) }) voice.silence()
        arranging.withLock { holding(key, audio.recordings(key).filter { it.owned }.map { it.bookId }) { db.withTransaction {
            for (r in audio.recordings(key)) if (r.owned) part(key, r, dao.book(key, r.bookId))
            audio.dropEbooks(key); audio.dropPages(key); audio.dropFiles(key); audio.dropLookups(key); audio.dropSyncMeta(key); audio.dropEbooksFromCollections(key)
            also()
            dao.deleteSeries(key)
            rejoinSeries(key)
        } } }
    }

    /** While ebooks are taken away, no other one is given a recording. Before the lock of a book. */
    internal suspend fun <T> arranged(block: suspend () -> T): T = arranging.withLock { block() }

    internal suspend fun parting(key: String, bookIds: List<Long>, block: suspend () -> Unit) = arranged { holding(key, bookIds, block) }

    /** Nothing else changes the recordings of these books meanwhile. Inside [arranged], after the lock of a book, and before the transaction that calls [partFrom]. */
    internal suspend fun <T> holding(key: String, bookIds: Collection<Long>, block: suspend () -> T): T {
        val books = bookIds.toSet()
        return listening.locked(audio.recordings(key).filter { it.bookId in books }.map { it.itemId }, block)
    }

    private suspend fun stopSource(local: Boolean) {
        val key = accounts.current()?.key ?: return
        for (r in audio.recordings(key)) if (r.itemId.isFolderAudio == local && voice.isOn(r.itemId)) voice.silence(r.itemId)
    }

    /** The caller holds arranging. Keep the other source's places and the shared negative book ID sequence. */
    private suspend fun removeSource(local: Boolean) {
        val key = accounts.current()?.key ?: return
        stopSource(local)
        val retiring = audio.recordings(key).filter { it.itemId.isFolderAudio == local }
        listening.locked(retiring.map { it.itemId }) { db.withTransaction {
            for (candidate in retiring) {
                // A catalog install can release a mixed pair while the listening lock is pending.
                val r = audio.recording(key, candidate.itemId) ?: continue
                val id = if (local && MixedLinks.isMixed(r)) MixedLinks.detach(db, r) else r.bookId
                if (id != null && id in (-PAGEHOUND_IDS + 1) until 0L) drop(key, id)
                if (local) {
                    db.pagehound().removeLocal(key, r.itemId)
                    db.pagehound().removeLocal(key, "prompt:${r.itemId}")
                }
                audio.deleteRecording(key, r.itemId)
                audio.deleteState(key, r.itemId)
                audio.deleteTie(key, r.itemId)
            }
            if (local) db.pagehound().removeLocal(key, FOLDER_MATCHES)
            else audio.meta(key)?.let { audio.upsertMeta(it.copy(lastSuccessAt = null, lastResult = null)) }
            if (!accounts.nativeOnly) audio.deleteEmptySeries(key)
        } }
    }

    /** Changing folders keeps the places, but the old grant might still be shared with ebooks. */
    internal suspend fun suspendFolder() = arranging.withLock {
        val key = accounts.current()?.key ?: return@withLock
        stopSource(local = true)
        db.withTransaction {
            for (r in audio.recordings(key)) if (r.itemId.isFolderAudio) audio.setAudio(key, r.itemId, DownloadState.GONE)
        }
    }

    internal suspend fun removeFolder() = arranging.withLock { removeSource(local = true) }

    /** The listing may be empty because the card is out. Availability alone never detaches a book. */
    internal suspend fun updateFolder(account: Account, scan: AudioScan, tree: Tree? = null): Boolean {
        val key = account.key
        val applied = arranging.withLock {
            val present = scan.books.mapTo(HashSet()) { it.book.itemId }
            db.withTransaction {
                if (!accounts.isSameLibrary(account) || !scan.current() ||
                    tree != null && accounts.audioFolder.first() != tree) return@withTransaction false
                val before = audio.recordings(key).filter { it.itemId.isFolderAudio }.associateBy { it.itemId }
                for ((id, r) in before) if (id !in present && r.audio != DownloadState.GONE && !voice.isOn(id)) audio.setAudio(key, id, DownloadState.GONE)
                for ((book, cover) in scan.books) {
                    val id = book.itemId
                    if (!id.isFolderAudio) continue
                    val r = before[id]
                    if (r == null) {
                        val time = now()
                        audio.insert(RecordingEntity(key, id, 0, book.title, book.author, "", null, "", null, null, null,
                            book.seconds, AudioText.chapters(book.chapters), AudioText.files(book.files), time, time, time,
                            coverFile = cover, audio = DownloadState.READY))
                    } else {
                        // A paused player showing a storage error can resume as soon as its file is verified.
                        if (r.audio != DownloadState.READY) audio.setAudio(key, id, DownloadState.READY)
                        if (voice.isOn(id)) continue
                        val refreshed = r.copy(title = book.title, authors = book.author, chapters = AudioText.chapters(book.chapters), coverFile = cover)
                        if (r != refreshed) {
                            audio.renameLocal(key, id, refreshed.title, refreshed.authors, refreshed.chapters, cover)
                            if (!r.owned) dao.book(key, r.bookId)?.let { dao.upsertBooks(listOf(own(refreshed, it))) }
                        }
                    }
                }
                true
            }
        }
        if (applied) arrange(account)
        return applied
    }

    /** She signs out of everything. The accounts and the tables are for whoever calls this. */
    internal suspend fun leave() { voice.silence(); abs.forget(); sounds.wipe() }

    // ---- sync ----

    @Volatile private var triedAt = 0L

    /** When she comes to Home: at most once a minute. */
    suspend fun syncIfStale() { if (now() - triedAt >= 60_000) sync() }

    /** Never throws, except when cancelled. */
    suspend fun sync(): SyncResult = withContext(Dispatchers.IO) { syncing.withLock {
        if (accounts.nativeOnly) return@withLock SyncResult.SIGNED_OUT
        val account = accounts.current() ?: return@withLock SyncResult.SIGNED_OUT
        val her = absAccounts.current() ?: return@withLock SyncResult.SIGNED_OUT
        triedAt = now()
        val result = try {
            Run(account, her).all()
            SyncResult.OK
        } catch (e: CancellationException) { throw e
        } catch (e: TooLate) { return@withLock SyncResult.SIGNED_OUT
        } catch (e: ServerException.Unauthorized) { SyncResult.SIGN_IN_AGAIN
        } catch (e: ServerException.Unreachable) { SrLog.w("audio", e.message.orEmpty()); SyncResult.OFFLINE
        } catch (e: ServerException) { SrLog.w("audio", "sync failed: ${e.message}"); SyncResult.FAILED
        } catch (e: Exception) { SrLog.w("audio", "unexpected failure", e); SyncResult.FAILED } // A full disk, most likely.
        quietly("the audiobooks' sync wasn't noted") {
            db.withTransaction {
                val meta = audio.meta(account.key) ?: AudioMetaEntity(account.key)
                if (absAccounts.isCurrent(her) && accounts.isSameLibrary(account)) audio.upsertMeta(meta.copy(lastSuccessAt = if (result == SyncResult.OK) now() else meta.lastSuccessAt, lastResult = result.name))
            }
        }
        SrLog.i("audio", "sync finished: $result")
        result
    } }

    private class TooLate : Exception()

    private inner class Run(private val account: Account, private val her: AbsAccount) {
        private val key = account.key

        private suspend fun check() { if (!accounts.isSameLibrary(account) || !absAccounts.isCurrent(her)) throw TooLate() }

        suspend fun all() {
            val listed = abs.list(her)
            val before = audio.recordings(key).filterNot { it.itemId.isFolderAudio }.associateBy { it.itemId }
            // After a restart without its disk, the server lists everything as missing.
            if (listed.none { it.usable } && before.isNotEmpty()) throw ServerException.BadAnswer("no audiobooks at all")
            val due = listed.filter { l -> l.usable && !voice.isOn(l.itemId) && before[l.itemId].let { it == null || it.updatedAt != l.updatedAt || now() - it.readAt >= DAY } }
            for (some in due.chunked(BATCH)) {
                val read = abs.details(her, some.map { it.itemId })
                db.withTransaction { check(); for (r in read) save(r) } // Checked inside: she may be signing out of everything.
            }
            // Only now that every list was read. One that's listed but can't be heard right now isn't gone.
            val there = listed.map { it.itemId }.toSet()
            for (gone in before.values) if (gone.itemId !in there) { check(); remove(account, gone) }
            check()
            arrange(account)
            sounds.tidy(account.key)
            listening.askAll(account, her)
            for (s in audio.states(key)) if (!s.itemId.isFolderAudio && (s.dirty || s.backdate) && s.conflictServer == null) work.pushListening(key, s.itemId)
            // Pictures last: a slow one mustn't keep her place from arriving.
            try { for (r in audio.recordings(key)) if (!r.itemId.isFolderAudio && (r.coverOf != r.updatedAt || r.coverFile?.let { java.io.File(it).exists() } == false)) { check(); cover(r) } }
            catch (e: ServerException.Unreachable) { SrLog.w("audio", "the other covers come later: ${e.message}") }
        }

        private suspend fun save(r: ServerRecording) {
            val facts = RecordingFacts(key, r.itemId, r.title, r.authors.joinToString("\n"), r.narrators.joinToString("\n"), r.description, r.genres.joinToString("\n") { it.replace('\n', ' ') }, r.series, r.number, r.language,
                r.seconds, AudioText.chapters(r.chapters), AudioText.files(r.files), r.addedAt, r.updatedAt, now())
            val old = audio.recording(key, r.itemId)
            // Until [arrange] has looked at it, a new one has no book: 0 is nobody's id.
            if (old == null) audio.insert(facts.toEntity(0)) else {
                audio.updateFacts(facts)
                if (!old.owned) dao.book(key, old.bookId)?.let { dao.upsertBooks(listOf(own(audio.recording(key, r.itemId)!!, it))) }
                // Other files: what's here isn't it any more, and the voice has to be looked for again.
                if (old.files != facts.files) { audio.setBook(key, r.itemId, old.bookId, old.separated); audio.deleteTie(key, r.itemId); sounds.changed(old) }
            }
        }

        /** A bad cover holds up nothing. It's asked for again when the recording changes. */
        private suspend fun cover(r: RecordingEntity) {
            if (!files.hasSpace()) return
            val file = try {
                abs.cover(her, r.itemId)?.let { covers.save(files.audioCover(account, r.itemId, r.updatedAt), it) }
            } catch (e: ServerException.BadStatus) { SrLog.w("audio", "no cover: ${e.message}"); null } catch (e: IOException) { SrLog.w("audio", "cover not saved", e); return }
            check()
            db.withTransaction {
                val now = audio.recording(key, r.itemId) ?: return@withTransaction
                audio.setCover(key, r.itemId, file?.path ?: now.coverFile, r.updatedAt)
                if (!now.owned && file != null) dao.setCover(key, now.bookId, file.path)
            }
            if (file != null) r.coverFile?.let(::File)?.takeIf { it != file }?.delete()
        }
    }

    /** Does an ebook own it? Otherwise it's a book of its own, or has none yet. */
    private val RecordingEntity.owned get() = bookId > 0

    // ---- which book is it? ----

    private suspend fun selection(key: String, item: String, book: Long?) {
        val prefs = db.pagehound()
        val before = prefs.local(key, FOLDER_MATCHES)?.json
        if (book == null && before?.containsKey(item) != true) return
        val after = buildJsonObject {
            before?.forEach { (id, value) -> if (id != item && before.long(id) != book) put(id, value) }
            if (book != null) put(item, book)
        }
        if (after.isEmpty()) prefs.removeLocal(key, FOLDER_MATCHES)
        else prefs.putLocal(LocalPreferences(key, FOLDER_MATCHES, after.toString()))
    }

    /** Legacy rows and shared pairs can occupy a book, but cannot enter the folder matcher. */
    suspend fun arrange(account: Account) = withContext(NonCancellable) { arranging.withLock {
        val key = account.key
        if (!accounts.isSameLibrary(account)) return@withLock
        val local = if (accounts.nativeOnly) dao.folderIds(key) else null
        for (r in audio.recordings(key)) if (r.owned && (local == null || r.itemId.isFolderAudio && r.bookId in local)) {
            val b = dao.book(key, r.bookId)
            if ((b == null || b.downloadState == DownloadState.GONE) && !voice.isOn(r.itemId)) holding(key, listOf(r.bookId)) { db.withTransaction { audio.recording(key, r.itemId)?.takeIf { it.bookId == r.bookId }?.let { part(key, it, dao.book(key, it.bookId)) } } }
        }
        val all = audio.recordings(key)
        val taken = all.filter { it.owned }.map { it.bookId }.toSet()
        val names = SeriesNames(dao.series(key).associate { it.seriesId to it.name })
        val ebooks = dao.books(key).filter { it.hasText && it.downloadState != DownloadState.GONE &&
            it.bookId !in taken && (local == null || it.bookId in local) }
        val free = all.filter { !it.owned && !it.separated && (local == null || it.itemId.isFolderAudio) }
        // An explicitly selected book that went missing keeps its recording reserved. Only
        // that book can get it back, even if another recording or an identical title arrives.
        val choices = if (local != null) db.pagehound().local(key, FOLDER_MATCHES)?.json else null
        val selected = choices?.keys?.associateWith { choices.long(it) }.orEmpty()
        val reserved = selected.values.toSet()
        val available = free.filter { (!it.itemId.isFolderAudio || it.audio == DownloadState.READY) && !voice.isOn(it.itemId) }
        for (r in available) selected[r.itemId]?.let { id -> if (ebooks.any { it.bookId == id }) join(account, r.itemId, id) }
        val pairs = Pairing.pairs(available.filter { it.itemId !in selected }.map { Called(it.itemId, it.title, lines(it.authors), it.series, it.number, it.seconds) },
            ebooks.filter { it.bookId !in reserved }.map { b -> Called(b.bookId, b.title, lines(b.authors), names.nameOf(b.seriesId, b.ownSeries), if (b.ownSeries == null) b.seriesIndex else b.ownNumber) })
        for ((itemId, bookId) in pairs) join(account, itemId, bookId)
        db.withTransaction {
            if (!accounts.isSameLibrary(account)) return@withTransaction
            for (r in audio.recordings(key)) if (r.bookId == 0L && (local == null || r.itemId.isFolderAudio)) alone(key, r)
            if (local == null) audio.deleteEmptySeries(key)
        }
    } }

    /** Manual selection from Editions. Until a suspension is confirmed the two stay independent. */
    suspend fun joinLocal(bookId: Long, itemId: String): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val account = accounts.current() ?: return@withContext false
        arranging.withLock {
            try { join(account, itemId, bookId, explicit = true) } catch (_: PagehoundError) { false }
        }
    }

    suspend fun mixedAllowed(r: RecordingEntity): Boolean {
        val account = accounts.current() ?: return false
        return MixedLinks.allowed(db, account, r)
    }

    /** The recording is that ebook. What she has done with it as a book of its own goes along. */
    private suspend fun join(account: Account, itemId: String, bookId: Long, explicit: Boolean = false): Boolean {
        val key = account.key
        // An open book is left alone. The next time.
        var finished = false
        var moved = false
        val finishes = !accounts.nativeOnly && listening.finishes()
        val joined = progress.unlessOpen(account, bookId) { listening.locked(itemId) { db.withTransaction {
            // She may just have started it. What's in the player isn't moved: the next time.
            if (voice.isOn(itemId) || !accounts.isSameLibrary(account)) return@withTransaction false
            val r = audio.recording(key, itemId) ?: return@withTransaction false
            if (r.owned || r.separated && !explicit) return@withTransaction false
            if (itemId.isFolderAudio && r.audio != DownloadState.READY) return@withTransaction false
            // Looked at again: it may have gone in the meantime.
            val book = dao.book(key, bookId) ?: return@withTransaction false
            if (!book.hasText || book.downloadState == DownloadState.GONE || audio.recordingOf(key, bookId) != null) return@withTransaction false
            if (explicit && MixedLinks.isMixed(r.copy(bookId = bookId))) {
                val result = MixedLinks.select(db, account, bookId, r) { entry ->
                    val outbox = store ?: throw PagehoundError(409)
                    outbox.enqueue(entry.binding, entry.item, "follow", buildJsonObject { put("mode", "apart") })
                }
                moved = result == MixedLinks.Result.SUSPEND
                if (result == MixedLinks.Result.JOINED) selection(key, itemId, null)
                return@withTransaction result == MixedLinks.Result.JOINED
            }
            if (accounts.nativeOnly || explicit) {
                if (!itemId.isFolderAudio || r.bookId <= -PAGEHOUND_IDS) return@withTransaction false
                // The automatic pass already read the folder IDs under the same arranging lock.
                if (explicit) {
                    if (bookId !in dao.folderIds(key)) return@withTransaction false
                    selection(key, itemId, bookId)
                }
            }
            val old = dao.book(key, r.bookId)
            audio.setBook(key, itemId, bookId, separated = false)
            audio.deleteTie(key, itemId)
            if (old != null) {
                moved = account.hasServer && (old.ownGenres != null || old.ownSeries != null || audio.collectionsOf(key, old.bookId).isNotEmpty())
                // Not sent yet: otherwise the next sync would take the book out again.
                for (c in audio.collectionsOf(key, old.bookId)) if (dao.collectionBook(c.collectionId, bookId)?.unsent.let { it == null || it == Unsent.REMOVE }) dao.putCollectionBook(CollectionBookEntity(c.collectionId, bookId, Unsent.ADD))
                if (old.ownGenres != null && book.ownGenres == null) dao.setOwnGenres(key, bookId, old.ownGenres, genresOf(key, bookId))
                if (old.ownSeries != null && book.ownSeries == null) dao.setOwnSeries(key, bookId, old.ownSeries, old.ownNumber)
                old.lastOpenedAt?.let { if (it > (book.lastOpenedAt ?: 0)) dao.setOpened(key, bookId, it) }
                drop(key, old.bookId)
            }
            // Heard to the end already. Otherwise the series would offer it again.
            if (!itemId.isFolderAudio && finishes && listening.state(key, itemId).isDone) {
                val page = dao.state(key, bookId)?.toState() ?: ProgressState()
                ProgressRules.finishHeard(page).let { if (it != page) { dao.saveState(ReadingStateEntity.of(key, bookId, it)); finished = true } }
            }
            true
        } } }
        if (finished) work.push(key, bookId)
        if (moved) work.sendChanges(key)
        return joined
    }

    private suspend fun genresOf(key: String, bookId: Long) = libraryBooks(dao.library(key), dao.series(key)).firstOrNull { it.bookId == bookId }?.genres.orEmpty().joinToString("\n")

    /**
     * Its ebook goes: from the server, or from her folder. From here on it's a book of its own, with her collections and
     * genres. Call in the transaction that takes [book] away. Not while the voice reads it.
     */
    internal suspend fun part(key: String, r: RecordingEntity, book: BookEntity?) {
        val id = alone(key, r, book)
        if (book == null) return
        for (c in audio.collectionsOf(key, book.bookId)) if (c.unsent != Unsent.REMOVE) dao.putCollectionBook(CollectionBookEntity(c.collectionId, id, Unsent.NONE))
        if (book.ownGenres != null) audio.setGenres(key, id, book.ownGenres, null)
        if (book.ownSeries != null) audio.setOwnSeries(key, id, book.ownSeries, book.ownNumber)
        if (accounts.nativeOnly) return
        // She has read it. It mustn't come up as the next one of its series.
        val read = dao.state(key, book.bookId)?.status == ReadStatus.FINISHED
        val s = listening.state(key, r.itemId)
        if (read && !s.isDone) listening.save(key, r.itemId, s.copy(wasFinished = true))
    }

    /** For an ebook that's about to go, inside [holding] and the transaction that takes it away. False when the voice is reading it: then it has to stay for now. */
    internal suspend fun partFrom(key: String, bookId: Long): Boolean {
        val r = audio.recordingOf(key, bookId) ?: return true
        if (voice.isOn(r.itemId)) return false
        if (MixedLinks.isMixed(r)) return MixedLinks.detach(db, r) != null
        if (accounts.nativeOnly && bookId >= PAGEHOUND_IDS) return false
        part(key, r, dao.book(key, bookId))
        return true
    }

    /** "Separate them": it isn't this ebook. */
    suspend fun separate(bookId: Long, stillShown: suspend () -> Boolean = { true }) = withContext(Dispatchers.IO + NonCancellable) {
        val account = accounts.current() ?: return@withContext
        val pair = audio.recordingOf(account.key, bookId)?.takeIf { it.owned } ?: return@withContext
        if (accounts.nativeOnly && !MixedLinks.isMixed(pair) && (!pair.itemId.isFolderAudio || bookId !in dao.folderIds(account.key))) return@withContext
        val item = pair.itemId
        voice.silence(item)
        arranging.withLock { progress.unlessOpen(account, bookId) { listening.locked(item) { db.withTransaction {
            val r = audio.recording(account.key, item)
            if (r == null || r.bookId != bookId || voice.isOn(item) || !accounts.isSameLibrary(account)) return@withTransaction false
            if (!stillShown()) return@withTransaction false
            if (MixedLinks.isMixed(r)) return@withTransaction MixedLinks.detach(db, r) != null
            selection(account.key, item, null)
            alone(account.key, r, separated = true)
            true
        } } } }
        Unit
    }

    /** Gives it a row of its own. Its id is never used again. */
    private suspend fun alone(key: String, r: RecordingEntity, from: BookEntity? = null, separated: Boolean = r.separated): Long {
        val meta = audio.meta(key) ?: AudioMetaEntity(key)
        var id = meta.lastBookId - 1
        while (id > -PAGEHOUND_IDS && dao.book(key, id) != null) id--
        check(id in (-PAGEHOUND_IDS + 1) until 0L)
        audio.upsertMeta(meta.copy(lastBookId = id))
        audio.setBook(key, r.itemId, id, separated)
        audio.deleteTie(key, r.itemId)
        val row = BookEntity(key, id, r.itemId, "", "", "", null, r.addedAt, lastOpenedAt = from?.lastOpenedAt, downloadState = DownloadState.ABSENT, hasText = false)
        dao.upsertBooks(listOf(own(r, row)))
        return id
    }

    /** What the recording says about itself, in [row]. What she did with it stays. */
    private suspend fun own(r: RecordingEntity, row: BookEntity): BookEntity = row.copy(title = r.title, sortTitle = sortTitle(r.title), authors = r.authors, description = r.description, addedAt = r.addedAt,
        seriesId = r.series?.let { seriesNamed(r.accountKey, it) }, seriesIndex = r.number.takeIf { r.series != null }, detailsAt = now(), coverFile = r.coverFile, tags = r.genres)

    /** The library's own series, if it has one with this name. Otherwise one that's only here, below zero. */
    private suspend fun seriesNamed(key: String, name: String): Long {
        val known = dao.series(key).sortedBy { it.seriesId < 0 }
        (known.firstOrNull { it.name.equals(name, ignoreCase = true) && it.seriesId >= 0 } ?: known.firstOrNull { Pairing.sameSeries(it.name, name) })?.let { return it.seriesId }
        val id = SeriesNames(emptyMap()).idOf(null, name)!!
        dao.upsertSeries(listOf(SeriesEntity(key, id, name, sortTitle(name))))
        return id
    }

    /** The library's series were read again. One that a recording was alone in may be among them now. In the same transaction. */
    internal suspend fun rejoinSeries(key: String) {
        if (accounts.nativeOnly) return
        for (r in audio.recordings(key)) if (!r.owned && r.bookId != 0L) {
            val row = dao.book(key, r.bookId) ?: continue
            val id = r.series?.let { seriesNamed(key, it) }
            if (id != row.seriesId) dao.upsertBooks(listOf(row.copy(seriesId = id)))
        }
        audio.deleteEmptySeries(key)
    }

    /** Its row, and everything that hangs on it. */
    private suspend fun drop(key: String, bookId: Long) {
        for (c in audio.collectionsOf(key, bookId)) dao.dropCollectionBook(c.collectionId, bookId)
        dao.deleteBook(key, bookId); dao.dropBookLookup(key, bookId)
    }

    /** The server doesn't have it any more. */
    private suspend fun remove(account: Account, r: RecordingEntity) {
        if (voice.isOn(r.itemId)) return
        withContext(NonCancellable) { arranging.withLock { listening.locked(r.itemId) { db.withTransaction {
            val now = audio.recording(account.key, r.itemId) ?: return@withTransaction false
            if (voice.isOn(r.itemId)) return@withTransaction false // She has started it in the meantime. The next sync.
            if (!now.owned) drop(account.key, now.bookId)
            audio.deleteRecording(account.key, r.itemId); audio.deleteState(account.key, r.itemId); audio.deleteTie(account.key, r.itemId)
            true
        } } } }.let { if (!it) return }
        sounds.changed(r)
        r.coverFile?.let(::File)?.delete()
        SrLog.i("audio", "recording ${r.itemId.take(8)} is gone from the server")
    }

    private fun File(path: String) = java.io.File(path)

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
        const val BATCH = 100
    }
}

private fun RecordingFacts.toEntity(bookId: Long) = RecordingEntity(accountKey, itemId, bookId, title, authors, narrators, description, genres, series, number, language, seconds, chapters, files, addedAt, updatedAt, readAt)

/** What the voice is doing, for whoever changes a recording. */
interface Voices {
    /** It's in the player, whether it plays right now or is paused. */
    fun isOn(itemId: String): Boolean
    /** Stops it and saves where it was: [itemId], or whatever it is. Returns when it's silent. */
    suspend fun silence(itemId: String? = null)
}

/** The audio on the device, for whoever changes a recording. */
interface Sounds {
    /** The server has other files for it now, or none. What's here of [old] goes. */
    suspend fun changed(old: RecordingEntity)
    /** Deletes what belongs to no recording, and looks after the ones that should be here. */
    suspend fun tidy(accountKey: String)
    suspend fun wipe()
}
