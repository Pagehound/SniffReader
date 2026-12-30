package codes.noli.sniffreader.domain

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How far Pagehound is with measuring the audiobooks she can open. Every id is the server's own for the recording. */
data class WaveformStatus(
    val ready: Int, val total: Int, val waiting: Int,
    val current: String? = null,
    val secondsLeft: Long? = null,
    /** The rest waits for the hours an administrator chose. */
    val resting: Boolean = false,
    /** When it's tried again, in milliseconds. */
    val failed: Map<String, Long> = emptyMap(),
    val retrying: List<String> = emptyList(),
    /** Too long. Nothing can be done about it. */
    val unavailable: Set<String> = emptySet(),
) {
    /** Until something else happens there's no reason to ask again. */
    val settled get() = waiting == 0 || resting && current == null
}

/** [busy] until the server has said how things are since. [lost]: there was no answer, though it may have arrived.
 * [attempt] tells it from an earlier one, which may have been another login's. */
data class WaveformRetry(val recording: String, val busy: Boolean = true, val lost: Boolean = false, val attempt: Int = 0)

/** What's known of it, and who wants to know. */
interface WaveformNews {
    /** Null while offline or signed out, and on a server that doesn't say. */
    val status: StateFlow<WaveformStatus?>
    /** Held by a screen for as long as it's in front. [recording]: the one it's waiting for. What's known stays when it lets go. */
    suspend fun watch(recording: String? = null)
    /** The last thing she asked to be tried again, also after the screen was closed and opened. */
    val retry: StateFlow<WaveformRetry?>
    /** [WaveformWork.ALL], or one recording. Ignored while another one is busy. */
    fun tryAgain(recording: String)

    object None : WaveformNews {
        override val status = MutableStateFlow<WaveformStatus?>(null)
        override suspend fun watch(recording: String?) { awaitCancellation() }
        override val retry = MutableStateFlow<WaveformRetry?>(null)
        override fun tryAgain(recording: String) {}
    }
}

enum class WaveformState(val label: String) {
    READY("Ready"), UNAVAILABLE("Not available"), DRAWING("Drawing now"), FAILED("Needs attention"), WAITING("Waiting to start")
}

/** One recording on the shelf, by the server's id. [measured]: its waveform is ready, and the catalog has it. */
data class WaveformBook(val recording: String, val bookId: Long, val title: String, val measured: Boolean)

/** Something Sniff Reader or Pagehound does for a book. Without a [bookId] it stands alone. */
data class BookJob(val bookId: Long?, val title: String, val detail: String?)

/** Everything about one book, under one title. */
data class WorkGroup(
    val bookId: Long?, val title: String, val lines: List<String>,
    /** The recording to try again. Blank: all of them. */
    val retry: String? = null,
)

data class WaveformSummary(val count: String, val rest: String?, /** Null once nothing is waiting. */ val part: Double?)

/** The words and the order that Pagehound's web page and its other apps use too. */
object WaveformWork {
    /** More than these are one entry: a drive that's offline fails many books at once. */
    private const val LISTED = 3
    private const val HOUR = 3_600_000L
    const val ALL = ""

    fun state(s: WaveformStatus, recording: String, measured: Boolean) = when {
        measured -> WaveformState.READY
        recording in s.unavailable -> WaveformState.UNAVAILABLE
        recording == s.current -> WaveformState.DRAWING
        recording in s.failed -> WaveformState.FAILED
        else -> WaveformState.WAITING
    }

    /** Why there's an even line in the player. */
    fun note(s: WaveformStatus, recording: String, measured: Boolean): String? = when (state(s, recording, measured)) {
        WaveformState.READY -> null
        WaveformState.UNAVAILABLE -> "This recording is too long for a waveform."
        WaveformState.DRAWING -> "Drawing this book’s waveform now."
        WaveformState.FAILED -> "Couldn’t draw this book’s waveform."
        // Nothing waits any more, so it's done, and the catalog is about to say so.
        WaveformState.WAITING -> if (s.waiting == 0) null
            else if (s.resting) "Waveform waiting for your server’s analysis hours."
            else "Waveform waiting its turn."
    }

    fun summary(s: WaveformStatus): WaveformSummary? {
        if (s.total == 0) return null
        if (s.ready == s.total) return WaveformSummary("All ${s.total} ready", null, null)
        val left = if (s.waiting == 0) null else "${s.waiting} left to draw" + when {
            s.resting -> " during the analysis hours set in Administration"
            s.secondsLeft == null -> ""
            s.secondsLeft < 60 -> ", less than a minute"
            else -> ", about ${AudioRules.duration(s.secondsLeft.toDouble())}"
        }
        val failed = when (s.failed.size) { 0 -> null; 1 -> "1 needs attention"; else -> "${s.failed.size} need attention" }
        return WaveformSummary("${s.ready} of ${s.total} ready", listOfNotNull(left, failed).joinToString(" · ").ifEmpty { null },
            if (s.waiting > 0) s.ready.toDouble() / s.total else null)
    }

    private fun again(at: Long, now: Long): String {
        val left = at - now
        val hours = (left + HOUR / 2) / HOUR
        return if (left < HOUR) "within the hour" else if (hours == 1L) "in about an hour" else "in about $hours hours"
    }

    private fun lines(s: WaveformStatus, book: WaveformBook, now: Long): List<String> {
        val state = state(s, book.recording, book.measured)
        return if (state == WaveformState.READY) listOf("Waveform ready") else listOfNotNull("Waveform · ${state.label}", when (state) {
            WaveformState.FAILED -> "Couldn’t read the audio. Check that its file is available. Pagehound will queue another try ${again(s.failed.getValue(book.recording), now)}."
            WaveformState.WAITING -> if (s.resting) "It will start during the analysis hours set in Administration." else null
            WaveformState.UNAVAILABLE -> "This recording is too long for a waveform."
            else -> null
        })
    }

    /** Each book once: those with news about their waveform first, then the others as [work] has them. */
    fun arrange(work: List<BookJob>, status: WaveformStatus?, books: List<WaveformBook>, now: Long): List<WorkGroup> {
        val jobs = LinkedHashMap<Any, MutableList<BookJob>>()
        work.forEachIndexed { i, w -> jobs.getOrPut(w.bookId ?: "alone $i") { mutableListOf() } += w }
        fun lines(key: Any) = jobs[key].orEmpty().mapNotNull { it.detail }
        if (status == null) return jobs.map { (key, all) -> WorkGroup(all[0].bookId, all[0].title, lines(key)) }

        val known = books.associateBy { it.recording }
        val byBook = books.associateBy { it.bookId }
        val many = status.failed.size > LISTED
        // One button covers them all when they share an entry.
        fun retry(b: WaveformBook) = b.recording.takeIf { !many && state(status, it, b.measured) == WaveformState.FAILED }
        fun listed(ids: Collection<String>) = ids.mapNotNull(known::get)
            .filter { state(status, it.recording, it.measured) !in setOf(WaveformState.READY, WaveformState.UNAVAILABLE) }
        val current = listed(listOfNotNull(status.current))
        val failed = if (many) emptyList() else listed(status.failed.keys)
        val retrying = if (status.retrying.size > LISTED) emptyList() else listed(status.retrying)
        val done = mutableSetOf<Any>()
        fun first(from: List<WaveformBook>) = from.filter { done.add(it.bookId) }.map { b ->
            WorkGroup(b.bookId, b.title, lines(status, b, now) + lines(b.bookId), retry(b))
        }
        val news = first(current) + (if (many) listOf(WorkGroup(null, "${status.failed.size} books couldn’t be read",
            listOf("Pagehound needs their audio to draw a waveform. Check that the files are available. It will queue another try after a day."), ALL)) else emptyList()) +
            first(failed) + first(retrying)
        return news + jobs.filterKeys { it !in done }.map { (key, all) ->
            val b = all[0].bookId?.let(byBook::get)
            WorkGroup(all[0].bookId, all[0].title, lines(key) + b?.let { lines(status, it, now) }.orEmpty(), b?.let(::retry))
        }
    }
}
