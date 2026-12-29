package codes.noli.sniffreader.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

/** The pages the voice turns. All words are numbers in the whole book ([BookText]). */
interface FollowedPages {
    /** The words on the page that's showing. Empty for a picture. Null while there's none: it's on its way, or something covers it. */
    suspend fun words(): IntRange?
    /** The next page. False when it can't be turned right now. */
    suspend fun next(): Boolean
    /** The page that shows [word]. */
    suspend fun go(word: Int): Boolean
    /** The page is where the voice is: [word] at [second]. */
    suspend fun arrived(word: Int, second: Double)
}

/** The voice, as the pages see it. */
interface FollowedVoice {
    val isOn: Boolean
    /** In the whole recording. */
    val position: Double
    val speed: Float
}

/** WITH: the pages turn by themselves. AWAY: she has turned one herself, and they stay with her. UNSURE: the voice reads something that isn't in the book, or it can't be understood. */
enum class Following { WITH, AWAY, UNSURE }

/**
 * Turns the page when its last word is over. It never turns by a guess: it listens to the seconds in which the last
 * words of the page should come, a page ahead of the voice, and goes by where they really are.
 */
class Follow(
    private val pages: FollowedPages,
    private val voice: FollowedVoice,
    /** The words of the book in the seconds from [start] on, with [near] to settle it where two places fit. Null when it isn't sure. Throws [IOException] without a network. */
    private val hear: suspend (start: Double, near: IntRange?) -> List<Spoken>?,
    private val lastWord: Int,
    private val wait: suspend (ms: Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val log: (String) -> Unit = {},
    /** She had turned a page herself before the screen went off. */
    isAway: Boolean = false,
    /** What was heard of the whole recording beforehand. Where that's enough, nothing has to be listened to. */
    private val beforehand: Known? = null,
) {
    private val _state = MutableStateFlow(if (isAway) Following.AWAY else Following.WITH)
    val state: StateFlow<Following> = _state

    /** Where the voice was last heard, and how fast it reads. */
    private var anchor: Spoken? = null
    private var pace = Seek.PACE
    /** Where the voice was once, also before a skip. It says in which part of the book to look first. */
    private var hint: Spoken? = null
    private var last: List<Spoken> = emptyList()
    /** The page's first word and its last one, with their seconds, as far as they're known. */
    private var from: Spoken? = null
    private var to: Spoken? = null

    /** The word that's being read right now, give or take a second or two. Null while the pages don't turn with the voice. */
    fun word(): Int? {
        return if (_state.value == Following.WITH) wordAt(voice.position) else null
    }
    /** The word that was heard at a second. */
    fun heardWordAt(second: Double): Int? = beforehand?.wordAt(second) ?: Known(last).wordAt(second)
    /** The word at a second near by, by the page's first and last word. It's only for the bar. */
    private fun wordAt(at: Double): Int? {
        if (beforehand?.mapped == true) return beforehand.wordAt(at)
        beforehand?.wordAt(at)?.let { return it }
        val a = from; val b = to
        if (a != null && b != null && b.word > a.word && b.at > a.at && at in a.at - 3..b.at + 3) return (a.word + (at - a.at) / (b.at - a.at) * (b.word - a.word)).toInt().coerceIn(a.word, b.word)
        return expected(at)
    }
    /** The words of the page the voice was last found on, or just the one it was found at. Null as soon as either goes elsewhere. */
    @Volatile var page: IntRange? = null; private set

    /** Where the voice was when it came to [page]. */
    @Volatile private var found = 0.0

    /** Is the voice on [page] at this second? It may have been skipped on since, also by a headset, and nobody has listened there yet. */
    fun isOn(second: Double): Boolean {
        val p = page ?: return false
        if (beforehand?.mapped == true) return beforehand.wordAt(second)?.let { it in p } == true
        // Right after a turn, in the pause before the page's first word, it's still at the last one of the page before.
        heardWordAt(second)?.let { return it in p || it in p.first - NEARLY until p.first && second >= found - 3 }
        return second in found - 3..(to?.at ?: (found + SAMPLE)) + 3
    }

    /** She did something with the page or the voice. What was planned doesn't count any more. */
    @Volatile private var news = false

    /** What was on the page when it was last looked at, and the page she's leaving: until another one shows, she isn't back on it. */
    private var seen: IntRange? = null
    private var left: IntRange? = null
    /** For so long it can still be the page she's leaving. After that she has turned back to it, quicker than anyone looked. */
    private var leaving = 0L

    /** She has turned a page or jumped. [far]: to a place in another chapter maybe, and that can take its time. */
    fun turned(far: Boolean = false) { left = seen; leaving = if (far) Long.MAX_VALUE else A_TURN; _state.value = Following.AWAY; page = null; news = true; from = null; to = null }
    /** She has skipped, or the voice was started again: it's elsewhere now. */
    fun skipped() { anchor = null; page = null; news = true; from = null; to = null }
    /** "Go back to it". */
    fun comeBack() { _state.value = Following.WITH; news = true }

    /** Until it's cancelled: while the reader is on screen and the voice is on. */
    suspend fun run() {
        while (true) {
            news = false
            try { step() } catch (e: CancellationException) { throw e } catch (e: IOException) { log("can't listen: ${e.message}, ${e.cause}"); wait(AGAIN) }
        }
    }

    private suspend fun step() {
        if (!voice.isOn) { wait(TICK); return }
        if (beforehand?.mapped == true) return mappedStep(beforehand)
        val shown = (pages.words() ?: return wait(TICK)).also { seen = it }
        if (news) return // She has turned on while that was asked.
        if (_state.value == Following.AWAY) {
            if (left != null) { if (shown == left && leaving > 0) { leaving -= TICK; return wait(TICK) }; left = null }
            // If she comes to the voice's page by herself, it's as before. The pace alone isn't enough for that: her page is hers.
            beforehand?.between(voice.position)?.let { if (it.meets(shown, 0)) _state.value = Following.WITH else wait(TICK); return }
            val guess = expected(voice.position)
            if (guess != null && guess !in shown) return wait(TICK)
            val sure = heardAt(voice.position)
            if (news) return
            if (sure != null && sure.meets(shown, 0)) { _state.value = Following.WITH; return }
            return waitFor(AGAIN)
        }
        if (hint == null && !isPicture(shown)) hint = Spoken(voice.position, shown.first)
        val before = anchor
        val here = place() ?: return unsure()
        if (_state.value == Following.AWAY || news) return
        _state.value = Following.WITH
        val isSure = anchor.let { it != null && it !== before }
        // The pace is only an estimate: right after a turn the voice may seem to be a few words before the page.
        if (!isPicture(shown) && !here.meets(shown, NEARLY)) {
            // Another page, so it has to be known, not estimated.
            val sure = (if (isSure) here else heardAt(voice.position)) ?: return unsure()
            if (news || sure.meets(shown, NEARLY)) return
            if (!goTo(sure.first, voice.position)) return wait(TICK)
            log("went to the voice's page")
            from = null; to = null
            return
        }
        // Only when it came here: the page's first word may be some seconds away, and she can stop the voice before it.
        if (page != shown) { page = shown; found = voice.position }
        // The next page, and maybe a picture or a title after it, up to one with text.
        val end = if (shown.isEmpty()) here.first else shown.last
        if (end >= lastWord) return wait(AGAIN) // Only the end of the recording finishes a book.
        val over = overAt(end) ?: return unsure()
        // Where the voice was when this page was looked at is as good as its first word.
        if (from == null) from = Spoken(voice.position, here.first)
        to = Spoken(over.ends, end)
        // A title or a picture stays until the words after it begin.
        if (!waitUntil(if (isPicture(shown)) over.begins else over.ends)) return
        from = null; to = null
        // The recording leaves something out, maybe more than a page: then on to where it goes on, and not through all of them.
        if (over.next - end > LEFT_OUT) {
            if (!goTo(over.next, over.begins)) wait(TICK)
            return
        }
        if (!pages.next()) return wait(TICK)
        var now = settled() ?: return
        var begins = over.begins
        while (isPicture(now)) {
            if (!now.isEmpty()) begins = overAt(now.last)?.begins ?: return waitFor(AGAIN)
            if (!waitUntil(begins)) return
            if (!pages.next()) return wait(TICK)
            now = settled() ?: return
        }
        if (news) return // She has turned on in the meantime. That page is hers.
        from = Spoken(begins, now.first); page = now; found = voice.position
        pages.arrived(now.first, begins)
    }

    /** No sampling, prediction or early turn across a gap. Only ask Readium for edges when the page can change. */
    private suspend fun mappedStep(map: Known) {
        val word = map.wordAt(voice.position)
        if (word == null) {
            if (_state.value != Following.AWAY) _state.value = Following.UNSURE
            return wait(TICK)
        }
        val shown = page ?: (pages.words() ?: return wait(TICK)).also { seen = it }
        if (news) return
        if (_state.value == Following.AWAY) {
            if (shown == left && leaving > 0) { leaving -= TICK; return wait(TICK) }
            left = null
            if (word !in shown) return wait(TICK)
        }
        // The edition may have changed while this page was open. Recheck once on entry and before a turn.
        if ((page == null || word !in shown) && !map.current()) {
            _state.value = Following.UNSURE
            return wait(TICK)
        }
        if (news) return
        _state.value = Following.WITH
        if (word in shown) page = shown
        else {
            val at = voice.position
            val now = map.wordAt(at)
            if (!news && voice.isOn && now != null && now !in shown && goTo(now, at)) page = null
        }
        wait(TICK)
    }

    /** To the end, also when the voice stops right then. Otherwise a page would be on the screen that nobody has saved. */
    private suspend fun goTo(word: Int, at: Double) = withContext(NonCancellable) { pages.go(word).also { if (it) { page = word..word; found = at; pages.arrived(word, at) } } }

    /** Not if she has done something in the meantime: then it was only given up, and her page stays hers. */
    private suspend fun unsure() { if (!news) { _state.value = Following.UNSURE; waitFor(AGAIN) } }

    private fun IntRange.meets(shown: IntRange, nearly: Int) = !isEmpty() && !shown.isEmpty() && last >= shown.first - nearly && first <= shown.last + nearly

    private fun isPicture(shown: IntRange) = shown.count() < BookText.LEAST

    /** After a turn, until the new page says what's on it. A long chapter takes some seconds. */
    private suspend fun settled(): IntRange? { repeat(200) { if (news) return null; pages.words()?.let { return it }; wait(50) }; return null }

    private fun expected(at: Double): Int? = anchor?.let { (it.word + ((at - it.at) * pace).toInt()).coerceIn(0, lastWord) }

    /** The word the voice is at, or between which ones. Known from the last sample as long as that's not too long ago. */
    private suspend fun place(): IntRange? {
        val at = voice.position
        beforehand?.between(at)?.let { w -> anchor = Spoken(at, w.first); hint = anchor; return w }
        anchor?.takeIf { abs(at - it.at) < TRUST }?.let { return expected(at)?.let { w -> w..w } }
        return heardAt(at)
    }

    private suspend fun heardAt(at: Double): IntRange? {
        var far: List<Spoken>? = null
        // The seconds before: they were heard already, so nothing has to come first.
        for (aside in listOf(0.0, -14.0)) {
            val h = hear((at - SAMPLE + 2 + aside).coerceAtLeast(0.0), near(at)) ?: continue
            // In another part of the book altogether: some lines are in it twice, so two samples have to agree.
            val later = far?.takeIf { fits(h, it) } ?: if (isNear(h)) h else { far = h; continue }
            return Known(learn(later)).run { between(at) ?: wordNear(at)?.let { it..it } }
        }
        return null
    }

    private fun near(at: Double): IntRange? = hint?.let { val by = at - it.at; val word = it.word + (by * Seek.PACE).toInt(); val room = 1_000 + abs(by).toInt(); word - room..word + room }
    private fun isNear(h: List<Spoken>) = near(h.first().at)?.contains(h.first().word) == true
    private fun fits(a: List<Spoken>, b: List<Spoken>) = abs(b.first().word - a.first().word - (b.first().at - a.first().at) * Seek.PACE) < 40

    private fun learn(h: List<Spoken>): List<Spoken> {
        val a = h.first(); val b = h.last()
        // What's left out of a recording isn't read any faster.
        if (b.at - a.at > 5 && b.word > a.word) pace = (h.zipWithNext { x, y -> minOf(y.word - x.word, 5) }.sum() / (b.at - a.at)).coerceIn(1.2, 5.0)
        anchor = b; hint = b
        last = h
        return h
    }

    /** When [word] is over, and when the one after it begins. Null when it isn't sure. */
    private suspend fun overAt(word: Int): Known.Over? {
        beforehand?.over(word)?.let { return it }
        Known(last).over(word)?.let { return it } // A title's few words are in the same sample.
        var guess = (beforehand?.before(word)?.takeIf { b -> anchor?.let { word - it.word > word - b.word } != false } ?: anchor)?.let { it.at + (word + 1 - it.word) / pace } ?: return null
        var unsure = 0
        repeat(4) {
            val h = (guess - SAMPLE * .6).coerceAtLeast(0.0).let { hear(it, near(it)) }?.takeIf(::isNear)?.let(::learn)
            if (news) return null
            if (h == null) { if (++unsure > 2) return null; guess += if (unsure == 1) 8 else -16; return@repeat }
            Known(h).over(word)?.let { return it }
            guess = if (h.none { it.word > word }) h.last().let { it.at + (word + 1 - it.word) / pace }.coerceAtLeast(guess + 3) else h.first().let { it.at - (it.word - word - 1) / pace }.coerceAtMost(guess - 3)
        }
        return null
    }

    /** False when something came in between: a skip, a pause, a page she turned. */
    private suspend fun waitUntil(second: Double): Boolean {
        var before = voice.position
        while (true) {
            if (news || !voice.isOn) return false
            val at = voice.position
            if (at >= second - .05) return true // Also long ago: in the music between two chapters, say, the page is over and the voice isn't on the next one yet.
            if (abs(at - before) > JUMP * voice.speed.coerceAtLeast(1f)) { anchor = null; return false }
            before = at
            wait((((second - at) / voice.speed) * 1000).toLong().coerceIn(20, TICK))
        }
    }

    /** Something may happen in the meantime. */
    private suspend fun waitFor(ms: Long) { var left = ms; while (left > 0 && !news) { wait(minOf(left, TICK)); left -= TICK } }

    private companion object {
        const val SAMPLE = 15.0
        const val TICK = 500L
        const val A_TURN = 3_000L
        const val AGAIN = 10_000L
        /** For so many seconds after a sample the pace is good enough to know which page it is. */
        const val TRUST = 90.0
        const val NEARLY = 25
        const val LEFT_OUT = 60
        const val JUMP = 5.0
    }
}
