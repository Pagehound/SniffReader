package codes.noli.sniffreader.data

import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.data.account.AbsAccount
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.pagehound.NativePositions
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.ProgressCheckpoint
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.ListeningGet
import codes.noli.sniffreader.domain.ListeningRules
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.asText
import codes.noli.sniffreader.domain.pageNote
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Where she is in every recording, here and on the Audiobookshelf server. The rules are in [ListeningRules]; this class
 * adds the network, the database and the locks. It's to the audio what [ProgressSync] is to the pages.
 */
class ListeningSync(
    private val dao: AudioDao,
    private val abs: AbsClient,
    private val accounts: AccountStore,
    private val absAccounts: AbsAccountStore,
    private val progress: ProgressSync,
    private val queuePush: suspend (accountKey: String, itemId: String) -> Unit,
    /** The setting: does hearing the end finish the book? */
    internal val finishes: suspend () -> Boolean,
    /** Another device has moved the audio of this book: the page may have to follow. */
    private val moved: suspend (accountKey: String, r: RecordingEntity) -> Unit = { _, _ -> },
    /** Are page and audio kept together? */
    private val together: suspend () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Volatile var native: NativePositions? = null
        set(value) {
            field = value
            value?.listener = this
        }

    /** One change to a recording's place at a time. Where the book's lock is needed too, that one is taken first. */
    private val locks = KeyedMutex()
    /** One conversation with the server per recording at a time. Always taken before [locks]. */
    private val traffic = KeyedMutex()
    /** Goes up when a conversation begins and when it ends, so a list of all places from before or during it can't undo it. */
    private val talks = ConcurrentHashMap<String, Int>()
    private suspend fun <T> talk(itemId: String, block: suspend () -> T): T = traffic.withLock(itemId) { talks.merge(itemId, 1, Int::plus); try { block() } finally { talks.merge(itemId, 1, Int::plus) } }

    /** The page that the Calibre server's copy of her place means ([Together.pageOf]). */
    @Volatile var pageOf: suspend (bookId: Long, record: ServerRecord) -> Place? = { _, _ -> null }

    /** The recording the voice is reading from right now. Then a place from the server has to wait for a pause. */
    @Volatile var playing: String? = null

    internal suspend fun <T> locked(items: Collection<String>, block: suspend () -> T): T = locks.withLocks(items, block)
    internal suspend fun <T> locked(itemId: String, block: suspend () -> T): T = locks.withLock(itemId, block)
    suspend fun state(accountKey: String, itemId: String): ListeningState = dao.state(accountKey, itemId)?.toState() ?: ListeningState(hydrated = itemId.isFolderAudio)
    /** [unties]: this place has nothing to do with the page any more. Both or neither, or the page would go to an old one. */
    internal suspend fun save(accountKey: String, itemId: String, s: ListeningState, unties: Boolean = false, action: String? = null) {
        val positions = native
        if (positions != null && itemId.startsWith("ph:")) {
            positions.saveAudio(accountKey, itemId, s, unties, action)
            return
        }
        val row = ListeningStateEntity.of(accountKey, itemId, s)
        if (unties) dao.saveUntied(row) else dao.saveState(row)
    }

    /** Read, change and save with nothing in between. Null, and nothing changes, when the account or the recording is gone. */
    internal suspend fun change(
        account: Account, itemId: String, unties: () -> Boolean = { false },
        /** With the lock held. */ first: suspend () -> Unit = {}, action: String? = null,
        checkpoint: ProgressCheckpoint? = null, how: (ListeningState) -> ListeningState,
    ): ListeningState? = withContext(NonCancellable) {
        locked(itemId) {
            if (!accounts.isSameLibrary(account) || dao.recording(account.key, itemId) == null) return@locked null
            suspend fun apply(): ListeningState {
                first()
                val before = state(account.key, itemId)
                return how(before).also { if (it != before) save(account.key, itemId, it, unties(), action) }
            }
            val positions = native
            if (positions != null && (checkpoint != null || itemId.startsWith("ph:"))) positions.transaction {
                if (checkpoint != null) checkpoint.record(positions) { apply() } else apply()
            } else apply()
        }
    }

    // ---- the voice ----

    /** Where the voice begins, and the state it begins with: its revision has to come with every [heard] after it. */
    class Start(val at: Double, val state: ListeningState)

    /**
     * She starts it, at the place that counts right now. Chosen, saved and marked as [playing] in one go: a place that
     * arrives from the server a moment later has to wait for a pause. Whoever calls this clears [playing] again.
     */
    suspend fun started(itemId: String, length: Double): Start? {
        val account = accounts.current() ?: return null
        if (itemId.startsWith("ph:")) native?.paused(account, itemId)
        var start: Start? = null
        // With a full disk she can still listen. Then it only isn't noted that she did.
        quietly("a recording: its start wasn't saved") {
            change(account, itemId) { s -> val at = ListeningRules.begin(s, length); playing = itemId; start = Start(at, s); ListeningRules.started(s, at, now()).also { start = Start(at, it) } }
        }
        if (start == null) playing = null
        return start
    }

    /**
     * The voice is at [seconds]. Null, and it doesn't count, when something else has changed the place since [revision]:
     * her mark, an answer, a place from the server. Then the player is wrong, not the place.
     */
    suspend fun heard(itemId: String, seconds: Double, revision: Long): ListeningState? =
        heard(itemId, seconds, revision, null)

    internal suspend fun heard(
        itemId: String, seconds: Double, revision: Long, checkpoint: ProgressCheckpoint?,
    ): ListeningState? {
        if (!seconds.isFinite() || seconds < 0) return null
        val account = accounts.current() ?: return null
        val r = dao.recording(account.key, itemId) ?: return null
        var counts = false
        val how = { s: ListeningState -> counts = s.localRevision == revision; if (counts) ListeningRules.heard(s, seconds, r.seconds, now()) else s }
        // Hearing the end counts as if she had tapped Mark finished.
        val ending = ListeningRules.isEnd(seconds, r.seconds)
        // Pagehound decides whether a natural completion may move the other edition.
        val after = if (native != null && (itemId.startsWith("ph:") || r.bookId >= PAGEHOUND_IDS)) {
            change(account, itemId, action = if (ending) "complete" else "listen", checkpoint = checkpoint, how = how)
        } else if (ending) finishing(account, itemId, how, notes = { true }, checkpoint = checkpoint) { book, audio ->
            progress.markFinished(book, now(), audio)
        }
        else change(account, itemId, checkpoint = checkpoint, how = how)
        return after?.takeIf { counts }
    }

    /**
     * A change that may finish the recording, and its book with it: both are saved or neither, or a crash in between
     * would leave the book unread for good. [page] says how the book is finished, and isn't asked if nothing is.
     */
    private suspend fun finishing(
        account: Account, itemId: String, how: (ListeningState) -> ListeningState,
        /** Is the page noted first? She may have fallen asleep. Asked with the locks held. */
        notes: () -> Boolean = { false }, unties: () -> Boolean = { false }, first: suspend () -> Unit = {},
        checkpoint: ProgressCheckpoint? = null, page: suspend (bookId: Long, ProgressSync.Alongside) -> Unit,
    ): ListeningState? {
        if (!finishes()) return change(account, itemId, unties, first, checkpoint = checkpoint, how = how)
        while (true) {
            val book = dao.recording(account.key, itemId)?.bookId ?: return null
            var next = ListeningState()
            var after: ListeningState? = null
            var looked = false
            var elsewhere = false // Its ebook has just turned up, or gone. Then the other lock is the right one.
            suspend fun decide(both: suspend () -> ProgressState?): ProgressState? {
                val r = dao.recording(account.key, itemId)
                if (!accounts.isSameLibrary(account) || r == null) return null
                if (r.bookId != book) { elsewhere = true; return null }
                looked = true
                var finished: ProgressState? = null
                suspend fun finish(): ListeningState {
                    first()
                    val before = state(account.key, itemId)
                    next = how(before)
                    if (next.status == ReadStatus.FINISHED && before.status != ReadStatus.FINISHED) finished = both()
                    if (finished == null && next != before) save(account.key, itemId, next, unties())
                    return next
                }
                // The last fraction of playback can reach the credits and move
                // both local editions. Capture that single save under both locks.
                val positions = native
                after = if (checkpoint != null && positions != null) positions.transaction {
                    checkpoint.record(positions) { finish() }
                } else finish()
                return finished
            }
            if (book <= 0) withContext(NonCancellable) { locked(itemId) { decide { null } } }
            else {
                // If only the server knows her page, it's looked up first: that takes a moment, and the locks are held for less.
                val known = if (notes()) progress.placeOf(account, book).let { p -> p.baseline?.takeIf { p.locatorJson == null }?.let { pageOf(book, it) } } else null
                page(book, ProgressSync.Alongside(around = { body -> locked(itemId) { decide(body) } }, save = { was, changed ->
                    save(account.key, itemId, next, unties())
                    // Only if her page really gives way. The note says where she was, also on a page she had just turned to.
                    if (changed && notes()) (dao.tie(account.key, itemId) ?: TieEntity(account.key, itemId)).let { t ->
                        val here = if (was.locatorJson == null && known != null) was.copy(locatorJson = known.locatorJson, spineIndex = known.spineIndex, totalProgression = known.totalProgression) else was
                        OnePlace.note(pageNote(t.pageNote), t.tie, here, next.startedAt)?.let { dao.upsertTie(t.copy(pageNote = it.asText())) }
                    }
                }))
            }
            // Marks are saved quietly. Here whoever asked has to know, or the voice would take it for a place that doesn't count.
            if (looked && after == null) throw IOException("the end wasn't saved")
            if (!elsewhere) return after
        }
    }

    /** Soon, and again if there's no network. */
    suspend fun send(itemId: String) {
        if (itemId.isFolderAudio) return
        quietly("sending a place wasn't queued") {
            val account = accounts.current() ?: return@quietly
            val positions = native
            if (positions == null && !accounts.nativeOnly) queuePush(account.key, itemId)
            else if (positions != null && itemId.startsWith("ph:")) {
                positions.paused(account, itemId)
                positions.send(account.key)
            }
        }
    }

    // ---- marks ----

    /** Both for a book that has both, in one go. The voice has to be silent before. */
    suspend fun markFinished(bookId: Long) { mark(bookId, { audio -> progress.markFinished(bookId, now(), audio) }) { s, length -> ListeningRules.finish(s, length, now(), explicit = true) } }
    /** The same as her answer to the finish [shown], which came from another device. False, and nothing changes, when that one says something else by now. */
    suspend fun markFinished(bookId: Long, shown: ServerListening): Boolean = mark(bookId, { audio -> progress.markFinished(bookId, now(), audio) }, shown) { s, length -> ListeningRules.finish(s, length, now(), explicit = true) }
    suspend fun markUnread(bookId: Long) { mark(bookId, { audio -> progress.markUnread(bookId, audio) }) { s, _ -> ListeningRules.markUnread(s) } }

    /** True once it's saved. With [shown] only if her other device still says that. */
    private suspend fun mark(bookId: Long, page: suspend (ProgressSync.Alongside) -> Boolean, shown: ServerListening? = null, how: (ListeningState, length: Double) -> ListeningState): Boolean {
        val account = accounts.current() ?: return false
        val r = dao.recordingOf(account.key, bookId) ?: return shown == null && page(ProgressSync.Alongside())
        // Looked at again: she may have separated them in the meantime.
        val marked: suspend (ProgressState?, Boolean) -> Unit = { _, _ ->
            if (dao.recording(account.key, r.itemId)?.bookId == bookId) {
                val marked = how(state(account.key, r.itemId), r.seconds)
                // A hosted pair is marked under both revisions by one Pagehound operation.
                val action = when {
                    native != null && bookId >= PAGEHOUND_IDS && r.itemId.startsWith("ph:") -> null
                    marked.status == ReadStatus.FINISHED -> "finish"
                    else -> "reset"
                }
                save(account.key, r.itemId, marked, action = action)
                dao.deleteTie(account.key, r.itemId)
            }
        }
        val saved = if (bookId > 0) page(ProgressSync.Alongside(around = { body -> locked(r.itemId) { if (shown == null || dao.recording(account.key, r.itemId)?.bookId == bookId && state(account.key, r.itemId).conflict == shown) body() else null } }, save = marked))
            else quietly("a recording: her mark wasn't saved") { withContext(NonCancellable) { locked(r.itemId) { accounts.isSameLibrary(account).also { if (it) marked(null, false) } } } } == true
        if (saved) send(r.itemId)
        return saved
    }

    // ---- the question about another device ----

    /** [there]: she goes to where the other device is. Only the copy she was [shown] counts. Null when it's too late for that. */
    suspend fun answer(itemId: String, shown: ServerListening, there: Boolean): ListeningState? = quietly("a recording: her answer wasn't saved") {
        val account = accounts.current() ?: return@quietly null
        var counts = false
        val how = { s: ListeningState ->
            counts = s.conflict == shown
            if (!counts) s else if (there) ListeningRules.goThere(s, shown) else ListeningRules.stayHere(s, shown)
        }
        // As when the server's end is just taken, below.
        val both = together()
        var tie = dao.tie(account.key, itemId)?.tie?.takeIf { both }
        val after = if (there && shown.finished) finishing(account, itemId, how, notes = { tie != null }, first = { tie = dao.tie(account.key, itemId)?.tie?.takeIf { both } }) { book, audio -> progress.finishHeard(account, book, audio, now()) { tie?.page } } else change(account, itemId, how = how)
        if (after == null || !counts) return@quietly null
        if (!there) send(itemId)
        after
    }

    // ---- the network ----

    /** Before she listens: what does the server say? Throws [ServerException]; nothing changed then. */
    suspend fun ask(itemId: String) {
        if (accounts.nativeOnly || native != null) return
        if (itemId.isFolderAudio) return
        val account = accounts.current() ?: return
        val her = absAccounts.current() ?: return
        if (talk(itemId) { get(account, her, itemId) }?.push == true) queuePush(account.key, itemId)
    }

    /** All places at once, for a sync. One that isn't in the answer has none. */
    suspend fun askAll(account: Account, her: AbsAccount) {
        if (accounts.nativeOnly || native != null) return
        val before = HashMap(talks)
        val places = abs.places(her)
        for (r in dao.recordings(account.key)) if (!r.itemId.isFolderAudio) traffic.withLock(r.itemId) {
            if (talks[r.itemId] != before[r.itemId] || !absAccounts.isCurrent(her)) return@withLock // The server was asked or told something since, so this is old.
            if (apply(account, r, places[r.itemId])?.push == true) queuePush(account.key, r.itemId)
        }
    }

    private suspend fun get(account: Account, her: AbsAccount, itemId: String): ListeningGet? {
        val r = dao.recording(account.key, itemId) ?: return null
        val server = abs.place(her, itemId)
        if (!absAccounts.isCurrent(her)) return null
        return apply(account, r, server)
    }

    private suspend fun apply(account: Account, r: RecordingEntity, server: ServerListening?): ListeningGet? {
        var result: ListeningGet? = null
        // If it's the end that's taken, the book may be finished with it. With a tie it's as if she had heard it here, unless
        // she has read on since. Without one, only a book she hasn't begun: signing in must not finish what she's reading again.
        val both = together()
        var tie = dao.tie(account.key, r.itemId)?.tie?.takeIf { both }
        val first: suspend () -> Unit = { tie = dao.tie(account.key, r.itemId)?.tie?.takeIf { both } } // As it is with the lock held.
        // It had only followed the page, and what she has heard elsewhere doesn't come after it. Then both have moved, and there's no tie any more.
        var keeps = true
        val how = { s: ListeningState -> ListeningRules.applyGet(s, server, r.addedAt, playing == r.itemId).also { g -> result = g; keeps = g.row != 5 || tie == null || OnePlace.keepsTie(s, g.state) }.state }
        if (server?.finished == true) finishing(account, r.itemId, how, notes = { tie != null }, unties = { !keeps }, first) { book, audio -> progress.finishHeard(account, book, audio, now()) { tie?.page?.takeIf { keeps } } }
        else change(account, r.itemId, unties = { !keeps }, first, how = how)
        val g = result ?: return null
        SrLog.i("listening", "recording ${r.itemId.take(8)}: server=${server?.seconds?.toInt()}${if (server?.finished == true) " finished" else ""} row=${g.row} push=${g.push}")
        if (g.row == 3 || g.row == 5) quietly("the page wasn't told") { moved(account.key, r) }
        return g
    }

    /** Sends what the server doesn't have: always GET, PATCH, GET. */
    suspend fun push(accountKey: String, itemId: String): PushResult {
        if (accounts.nativeOnly || native != null) return PushResult.NOTHING_TO_SEND
        if (itemId.isFolderAudio) return PushResult.NOTHING_TO_SEND
        val account = accounts.current()?.takeIf { it.key == accountKey } ?: return PushResult.DROPPED
        val her = absAccounts.current() ?: return PushResult.DROPPED
        if (state(accountKey, itemId).let { !it.dirty && !it.backdate }) return PushResult.NOTHING_TO_SEND
        return try {
            talk(itemId) { send(account, her, itemId) }
        } catch (e: ServerException.Unauthorized) {
            PushResult.DROPPED // Everything unsent goes out after she has signed in again.
        } catch (e: ServerException) {
            SrLog.w("listening", "recording ${itemId.take(8)}: not sent: ${e.message}")
            PushResult.RETRY
        }
    }

    private suspend fun send(account: Account, her: AbsAccount, itemId: String): PushResult {
        val r = dao.recording(account.key, itemId) ?: return PushResult.DROPPED
        val asked = get(account, her, itemId) ?: return PushResult.DROPPED
        if (!asked.push) return PushResult.NOTHING_TO_SEND
        // The place may have moved on since. What's sent is what's true now.
        val s = state(account.key, itemId)
        if (s.conflict != null) return PushResult.NOTHING_TO_SEND
        val patches = ListeningRules.patches(s, s.lastServer, r.addedAt)
        if (patches.isEmpty()) { // The server says the same already.
            change(account, itemId) { if (it.localRevision == s.localRevision) it.copy(dirty = false, markPending = false) else it }
            return PushResult.NOTHING_TO_SEND
        }
        val sending = ListeningRules.sending(s, patches, s.lastServer, r.seconds)
        // Before it's sent: if its answer gets lost, the next one is recognised as ours.
        change(account, itemId) { it.copy(sending = sending, backdate = it.backdate || it.onlyFollowed && s.lastServer == null) } ?: return PushResult.DROPPED
        for (p in patches) { if (!absAccounts.isCurrent(her)) return PushResult.DROPPED; abs.send(her, itemId, p, r.seconds) }
        val after = get(account, her, itemId) ?: return PushResult.DROPPED
        SrLog.i("listening", "recording ${itemId.take(8)}: sent ${sending.seconds.toInt()}${if (sending.finished) " finished" else ""}, unsent=${after.state.dirty}")
        return PushResult.SENT
    }
}
