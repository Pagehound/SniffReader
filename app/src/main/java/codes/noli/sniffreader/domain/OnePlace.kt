package codes.noli.sniffreader.domain

import kotlinx.serialization.Serializable
import kotlin.math.abs

/** What happens to the page when she listens, and to the audio when she reads. */
enum class Places { TOGETHER, ASK, APART }

/** The page and the voice. */
enum class Side { PAGE, AUDIO }

/**
 * When the two were last at the same words: the revision of each, the word, and the second it's spoken. [led] is the one
 * she had moved there; the other one followed. Null: both were there by themselves.
 */
data class Tie(val page: Long, val audio: Long, val word: Int?, val second: Double, val led: Side? = null)

/**
 * What the page was before it gave way for the first time since she moved it herself. Nothing she had is ever gone
 * without one. [second] is where the audio was that belongs to it, if anything did, and [tied] says that they were at the same words.
 */
@Serializable
data class PageNote(val place: Place? = null, val server: ServerRecord? = null, val status: ReadStatus, val progress: Double, val finishedAt: Long? = null, val second: Double? = null, val word: Int? = null, val tied: Boolean = false)

/** If she never had a page of her own here, only the server's copy, it's the page that means. Going back would otherwise open the server's newest copy, and could send nothing. */
suspend fun PageNote.lookedUp(page: suspend (ServerRecord) -> Place?): PageNote = if (place == null && server != null) page(server)?.let { copy(place = it, server = null) } ?: this else this

/** The same for the audio. [page] is the one that belongs to it. */
@Serializable
data class AudioNote(val seconds: Double?, val status: ReadStatus, val wasFinished: Boolean = false, val finishedAt: Long? = null, val page: Place? = null, val word: Int? = null, val tied: Boolean = false)

private val NOTES = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
fun PageNote.asText(): String = NOTES.encodeToString(PageNote.serializer(), this)
fun AudioNote.asText(): String = NOTES.encodeToString(AudioNote.serializer(), this)
/** Null for one that can't be read any more. */
fun pageNote(text: String?): PageNote? = text?.let { runCatching { NOTES.decodeFromString(PageNote.serializer(), it) }.getOrNull() }
fun audioNote(text: String?): AudioNote? = text?.let { runCatching { NOTES.decodeFromString(AudioNote.serializer(), it) }.getOrNull() }

/** What has to happen when both are looked at. [BOTH_MOVED]: at the same page they're tied, otherwise she's asked. */
enum class Step { NOTHING, PAGE_FOLLOWS, AUDIO_FOLLOWS, BOTH_MOVED }

/** Synchronizing reading and listening. No clocks: a side has moved when its revision is another one than at the tie. */
object OnePlace {
    /** Following never goes closer to the end, so it never finishes anything. */
    const val BEFORE_END = 15.0
    /** Seconds. Less than the shortest skip there is to choose, so one of those always counts. */
    private const val BARELY = 9.0

    private fun isUntouched(p: ProgressState) = p.status == ReadStatus.NOT_STARTED && p.locatorJson == null && p.totalProgression == 0.0
    private fun isUntouched(a: ListeningState) = a.status == ReadStatus.NOT_STARTED && (a.seconds ?: 0.0) == 0.0

    fun hasMoved(tie: Tie?, page: ProgressState) = if (tie == null) !isUntouched(page) else page.localRevision != tie.page
    fun hasMoved(tie: Tie?, audio: ListeningState) = if (tie == null) !isUntouched(audio) else audio.localRevision != tie.audio

    /** [isProven]: the voice was found in this ebook. [asksPage]: the books come from a server, which has to answer first. */
    fun step(places: Places, isProven: Boolean, tie: Tie?, page: ProgressState, audio: ListeningState, asksPage: Boolean): Step {
        if (places == Places.APART || !isProven) return Step.NOTHING
        // Both servers first, and their questions. Otherwise her phone's place would only turn up after this one was moved.
        if (asksPage && !page.hydrated || !audio.hydrated || page.conflict != null || audio.conflict != null) return Step.NOTHING
        if (page.status == ReadStatus.FINISHED || audio.status == ReadStatus.FINISHED) return Step.NOTHING
        val p = hasMoved(tie, page); val a = hasMoved(tie, audio)
        return when { p && a -> if (hasBarelyPlayed(tie, audio)) Step.AUDIO_FOLLOWS else Step.BOTH_MOVED; a -> Step.PAGE_FOLLOWS; p -> Step.AUDIO_FOLLOWS; else -> Step.NOTHING }
    }

    /**
     * She tapped Play and then Pause: the voice began here where the two were together, and has read a few seconds from
     * there on. If she has read on since, that's no reason to ask. A skip, or a place from her phone, is one.
     */
    private fun hasBarelyPlayed(tie: Tie?, audio: ListeningState): Boolean {
        val from = audio.startedAt ?: return false; val at = audio.seconds ?: return false
        return tie != null && audio.status == ReadStatus.READING && from in tie.second - 1..at && at < tie.second + BARELY
    }

    // ---- following ----

    /** As one of her own pages, but it finishes nothing. A finished book keeps its mark. */
    fun follow(page: ProgressState, to: Place) = ProgressRules.localSave(page, to)

    /** [asked]: she has said so. Then it's her move, and not just one that came along. */
    fun follow(audio: ListeningState, to: Double, length: Double, asked: Boolean): ListeningState {
        val at = to.coerceIn(0.0, (length - BEFORE_END).coerceAtLeast(0.0))
        if (audio.seconds != null && abs(audio.seconds - at) < .05 && audio.status == ReadStatus.READING) return audio
        // What she has heard here and nobody knows yet is worth more than the page's place: it stays hers, with the new second.
        val only = !asked && (!audio.dirty || audio.onlyFollowed)
        return audio.copy(seconds = at, status = ReadStatus.READING, wasFinished = audio.isDone, dirty = true, onlyFollowed = only, backdate = audio.backdate && only, localRevision = audio.localRevision + 1)
    }

    // ---- the way back ----

    /** Has she moved this side herself since it last followed? Then its place is worth a note before it gives way. */
    private fun isHers(side: Side, tie: Tie?, moved: Boolean) = tie == null || moved || tie.led != other(side)
    private fun other(side: Side) = if (side == Side.PAGE) Side.AUDIO else Side.PAGE

    /** For the page before it gives way. The old one stays while the page only ever followed. Null: she had nothing there. */
    fun note(old: PageNote?, tie: Tie?, page: ProgressState, heardAt: Double? = null): PageNote? {
        val moved = hasMoved(tie, page)
        if (!isHers(Side.PAGE, tie, moved)) return old
        if (isUntouched(page)) return null
        val still = tie?.takeIf { !moved }
        return PageNote(page.locatorJson?.let { Place(it, page.spineIndex, page.totalProgression) }, if (page.locatorJson == null) page.baseline else null, page.status, page.totalProgression, page.finishedAt,
            second = still?.second ?: heardAt, word = still?.word, tied = still != null)
    }

    /** For the audio before it gives way. [page]: where the page was at the tie. */
    fun note(old: AudioNote?, tie: Tie?, audio: ListeningState, page: Place? = null): AudioNote? {
        val moved = hasMoved(tie, audio)
        if (!isHers(Side.AUDIO, tie, moved)) return old
        if (isUntouched(audio)) return null
        val still = tie?.takeIf { !moved }
        return AudioNote(audio.seconds, audio.status, audio.wasFinished, audio.finishedAt, page = page.takeIf { still != null }, word = still?.word, tied = still != null && page != null)
    }

    /** Is there anything to go back to? */
    fun differs(note: PageNote, page: ProgressState) = note.status != page.status || abs(note.progress - page.totalProgression) > .0005 || note.place != null && note.place.locatorJson != page.locatorJson
    fun differs(note: AudioNote, audio: ListeningState) = note.status != audio.status || abs((note.seconds ?: 0.0) - (audio.seconds ?: 0.0)) > 30

    /** Going back is her own move, a finish included: that's taken back like a mark. */
    fun goBack(page: ProgressState, to: PageNote): ProgressState = page.copy(
        locatorJson = to.place?.locatorJson, spineIndex = to.place?.spineIndex, totalProgression = to.progress, status = to.status, finishedAt = to.finishedAt,
        baseline = if (to.place == null && to.server != null) to.server else page.baseline,
        dirty = true, markPending = page.markPending || page.status == ReadStatus.FINISHED && to.status != ReadStatus.FINISHED, conflict = null, localRevision = page.localRevision + 1)

    fun goBack(audio: ListeningState, to: AudioNote): ListeningState = audio.copy(
        seconds = to.seconds, status = to.status, wasFinished = to.wasFinished, finishedAt = to.finishedAt,
        dirty = true, markPending = audio.markPending || audio.status == ReadStatus.FINISHED && to.status != ReadStatus.FINISHED, onlyFollowed = false, backdate = false, conflict = null, localRevision = audio.localRevision + 1)

    // ---- her phone's place takes the place of one that only followed ----

    /**
     * [taken]: a place came from the server over ours, which had only followed the page. If ours had never been sent, or
     * the new one lies before it, the page has gone on by itself since: the tie goes, both have moved, and she's asked.
     * If it lies after it, she has listened on from there, and the page follows. A finish lies after everything.
     */
    fun keepsTie(before: ListeningState, taken: ListeningState): Boolean =
        !before.onlyFollowed || !before.dirty && (taken.status == ReadStatus.FINISHED || (taken.seconds ?: 0.0) >= (before.seconds ?: 0.0))
}
