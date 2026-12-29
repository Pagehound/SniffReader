package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Xpointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the reader has to go. */
sealed interface OpenAt {
    data object Beginning : OpenAt
    /** [progress] is how far that is in the whole book. Null when that says nothing: a finished book has 100%, wherever her page is. */
    data class Local(val locatorJson: String, val progress: Double? = null) : OpenAt
    data class Server(val record: ServerRecord) : OpenAt
}

/**
 * A new one means: go there now, even if the place is the same. Not a data class: two targets are never equal, not even
 * those of two readers of one book, so a StateFlow or LaunchedEffect always notices a new one. [id] is for the log.
 */
class Target internal constructor(val id: Int, val at: OpenAt) {
    override fun toString() = "Target($id, $at)"
}

/** When a page is sent: so long after the last turn, and so long after the first one that hasn't been sent at the latest. In ms. */
class Sending(val after: Long = 30_000, val atLatest: Long = 60_000)

/**
 * One book while it's open in the reader. It decides what counts as her place:
 *  - A page turn counts from the moment she taps, not when Readium reports it about 100 ms later.
 *  - Nothing is saved, and no turn is accepted, until the page she should see is really on screen.
 *  - Until she turns a page herself, what Readium reports is never saved. After that every report is, so the last one
 *    wins when she taps twice quickly.
 *
 * The reader calls [turn] before every page turn or jump, but not for a tap that can't go anywhere, such as back on the
 * first page. After the last page it calls [finished] instead, and shows the Finished screen if that says true. It calls [report] for every page Readium shows, and [landed] once [target] is on screen. These three
 * never block, so they're safe on the main thread. The others never throw: trouble saving is logged, and she reads on.
 *
 * For whoever writes the reader:
 *  - Keep the [Target] the reader sets off for, and give that one to [landed] and [finished], never the latest. A
 *    newer one may have come in the meantime, even from another [OpenBook].
 *  - When [turn] or [finished] returns false, look at [isRetired]. If it's true, open the book again.
 *  - After the page view had to be rebuilt (a dead renderer, a recreated screen), open the book again too. [target] is
 *    where it opened, not where she is now.
 *  - Call [stop] and [close] from a scope that outlives the screen.
 */
class OpenBook internal constructor(
    private val sync: ProgressSync,
    val account: Account,
    val bookId: Long,
    private val scope: CoroutineScope,
    private val queuePush: suspend (accountKey: String, bookId: Long) -> Unit,
    private val sending: Sending = Sending(),
) {
    private val _target = MutableStateFlow<Target?>(null)
    val target: StateFlow<Target?> = _target

    /** A one-time destination, never a page turn or an instruction to follow the voice. */
    @Volatile internal var listeningPage: Place? = null
        private set

    @Synchronized
    internal fun showPassage(place: Place) {
        if (isRetired || !blocked || frozen || turned || pending != null) return
        listeningPage = place
        _target.value = Target((_target.value?.id ?: 0) + 1, OpenAt.Local(place.locatorJson, place.totalProgression))
    }

    /** "Continue from 61% (other device)?" Null when there's nothing to ask. */
    private val _question = MutableStateFlow<ServerRecord?>(null)
    val question: StateFlow<ServerRecord?> = _question

    /** Another screen has the book now, or she signed out. Nothing here counts any more: open the book again. */
    @Volatile var isRetired = false
        private set

    // Guarded by `this`. Never held while waiting for anything. What ProgressSync.change is given runs with it held.
    private var onScreen: Place? = null
    private var turned = false // She has turned a page since the last target.
    private var pending: Place? = null // Not in the database yet.
    private var hasLocalPlace = false
    private var blocked = true // On the way to [target].
    private var frozen = false // The place [target] will point at next is being saved.

    private var saveJob: Job? = null
    private var pushJob: Job? = null
    /** When she turned the first page that hasn't been sent, in nanoseconds. */
    private var unsentSince: Long? = null

    // ---- called by the reader ----

    /** Snapshot for Add bookmark here. A voice turn counts for this, but never as a tap. */
    @Synchronized
    fun visible(): Place? = onScreen.takeUnless { blocked || frozen || isRetired }

    /** For looking up words before acquiring the page lock. [step] still decides which tap counts. */
    @Synchronized
    internal fun awaiting(): Place? = pending

    /** She turned a page or jumped. False means: ignore it, the page isn't ready. */
    @Synchronized
    fun turn(): Boolean {
        if (blocked || frozen || isRetired) return false
        listeningPage = null
        turned = true
        // Without any place of her own, the page on screen is the best answer until Readium reports the new one.
        if (!hasLocalPlace && pending == null) pending = onScreen
        return true
    }

    /**
     * The voice turns the page, not she. What Readium reports from here on isn't saved as hers: [Together] does that.
     * False while a page of hers still has to be saved, or she's on her way to one.
     */
    @Synchronized
    fun follow(): Boolean {
        if (blocked || frozen || isRetired || pending != null) return false
        listeningPage = null
        turned = false
        return true
    }

    /** Readium shows a page. */
    fun report(place: Place) {
        synchronized(this) {
            if (blocked || isRetired) return
            onScreen = place
            if (!turned) return
            pending = place
            saveJob?.cancel()
            saveJob = scope.launch { delay(SAVE_AFTER); save() }
            // Also while she turns page after page: some devices switch Wi-Fi off together with the screen, and then it's too late.
            val since = unsentSince ?: System.nanoTime().also { unsentSince = it }
            val left = sending.atLatest - (System.nanoTime() - since) / 1_000_000
            // Close to that, whatever is waiting stays, however quickly she turns.
            if (left > 2 * SAVE_AFTER || pushJob == null) {
                pushJob?.cancel()
                pushJob = scope.launch {
                    delay(left.coerceAtLeast(2 * SAVE_AFTER).coerceAtMost(sending.after))
                    synchronized(this@OpenBook) {
                        if (pushJob !== coroutineContext[Job]) return@launch // Given up in this very moment.
                        pushJob = null; unsentSince = null // What she turns to from here on needs one of its own.
                    }
                    save(); send()
                }
            }
        }
    }

    /** [at] is on screen, at [place]. An older target is ignored: the reader is on its way elsewhere. */
    @Synchronized
    fun landed(at: Target, place: Place) {
        if (_target.value !== at) return
        onScreen = place
        blocked = false
    }

    /** Saves the last page and sends it. Call from onStop, and before the book is closed. */
    suspend fun stop() = withContext(NonCancellable) {
        synchronized(this@OpenBook) { forgetJobs() }
        if (save()?.dirty == true) send()
    }

    suspend fun close() = withContext(NonCancellable) { stop(); sync.closed(this@OpenBook) }

    /**
     * She turned past the last page, while the reader was at [at]. False means: don't show the
     * Finished screen. The reader has to be elsewhere by now, or it couldn't be saved and her next tap tries again.
     */
    suspend fun finished(at: Target, now: Long): Boolean = withContext(NonCancellable) {
        var counts = false
        val saved = quietly("book $bookId: finishing it wasn't saved") {
            sync.change(account, bookId, by = this@OpenBook, action = "complete") { state ->
                counts = !blocked && _target.value === at
                // Finishing counts as a place of hers. Without one, the server's next answer would undo it.
                val here = onScreen.takeIf { state.locatorJson == null }
                if (!counts) state else ProgressRules.finish(if (here == null) state else ProgressRules.localSave(state, here), now, explicit = false)
            }
        }
        (saved != null && counts).also { if (it) send() }
    }

    /**
     * Her answer to [question], which was [shown]. Yes goes there; No keeps the page she's on and sends it. Only the
     * first tap counts. If it can't be saved she stays where she is, and [question] stays too.
     */
    suspend fun answer(shown: ServerRecord, yes: Boolean) = withContext(NonCancellable) {
        var counts = false
        val saved = quietly("book $bookId: her answer wasn't saved") {
            sync.change(account, bookId, by = this@OpenBook, follow = { _, _ -> counts && yes }) { state ->
                counts = _question.value == shown && state.conflict != null
                if (!counts) state else if (yes) ProgressRules.adopt(state, shown) else ProgressRules.keepLocal(state, shown)
            }
        }
        if (saved != null && counts && !yes) send()
    }

    // ---- called by ProgressSync, always with the book's lock held ----

    /** The [page] to save first, the state after that, and whether the reader has to go where it opens. */
    internal class Step(val page: Place?, val state: ProgressState, val moves: Boolean)

    /**
     * Takes the page that isn't in the database yet, or else [left], and works out what comes next. All in one go: a tap
     * is either before this, and [next] sees its page, or after it. If the reader has to move, no tap counts until it
     * has landed there.
     */
    @Synchronized
    internal fun step(left: Place?, next: (Place?) -> ProgressState, follow: (ProgressState) -> Boolean): Step {
        val page = pending ?: left
        val state = next(page)
        pending = null
        if (page != null) hasLocalPlace = true
        frozen = follow(state)
        return Step(page, state, frozen)
    }

    /** The save failed. She stays where she is. */
    @Synchronized
    internal fun unfreeze() { frozen = false }

    /** [state] is in the database. */
    @Synchronized
    internal fun saved(state: ProgressState) {
        hasLocalPlace = state.locatorJson != null
        if (state.conflict == null) _question.value = null
    }

    /** The first target, once the server has answered or taken too long. */
    internal fun decide(state: ProgressState) {
        val old = state.baseline
        // Some v11 copies have a KOReader pointer but no derived status. Open that pointer
        // offline without changing the preserved evidence or treating a pending reset as a move.
        val restored = if (account.nativeOnly && state.status == ReadStatus.NOT_STARTED && old != null &&
            !state.markPending && !state.dirty && state.locatorJson == null &&
            (old.percentage > 0 || Xpointer.parse(old.progress)?.let { it.fragment > 1 || it.path.isNotEmpty() } == true)
        ) state.copy(status = ReadStatus.READING) else state
        goTo(restored)
        saved(state)
        ask(state.conflict)
    }

    /** Only while a book opens. A conflict found by a push waits for the next opening, instead of interrupting her. */
    internal fun ask(conflict: ServerRecord?) { _question.value = conflict }

    /** She marked the book. A turn from before that must not undo it, even if Readium reports it later. */
    @Synchronized
    internal fun forgetTurn() { turned = false; pending = null; forgetJobs() }

    /** Moves the reader to where [state] opens, and forgets a turn that was still on its way. */
    @Synchronized
    internal fun goTo(state: ProgressState) {
        listeningPage = null
        blocked = true
        frozen = false
        turned = false
        pending = null
        onScreen = null
        forgetJobs()
        _target.value = Target((_target.value?.id ?: 0) + 1, whereItOpens(state))
    }

    /** The server's place was adopted. Is that somewhere else? A record is the same if its position is; its timestamp doesn't matter. */
    internal fun isElsewhere(state: ProgressState): Boolean {
        val now = (_target.value ?: return false).at // Not decided yet. That will see all of this in the state.
        val at = whereItOpens(state)
        return if (at is OpenAt.Server && now is OpenAt.Server) at.record.progress != now.record.progress || at.record.percentage != now.record.percentage
        else at != now
    }

    /** From here on nothing counts. Returns the page that isn't in the database yet. */
    @Synchronized
    internal fun retire(): Place? {
        isRetired = true
        forgetJobs()
        return pending.also { pending = null }
    }

    private fun forgetJobs() { saveJob?.cancel(); pushJob?.cancel(); pushJob = null; unsentSince = null }

    private suspend fun save(): ProgressState? = quietly("book $bookId: a page wasn't saved") { sync.change(account, bookId, by = this) { it } }

    private suspend fun send() { quietly("book $bookId: sending wasn't queued") { queuePush(account.key, bookId) } }

    companion object {
        private const val SAVE_AFTER = 500L

        /** At her own place. Without one: at the start if the book is new to her, otherwise where the server left off. */
        fun whereItOpens(state: ProgressState): OpenAt = when {
            state.locatorJson != null -> OpenAt.Local(state.locatorJson, state.totalProgression.takeIf { it > 0 && it < 1.0 })
            state.status == ReadStatus.NOT_STARTED || state.baseline == null -> OpenAt.Beginning
            else -> OpenAt.Server(state.baseline)
        }
    }
}
