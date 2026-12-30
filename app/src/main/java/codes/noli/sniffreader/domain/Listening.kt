package codes.noli.sniffreader.domain

import kotlin.math.abs

/** One place on the Audiobookshelf server. [at] is its own time for it. */
data class ServerListening(val seconds: Double, val finished: Boolean, val at: Long? = null)

/** What the server will have once a change has arrived, and which of our changes that was. */
data class SentListening(val seconds: Double, val finished: Boolean, val revision: Long)

/** Everything we know about one recording's place. */
data class ListeningState(
    /** Null as long as nobody knows a place. */
    val seconds: Double? = null,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    /** She has heard it to the end before, and is hearing it again. */
    val wasFinished: Boolean = false,
    val finishedAt: Long? = null,
    val dirty: Boolean = false,
    val markPending: Boolean = false,
    /** It only moved because the page did. Then what her phone has heard since is worth more. */
    val onlyFollowed: Boolean = false,
    val localRevision: Long = 0,
    val hydrated: Boolean = false,
    /** The last server copy we agreed with. */
    val lastServer: ServerListening? = null,
    val sending: SentListening? = null,
    /** The server's record was made by a place that only followed, and still has the present time. */
    val backdate: Boolean = false,
    /** A server copy she still has to say yes or no to. Blocks sending. */
    val conflict: ServerListening? = null,
    val lastListenedAt: Long? = null,
    /** Where the voice was last started. */
    val startedAt: Double? = null,
) {
    /** Hers, or as good as: it was finished once. */
    val isDone get() = status == ReadStatus.FINISHED || wasFinished
}

data class ListeningGet(val row: Int, val state: ListeningState, val push: Boolean)

/** What a PATCH says. [seconds] null: only whether it's finished. [at]: the time to give it, when it only followed. */
data class ListeningPatch(val seconds: Double?, val finished: Boolean?, val at: Long? = null)

object ListeningRules {
    /** Pagehound counts the last ten seconds, including the boundary. Short
     * recordings finish only at their actual duration. */
    const val END = 10.0
    private const val SHORT = 15.0
    fun isEnd(seconds: Double, length: Double) = length > 0 && (seconds >= length || length > SHORT && length - seconds <= END)
    /** As far as she can jump. Only hearing it finishes a recording. */
    fun lastJump(length: Double) = (length - if (length > SHORT) END + .5 else 1.0).coerceAtLeast(0.0)

    /** If either is finished both have to be, whatever their time. */
    private fun same(aSeconds: Double, aFinished: Boolean, b: ServerListening) = if (aFinished || b.finished) aFinished == b.finished else abs(aSeconds - b.seconds) <= 1
    private fun same(a: ServerListening?, b: ServerListening) = a != null && same(a.seconds, a.finished, b)
    private fun same(a: SentListening?, b: ServerListening) = a != null && same(a.seconds, a.finished, b)

    /**
     * The plan's table, top to bottom. [server] is null when the server has no record. Only call this for a successful
     * GET. [addedAt] is when the recording came to the server. While it's [playing], no other place is just taken: she
     * is asked once she pauses.
     */
    fun applyGet(before: ListeningState, server: ServerListening?, addedAt: Long = 0, playing: Boolean = false): ListeningGet {
        // An answer that got lost: what we sent is there. If nothing changed here since, there's nothing left to send.
        val arrived = server != null && same(before.sending, server) && before.sending!!.revision == before.localRevision
        val s = before.copy(hydrated = true, sending = null, dirty = before.dirty && !arrived, markPending = before.markPending && !arrived,
            backdate = before.backdate && server != null && server.at != oldest(addedAt))
        val push = s.dirty || s.backdate
        return when {
            s.markPending -> ListeningGet(1, s.copy(lastServer = server, conflict = null), push = true)
            server == null -> ListeningGet(2, s.copy(lastServer = null, conflict = null), push)
            // While it plays, a place at the very start is only noted. Any other one has to wait.
            s.seconds == null && s.status == ReadStatus.NOT_STARTED && playing && same(0.0, false, server) -> ListeningGet(3, s.copy(lastServer = server, conflict = null), push)
            s.seconds == null && s.status == ReadStatus.NOT_STARTED && !playing -> ListeningGet(3, take(s, server), push = false)
            same(s.lastServer, server) || same(before.sending, server) -> ListeningGet(4, s.copy(lastServer = server, conflict = null), push)
            (!s.dirty || s.onlyFollowed) && !playing -> ListeningGet(5, take(s, server), push = false)
            else -> ListeningGet(6, s.copy(conflict = server), push = false)
        }
    }

    /** Takes the server's place. A move counts as a change, so whatever still works from before it leaves the recording alone. */
    fun take(s: ListeningState, server: ServerListening): ListeningState {
        val status = if (server.finished) ReadStatus.FINISHED else if (server.seconds > 0) ReadStatus.READING else ReadStatus.NOT_STARTED
        val moves = abs((s.seconds ?: 0.0) - server.seconds) > 1 || s.status != status
        return s.copy(
            seconds = server.seconds, status = status,
            // Started again on the phone, it's still a book she has finished. Set back to the start, it isn't.
            wasFinished = status == ReadStatus.READING && s.isDone,
            finishedAt = s.finishedAt.takeIf { status == ReadStatus.FINISHED },
            dirty = false, markPending = false, onlyFollowed = false, backdate = false, conflict = null, lastServer = server,
            localRevision = if (moves) s.localRevision + 1 else s.localRevision,
        )
    }

    // ---- what she does herself ----

    /** The voice is at [seconds] of [length]. */
    fun heard(s: ListeningState, seconds: Double, length: Double, now: Long): ListeningState {
        if (isEnd(seconds, length)) return if (s.status == ReadStatus.FINISHED && isEnd(s.seconds ?: 0.0, length)) s
            else finish(s, length, now, explicit = false)
        if (s.status == ReadStatus.FINISHED && (s.seconds ?: 0.0) == seconds) return s
        if (s.seconds == seconds && s.status == ReadStatus.READING) return if (s.onlyFollowed || s.backdate) s.copy(onlyFollowed = false, backdate = false) else s // From here on it's hers.
        return s.copy(seconds = seconds, status = ReadStatus.READING, wasFinished = s.isDone, dirty = true, onlyFollowed = false, backdate = false,
            localRevision = s.localRevision + 1, lastListenedAt = now)
    }

    /** Completion is independent of position. Replay the credits from the beginning,
     * even if this recording was marked unfinished after the natural end. */
    fun begin(s: ListeningState, length: Double) =
        (s.seconds ?: 0.0).takeUnless { isEnd(it, length) }?.coerceIn(0.0, length.coerceAtLeast(0.0)) ?: 0.0

    /** She starts the voice at [seconds]. Nothing has been heard yet, but from here on it's hers, whoever put it there. */
    fun started(s: ListeningState, seconds: Double, now: Long) = s.copy(startedAt = seconds, lastListenedAt = now, onlyFollowed = false, backdate = false)

    /** [explicit]: her mark, which wins over whatever the server has. Hearing the end doesn't. */
    fun finish(s: ListeningState, length: Double, now: Long, explicit: Boolean) = s.copy(
        seconds = length, status = ReadStatus.FINISHED, wasFinished = false, finishedAt = now, dirty = true, markPending = explicit || s.markPending,
        onlyFollowed = false, backdate = false, conflict = if (explicit) null else s.conflict, localRevision = s.localRevision + 1,
    )

    fun markUnread(s: ListeningState) = s.copy(
        seconds = 0.0, status = ReadStatus.NOT_STARTED, wasFinished = false, finishedAt = null, dirty = true, markPending = true,
        onlyFollowed = false, backdate = false, conflict = null, localRevision = s.localRevision + 1, startedAt = null,
    )

    /** She answered Go there to the copy [shown]. Nothing is left to send. */
    fun goThere(s: ListeningState, shown: ServerListening) = take(s, shown).copy(localRevision = s.localRevision + 1)

    /** Stay here: ours stays, and gets sent. */
    fun stayHere(s: ListeningState, shown: ServerListening) =
        s.copy(lastServer = shown, conflict = null, onlyFollowed = false, backdate = false, dirty = true, localRevision = s.localRevision + 1)

    // ---- to the server ----

    /** It ignores 0. */
    private fun oldest(addedAt: Long) = maxOf(1, addedAt)

    /**
     * What to send, given what the server has right now. Empty: it says the same already. More than one: in this order.
     * [addedAt] is when the recording came to the server, older than anything heard.
     */
    fun patches(s: ListeningState, server: ServerListening?, addedAt: Long): List<ListeningPatch> {
        val seconds = s.seconds ?: 0.0
        return when (s.status) {
            ReadStatus.FINISHED -> if (server?.finished == true) emptyList() else listOf(ListeningPatch(null, true))
            ReadStatus.NOT_STARTED -> when {
                server == null -> emptyList()
                server.finished -> listOf(ListeningPatch(null, false)) // That sets its time to 0 too.
                server.seconds == 0.0 -> emptyList()
                else -> listOf(ListeningPatch(0.0, null))
            }
            ReadStatus.READING -> {
                // The server takes back a finish when the time is another one, and ignores the same.
                val other = if (server?.finished == true && abs(server.seconds - seconds) < .005) seconds + .01 else seconds
                when {
                    !s.onlyFollowed -> listOf(ListeningPatch(other, null))
                    // A new record always gets the present time, so a second one follows.
                    server == null -> listOf(ListeningPatch(other, null), ListeningPatch(other, null, oldest(addedAt)))
                    s.backdate -> listOf(ListeningPatch(other, null, oldest(addedAt)))
                    else -> listOf(ListeningPatch(other, null, (server.at ?: 0) + 1))
                }
            }
        }
    }

    /** What the server has after those. Kept before they're sent. */
    fun sending(s: ListeningState, patches: List<ListeningPatch>, server: ServerListening?, length: Double): SentListening {
        val last = patches.last()
        val seconds = last.seconds ?: if (last.finished == false) 0.0 else server?.seconds ?: 0.0
        return SentListening(seconds, last.finished ?: isEnd(seconds, length), s.localRevision)
    }
}
