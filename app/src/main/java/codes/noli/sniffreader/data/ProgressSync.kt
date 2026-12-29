package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.pagehound.NativePositions
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.GetResult
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Trouble, most likely a full disk, is logged instead of closing the app. Null then. */
internal suspend fun <T> quietly(otherwise: String, block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    SrLog.w("progress", otherwise, e)
    null
}

enum class PushResult { SENT, NOTHING_TO_SEND, RETRY, DROPPED }

/** The reader's local state and locks. Once Pagehound is wired, old libraries are strictly offline. */
class ProgressSync(
    private val dao: LibraryDao,
    private val cwa: CwaClient,
    private val accounts: AccountStore,
    private val queuePush: suspend (accountKey: String, bookId: Long) -> Unit,
    private val sending: Sending = Sending(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Volatile var native: NativePositions? = null
        set(value) {
            field = value
            value?.reader = this
        }

    private suspend fun send(key: String, bookId: Long) {
        val positions = native ?: return queuePush(key, bookId)
        if (bookId >= PAGEHOUND_IDS) positions.send(key)
    }

    /** One change to a book's state at a time. */
    private val locks = KeyedMutex()

    /**
     * One conversation with the server per book at a time: a GET, or a GET with the PUT that follows it.
     * So an answer is never older than what we last sent, and a question to her never goes stale under a running push.
     * Always taken before [locks]; never the other way round.
     */
    private val traffic = KeyedMutex()

    /** Books the reader has open, one reader each. A server answer has to go through them, or it would miss a page she just turned. */
    private val open = ConcurrentHashMap<String, OpenBook>()

    /** Pages that aren't in the database, because saving failed or their reader is gone. The next change to the book saves them. */
    private val left = ConcurrentHashMap<String, Place>()

    // ---- the reader ----

    /**
     * Asks the server first, for at most [wait] ms, then decides where the book opens. A later answer still counts:
     * it arrives through [OpenBook.target] or [OpenBook.question]. Null when nobody is signed in, the book is gone, or
     * another screen has opened it in the meantime. A full disk doesn't keep her from reading.
     */
    suspend fun open(bookId: Long, scope: CoroutineScope, wait: Long = 1000): OpenBook? {
        val account = accounts.current() ?: return null
        val name = name(account, bookId)
        val book = OpenBook(this, account, bookId, scope, ::send, sending)
        var opened = false
        try {
            val isHere = locks.withLock(account.key, bookId) {
                // Asked in here, so a sync can't be deleting it. Another screen may still have this book.
                (accounts.isCurrent(account) && dao.book(account.key, bookId) != null).also { if (it) open.put(name, book)?.let(::retire) }
            }
            if (!isHere) return null
            saveLeft(account, bookId)
            if (bookId >= PAGEHOUND_IDS && native?.prepare(account, bookId) == false) return null
            // A folder has nobody to ask.
            val asked = if (native != null || !account.hasServer) null else scope.launch {
                quietly("book $bookId: the server's answer wasn't saved") {
                    try {
                        if (traffic.withLock(account.key, bookId) { get(account, bookId, opening = true) } == true) queuePush(account.key, bookId)
                    } catch (e: ServerException.Unauthorized) {
                        accounts.setExpired(account)
                    } catch (e: ServerException) {
                        SrLog.w("progress", "book $bookId: opened without the server: ${e.message}")
                    }
                }
            }
            withTimeoutOrNull(wait) { asked?.join() }
            locks.withLock(account.key, bookId) {
                if (open[name] !== book || !accounts.isCurrent(account)) return@withLock
                val saved = state(account, bookId)
                book.decide(left[name]?.let { ProgressRules.localSave(saved, it) } ?: saved)
                opened = true
            }
        } finally {
            if (!opened && open.remove(name, book)) book.retire()
        }
        return book.takeIf { opened }
    }

    /** Before publishing the reader, exclude replacement readers and unsaved turns. */
    internal suspend fun whileOpening(book: OpenBook, block: suspend () -> Unit) {
        locks.withLock(book.account.key, book.bookId) {
            val key = name(book.account, book.bookId)
            if (open[key] === book && left[key] == null && accounts.isCurrent(book.account)) block()
        }
    }

    internal suspend fun closed(book: OpenBook) {
        locks.withLock(book.account.key, book.bookId) { if (open.remove(name(book.account, book.bookId), book)) retire(book) }
        saveLeft(book.account, book.bookId)
        if (book.bookId >= PAGEHOUND_IDS) native?.closed(book.account, book.bookId)
    }

    /** Tries again to save every page that couldn't be saved. She may have made room since. */
    suspend fun saveLeft(account: Account) {
        val mine = name(account, 0).dropLast(1)
        for (name in left.keys) if (name.startsWith(mine)) saveLeft(account, name.removePrefix(mine).toLong())
    }

    /** What the last reader still held is saved at once, even if she's already leaving again. */
    private suspend fun saveLeft(account: Account, bookId: Long) = withContext(NonCancellable) {
        quietly("book $bookId: a page wasn't saved") { change(account, bookId) { it } }
    }

    /** Nothing [book] does counts any more. A page it still held stays here until it's saved. */
    private fun retire(book: OpenBook) { book.retire()?.let { left[name(book.account, book.bookId)] = it } }

    /** She signed out. A reader that's still there must not touch the next account, not even the same one. */
    fun retireAll() { open.values.forEach { it.retire() }; open.clear(); left.clear() }

    fun isOpen(account: Account, bookId: Long) = open.containsKey(name(account, bookId))

    /** Runs [change], unless the book is open. It can't be opened in the meantime either. False when it's open, or when [change] says so. */
    suspend fun unlessOpen(account: Account, bookId: Long, change: suspend () -> Boolean): Boolean = locks.withLock(account.key, bookId) {
        if (open.containsKey(name(account, bookId))) return@withLock false
        change().also { if (dao.book(account.key, bookId) == null) left.remove(name(account, bookId)) }
    }

    /** The device id is new after every sign-out, so nothing from before it is ever found again. */
    private fun name(account: Account, bookId: Long) = "${account.key}|${account.deviceId}|$bookId"

    // ---- marks, from the book page ----

    suspend fun markFinished(bookId: Long, now: Long, audio: Alongside = Alongside()) = mark(bookId, audio, "finish") { ProgressRules.finish(it, now, explicit = true) }
    suspend fun markUnread(bookId: Long, audio: Alongside = Alongside()) = mark(bookId, audio, "reset", ProgressRules::markUnread)

    /** True once it's saved. */
    private suspend fun mark(bookId: Long, audio: Alongside, action: String, how: (ProgressState) -> ProgressState): Boolean = withContext(NonCancellable) {
        val saved = quietly("book $bookId: her mark wasn't saved") { accounts.current()?.takeIf { change(it, bookId, then = { forgetTurn() }, audio = audio, action = action, how = how) != null } } ?: return@withContext false
        quietly("book $bookId: sending her mark wasn't queued") { send(saved.key, bookId) }
        true
    }

    /**
     * What has to change together with a page: the place in the recording. [around] runs with the book's lock held and
     * takes the recording's, always in this order. [save] is saved in one transaction with the page, or neither is. It gets
     * the page as it [was], with the one she had just turned to, and whether it has [changed] now.
     */
    class Alongside(val around: suspend (suspend () -> ProgressState?) -> ProgressState? = { it() }, val save: (suspend (was: ProgressState, changed: Boolean) -> Unit)? = null)

    /** The server says she finished this book. Skipped if she has changed anything since [revision]. */
    suspend fun importFinished(account: Account, bookId: Long, revision: Long) {
        change(account, bookId) { if (it.localRevision == revision) ProgressRules.importFinished(it) else it }
    }

    /** She has heard it to the end on another device. */
    suspend fun finishHeard(account: Account, bookId: Long, audio: Alongside = Alongside(), now: Long = 0, /** The page's revision when both were last at one place. Asked with both locks held. */ tie: () -> Long? = { null }) {
        val how = { s: ProgressState -> val tied = tie(); if (tied == null) ProgressRules.finishHeard(s) else if (s.localRevision == tied && s.status != codes.noli.sniffreader.domain.ReadStatus.FINISHED) ProgressRules.finish(s, now, explicit = true) else s }
        if (change(account, bookId, audio = audio, how = how)?.dirty == true) send(account.key, bookId)
    }

    /**
     * How a book's state changes, everywhere: read, change and save, with nothing in between, and never half. A page she
     * just turned is saved first, so [how] always sees it. Null, and nothing changes, when the account is gone or [by]
     * isn't the book's reader any more.
     *
     * [follow]: does the reader have to go where the new state opens? It takes no turns from before the save until it's
     * there, so she can't save the old page over the new place. [then] runs after the save. If the save fails, the
     * reader is told nothing. [audio]: what changes with it.
     */
    internal suspend fun change(
        account: Account, bookId: Long, by: OpenBook? = null,
        follow: (OpenBook, ProgressState) -> Boolean = { _, _ -> false },
        then: OpenBook.(ProgressState) -> Unit = {},
        audio: Alongside = Alongside(),
        action: String? = null,
        bookmark: Place? = null,
        how: (ProgressState) -> ProgressState,
    ): ProgressState? {
        val positions = native?.takeIf { bookId >= PAGEHOUND_IDS }
        // Together can already be holding BookTexts while it takes the book and recording locks.
        // Compute a direct turn's coordinates in that same order, outside both locks and Room.
        val candidate = if (positions == null || audio.save != null && bookmark == null) null
            else bookmark ?: by?.awaiting() ?: left[name(account, bookId)] ?: by?.visible()?.takeIf { action == "complete" }
        val prepared = candidate?.let { positions?.capture(account, bookId, it) }
        return locks.withLock(account.key, bookId) { withContext(NonCancellable) { audio.around change@{
            val name = name(account, bookId)
            val book = open[name]
            if (!accounts.isCurrent(account) || by != null && by !== book) return@change null
            val before = state(account, bookId)
            val next = { page: Place? -> how(if (page == null) before else ProgressRules.localSave(before, page)) }
            val step = book?.step(left[name], next) { follow(book, it) } ?: OpenBook.Step(left[name], next(left[name]), false)
            try {
                val page = step.state != before
                val was = step.page?.let { ProgressRules.localSave(before, it) } ?: before
                if (positions != null && page) {
                    // Together may be saving a voice turn. Only an actual pending tap, mark or
                    // explicit undo creates an outbound operation. A derived turn stays local.
                    val direct = action ?: if (was != before) "read" else null
                    positions.savePage(account, bookId, before, step.state, direct, prepared) {
                        audio.save?.invoke(was, step.state != was)
                    }
                } else if (audio.save != null) dao.together {
                    if (page) save(account, bookId, step.state)
                    audio.save.invoke(was, step.state != was)
                } else if (page) save(account, bookId, step.state)
            } catch (e: Exception) {
                step.page?.let { left[name] = it } // A full disk, say. The next page turn tries again.
                book?.unfreeze()
                throw e
            }
            // A page turned after listening also counts when the reader has stayed open.
            if (step.page != null || bookmark != null) quietly("book $bookId: reading time wasn't noted") {
                dao.setOpened(account.key, bookId, now())
            }
            left.remove(name)
            book?.saved(step.state)
            if (step.moves) book?.goTo(step.state)
            book?.then(step.state)
            step.state
        } } }
    }

    // ---- the network ----

    /**
     * Reads the server's copy for a downloaded book, and queues what the table says to send: a mark she made before the
     * book was here, for example. Throws [ServerException] when the GET fails; nothing changed then.
     */
    suspend fun hydrate(account: Account, bookId: Long) {
        if (native != null || !account.hasServer) return
        if (traffic.withLock(account.key, bookId) { get(account, bookId) } == true) queuePush(account.key, bookId)
    }

    /** GET, then the table. Returns whether the table says to push, or null when the book or account is gone. Needs [traffic]. */
    private suspend fun get(account: Account, bookId: Long, opening: Boolean = false): Boolean? {
        val md5 = dao.book(account.key, bookId)?.partialMd5 ?: return null
        val server = cwa.progress(account, md5)
        if (dao.book(account.key, bookId) == null) return null
        var result: GetResult? = null
        change(account, bookId,
            follow = { book, after -> result!!.row == 3 && book.isElsewhere(after) },
            then = { if (opening) ask(it.conflict) },
        ) { state -> ProgressRules.applyGet(state, server, account.deviceId).also { result = it }.state }
        val r = result ?: return null
        SrLog.i("progress", "book $bookId: server=${server?.percentage} row=${r.row} push=${r.push}")
        return r.push
    }

    /** Sends unsent progress, always after a fresh GET. */
    suspend fun push(accountKey: String, bookId: Long): PushResult {
        if (native != null) return PushResult.NOTHING_TO_SEND
        val account = accounts.current()?.takeIf { it.key == accountKey } ?: return dropped(bookId, "another account is signed in")
        if (!account.hasServer) return PushResult.NOTHING_TO_SEND
        if (!state(account, bookId).dirty) return PushResult.NOTHING_TO_SEND
        return try {
            traffic.withLock(accountKey, bookId) { send(account, bookId) }
        } catch (e: ServerException.Unauthorized) {
            accounts.setExpired(account)
            PushResult.RETRY
        } catch (e: ServerException) {
            SrLog.w("progress", "book $bookId: push failed: ${e.message}")
            PushResult.RETRY
        }
    }

    private suspend fun send(account: Account, bookId: Long): PushResult {
        val book = dao.book(account.key, bookId) ?: return PushResult.NOTHING_TO_SEND
        // The file isn't needed: a removed book still sends what she read.
        if (book.partialMd5 == null) return PushResult.NOTHING_TO_SEND // Never downloaded. Its download asks again.
        if (book.lastSpineIndex == null) {
            SrLog.w("progress", "book $bookId: its chapters couldn't be counted, so its progress stays here")
            return PushResult.NOTHING_TO_SEND
        }
        when (get(account, bookId)) {
            null -> return dropped(bookId, "the book or the account is gone")
            false -> return PushResult.NOTHING_TO_SEND
            true -> {}
        }
        val snapshot = change(account, bookId) { it } ?: return dropped(bookId, "another account is signed in")
        // The GET above hydrated the book. A conflict, or no unsent change, stops here.
        if (!snapshot.hydrated || !snapshot.dirty || snapshot.conflict != null) return PushResult.NOTHING_TO_SEND
        val payload = ProgressRules.payload(snapshot, book.lastSpineIndex)
        if (payload == null) {
            SrLog.w("progress", "book $bookId: her chapter isn't in the book's list, so her place stays here")
            return PushResult.NOTHING_TO_SEND
        }
        if (!accounts.isCurrent(account)) return dropped(bookId, "another account is signed in")
        cwa.putProgress(account, book.partialMd5, payload.progress, payload.percentage)
        change(account, bookId) {
            ProgressRules.afterPush(it, snapshot.localRevision, ServerRecord(payload.progress, payload.percentage, null, account.deviceId))
        }
        SrLog.i("progress", "book $bookId: pushed ${payload.percentage} ${payload.progress}")
        return PushResult.SENT
    }

    private fun dropped(bookId: Long, why: String): PushResult {
        SrLog.i("progress", "book $bookId: push dropped: $why")
        return PushResult.DROPPED
    }

    /** Where she is in it, for a note. */
    internal suspend fun placeOf(account: Account, bookId: Long): ProgressState = state(account, bookId)

    private suspend fun state(account: Account, bookId: Long) =
        dao.state(account.key, bookId)?.toState() ?: ProgressState()

    private suspend fun save(account: Account, bookId: Long, state: ProgressState) =
        dao.saveState(ReadingStateEntity.of(account.key, bookId, state))
}
