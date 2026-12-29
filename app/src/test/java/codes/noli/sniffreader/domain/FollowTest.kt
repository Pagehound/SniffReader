package codes.noli.sniffreader.domain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.math.abs

/** Pages that turn with the voice. Time is made up: it passes while [Follow] waits, and listening takes 1.7 s of it. */
class FollowTest {
    private class Done : RuntimeException()
    /** 40 pages of 230 words, with a title and a picture before page 20. */
    private val book = (0 until 40).map { it * 230..it * 230 + 229 }.toMutableList<IntRange>().apply { add(20, 4_600 until 4_600); add(20, 4_600..4_601); set(22, 4_602..4_829) }
    private val total = 40 * 230
    private var shown = 0
    private var clock = 0.0
    private var until = 0.0
    private val turns = ArrayList<Pair<Int, Double>>() // To which page, and where the voice was.
    private var events = ArrayList<Pair<Double, () -> Unit>>()

    /** 2.7 words a second, slower and faster by turns, and 3 s of silence before the chapter that begins at 4602. */
    private fun at(word: Int) = 5 + word / 2.7 + 4 * Math.sin(word / 300.0) + (if (word >= 4_602) 3 else 0) + drag * maxOf(0, word - 300)
    private val voice = object : FollowedVoice { override var isOn = true; override var position = 0.0; override var speed = 1f }
    /** From word 300 on the voice takes so much longer. */
    private var drag = 0.0
    private fun word() = (0 until total).last { at(it) <= voice.position }
    private var understands: (Double) -> Boolean = { true }
    private var samples = 0
    /** A line that's in the book twice. */
    private var mishears: (Double) -> List<Spoken>? = { null }

    private fun pass(seconds: Double) {
        clock += seconds; if (voice.isOn) voice.position += seconds * voice.speed
        events.removeAll { (t, e) -> (clock >= t).also { if (it) e() } }
        if (clock > until) throw Done()
    }
    private var covered = false
    private val pages = object : FollowedPages {
        override suspend fun words() = if (covered) null else book[shown]
        override suspend fun next(): Boolean { shown++; turns += shown to voice.position; pass(.15); return true }
        override suspend fun go(word: Int): Boolean { shown = book.indexOfFirst { word in it }; turns += shown to voice.position; pass(.2); return true }
        override suspend fun arrived(word: Int, second: Double) { arrives(word) }
    }
    private var arrives: (Int) -> Unit = {}
    private val follow = Follow(pages, voice, { start, _ -> samples++; pass(1.7); if (!understands(start)) null else mishears(start) ?: (0 until total).filter { at(it) in start..start + 15 && it % 7 != 0 }.map { Spoken(at(it), it) }.takeIf { it.size >= 6 } }, total - 1, wait = { pass(it / 1000.0) })
    private fun run(from: Int, seconds: Int) { shown = book.indexOfFirst { from in it }; voice.position = at(from); until = clock + seconds; try { runBlocking { follow.run() } } catch (_: Done) {} }
    /** The turn to this page came when its first word began, give or take. */
    private fun assertOnTime(page: Int, at: Double, by: Double = 1.0) = assertTrue("page $page at $at, its first word at ${at(book[page].first)}", abs(at - at(book[page].first)) <= by)

    @Test fun `each page turns when its last word is over`() {
        run(from = 100, seconds = 900)
        assertTrue("${turns.size}", turns.size >= 9); turns.forEachIndexed { i, (page, at) -> assertEquals(i + 1, page); assertOnTime(page, at) }
        assertTrue("$samples samples", samples <= turns.size * 2 + 3); assertEquals(Following.WITH, follow.state.value)
    }

    @Test fun `it knows the word that's being read, within a few`() {
        var worst = 0; var asked = 0
        for (t in 20..600 step 7) events += t.toDouble() to { follow.word()?.let { w -> asked++; worst = maxOf(worst, abs(w - (0 until total).last { at(it) <= voice.position })) } }
        run(from = 100, seconds = 620); assertTrue("$asked", asked > 70); assertTrue("$worst words off", worst <= 12)
        follow.turned(); assertEquals(null, follow.word())
    }

    @Test fun `faster`() { voice.speed = 2f; run(from = 100, seconds = 450); assertTrue(turns.size >= 8); turns.forEach { (page, at) -> assertOnTime(page, at, 1.2) } }

    @Test fun `a title and a picture stay until the words after them begin`() {
        run(from = 4_400, seconds = 200)
        val (title, picture, text) = turns.take(3); assertEquals(listOf(20, 21, 22), listOf(title.first, picture.first, text.first))
        assertTrue(title.second < at(4_602) - 1.5); assertTrue(abs(text.second - at(4_602)) < 1)
    }

    @Test fun `on her way back to her own page she isn't with the voice, though its page still shows`() {
        // It takes three seconds until her page is there.
        events += 30.0 to { follow.turned(far = true) }; events += 33.0 to { shown = 30 }; events += 32.5 to { assertEquals(Following.AWAY, follow.state.value) }
        run(from = 100, seconds = 90); assertEquals(30, shown); assertEquals(Following.AWAY, follow.state.value); assertTrue(turns.isEmpty())
        // One page on and back again is back.
        events += clock + 5 to { shown = book.indexOfFirst { word() in it } + 1; follow.turned() }; events += clock + 8 to { shown = book.indexOfFirst { word() in it }; follow.turned() }; follow.comeBack(); val here = word(); run(from = here, seconds = 60)
        assertEquals(Following.WITH, follow.state.value)
        // So quickly that nobody saw the other page.
        val at = clock; events += at + 5 to { follow.turned(); follow.turned() }; events += at + 7 to { assertEquals(Following.AWAY, follow.state.value) }; run(from = word(), seconds = 40); assertEquals(Following.WITH, follow.state.value)
    }

    @Test fun `she turns a page herself, and the pages stay with her until she comes back`() {
        events += 30.0 to { shown = 6; follow.turned() }; run(from = 100, seconds = 120); assertTrue(turns.isEmpty()); assertEquals(6, shown); assertEquals(Following.AWAY, follow.state.value)
        follow.comeBack(); val here = voice.position; run(from = (0 until total).last { at(it) <= here }, seconds = 100); assertEquals(Following.WITH, follow.state.value); assertTrue(turns.isNotEmpty())
    }

    @Test fun `she turns while it listens, and it isn't sure`() {
        // At any moment, also in the middle of a sample.
        for (t in 0..60) {
            turns.clear(); clock = 0.0; events.clear(); follow.comeBack(); follow.skipped(); understands = { t % 2 == 0 }
            events += 5 + t * 1.3 to { shown = 12; follow.turned() }; run(from = 100, seconds = 130)
            assertEquals("turned at ${5 + t * 1.3}", 12, shown); assertEquals(Following.AWAY, follow.state.value)
        }
    }

    @Test fun `she turns while the voice's page is still coming`() {
        // The new page takes a second to say what's on it, and in that second she turns on.
        var slow = false; var asked = 0; val told = ArrayList<Int>()
        val late = object : FollowedPages by pages {
            override suspend fun words(): IntRange? = if (slow && asked++ < 20) { if (asked == 10) { shown = 12; f!!.turned() }; null } else pages.words()
            override suspend fun next(): Boolean = pages.next().also { slow = true }
            override suspend fun arrived(word: Int, second: Double) { told += word }
        }
        f = Follow(late, voice, { start, _ -> pass(1.7); (0 until total).filter { at(it) in start..start + 15 && it % 7 != 0 }.map { Spoken(at(it), it) }.takeIf { it.size >= 6 } }, total - 1, wait = { pass(it / 1000.0) })
        shown = 0; voice.position = at(100); until = 200.0; try { runBlocking { f!!.run() } } catch (_: Done) {}
        assertEquals(1, turns.size); assertEquals(12, shown); assertTrue("$told", told.isEmpty()); assertEquals(Following.AWAY, f!!.state.value)
    }
    private var f: Follow? = null

    @Test fun `ahead of the voice, her page stays hers however long it takes`() {
        // The voice slows down by a sixth, so by the pace it would be on her page long before it is.
        drag = .07; var early = false
        events += 30.0 to { shown = 4; follow.turned() }
        for (t in 31..520) events += t.toDouble() to { if (word() < book[4].first - 5 && (follow.state.value == Following.WITH || shown != 4)) early = true }
        run(from = 100, seconds = 520)
        assertTrue("at ${word()}", word() > book[4].first + 50); assertTrue(!early); assertEquals(Following.WITH, follow.state.value); turns.forEach { (page, at) -> assertOnTime(page, at, 1.2) }
    }

    @Test fun `she comes to the voice's page by herself`() {
        events += 30.0 to { shown = 3; follow.turned() }; events += 60.0 to { shown = book.indexOfFirst { w -> (0 until total).last { at(it) <= voice.position } in w } }
        run(from = 100, seconds = 200); assertEquals(Following.WITH, follow.state.value); assertTrue(turns.isNotEmpty()); turns.forEach { (page, at) -> assertOnTime(page, at) }
    }

    @Test fun `a skip, and the page goes along`() {
        events += 40.0 to { voice.position += 300; follow.skipped() }; run(from = 100, seconds = 60)
        assertEquals(book.indexOfFirst { w -> (0 until total).last { at(it) <= voice.position } in w }, shown); assertEquals(1, turns.size)
        // Also when nobody said so: a headset.
        events += clock + 30 to { voice.position -= 200 }; run(from = (0 until total).last { at(it) <= voice.position }, seconds = 60)
        assertEquals(book.indexOfFirst { w -> (0 until total).last { at(it) <= voice.position } in w }, shown)
    }

    @Test fun `what it doesn't understand never turns a page, and it finds the place again`() {
        understands = { it !in 60.0..260.0 }; run(from = 100, seconds = 170); assertTrue(turns.isEmpty()); assertEquals(Following.UNSURE, follow.state.value)
        until = clock + 160; try { runBlocking { follow.run() } } catch (_: Done) {}
        assertEquals(Following.WITH, follow.state.value); assertEquals(book.indexOfFirst { w -> (0 until total).last { at(it) <= voice.position } in w }, shown)
    }

    @Test fun `paused, covered and at the end it does nothing`() {
        voice.isOn = false; run(from = 100, seconds = 300); assertEquals(0, samples); assertTrue(turns.isEmpty())
        voice.isOn = true; covered = true; run(from = 100, seconds = 100); assertEquals(0, samples); covered = false
        run(from = total - 100, seconds = 200); assertTrue(turns.isEmpty()); assertEquals(book.lastIndex, shown)
    }

    /** All of it was heard beforehand, but for every seventh word. */
    private fun knowing(isAway: Boolean = false, gap: IntRange = IntRange.EMPTY) = Follow(pages, voice, { start, _ -> samples++; pass(1.7); (0 until total).filter { at(it) in start..start + 15 && it % 7 != 0 }.map { Spoken(at(it), it) }.takeIf { it.size >= 6 } }, total - 1, wait = { pass(it / 1000.0) },
        isAway = isAway, beforehand = Known((0 until total).filter { it % 7 != 0 && it !in gap }.map { Spoken(at(it), it) }))
    private fun Follow.go(from: Int, seconds: Int) { shown = book.indexOfFirst { from in it }; voice.position = at(from); clock = 0.0; until = seconds.toDouble(); turns.clear(); samples = 0; try { runBlocking { run() } } catch (_: Done) {} }

    @Test fun `with everything heard beforehand, pages turn without listening`() {
        for (speed in listOf(1f, 1.5f, 3f)) { voice.speed = speed; val f = knowing(); f.go(100, (1_200 / speed).toInt()); assertTrue(turns.size >= 12); turns.filter { it.first < 20 }.forEach { (page, at) -> assertOnTime(page, at) }; assertEquals(0, samples); assertEquals(Following.WITH, f.state.value) }
        voice.speed = 1f
        // A title and a picture, too. And the word that's read is right at any moment.
        val f = knowing(); var worst = 0; for (t in 1..190 step 3) events += t.toDouble() to { f.word()?.let { w -> worst = maxOf(worst, abs(w - (0 until total).last { at(it) <= voice.position })) } }; f.go(4_400, 200); assertEquals(listOf(20, 21, 22), turns.take(3).map { it.first }); assertTrue(abs(turns[2].second - at(4_602)) < 1); assertTrue("$worst", worst <= 1); assertEquals(0, samples)
        // Into a gap and out of it: there it listens, and nowhere else.
        val g = knowing(gap = 900..1_300); g.go(100, 1_200); assertTrue(turns.size >= 12); turns.forEach { (page, at) -> assertOnTime(page, at) }; assertTrue("$samples", samples in 1..5)
        // She skips, and it's there at once.
        val s = knowing(); events += 20.0 to { voice.position += 600; s.skipped() }; s.go(100, 22); assertEquals(1, turns.size); assertTrue((0 until total).last { at(it) <= voice.position } in book[shown]); assertEquals(0, samples)
    }

    @Test fun `a picture on her page isn't where the voice is`() {
        val f = knowing(isAway = true); shown = 21; voice.position = at(100); clock = 0.0; until = 30.0; try { runBlocking { f.run() } } catch (_: Done) {}
        assertEquals(Following.AWAY, f.state.value); assertEquals(21, shown)
    }

    @Test fun `skipped on, also by a headset, it isn't on that page any more`() {
        run(from = 100, seconds = 40); assertEquals(book[0], follow.page); assertTrue(follow.isOn(voice.position)); assertTrue(follow.isOn(voice.position - 20)); assertTrue(!follow.isOn(voice.position + 600)); follow.skipped(); assertTrue(!follow.isOn(voice.position))
        val f = knowing(); f.go(100, 40); assertTrue(f.isOn(voice.position)); assertTrue(!f.isOn(voice.position + 300))
        assertTrue(f.isOn(at(book[0].last) + .1)); assertTrue("ten words into the next page", !f.isOn(at(book[1].first + 10)))
        // Just turned, and the voice still at the end of the page before.
        val g = knowing(); g.go(book[1].last - 3, 2); assertEquals(2, shown); assertTrue(g.isOn(at(book[2].first) - .2)); assertTrue(!g.isOn(at(book[1].last - 20)))
        // Only one word is known to be on the page the voice has just gone to.
        val j = knowing(); var asked = 0; arrives = { w -> asked++; assertTrue(j.isOn(at(w) + .01)); assertTrue(!j.isOn(at(w + 10))) }; events += 5.0 to { voice.position = at(3_000); j.skipped() }; j.go(100, 6); assertEquals(1, asked)
    }

    @Test fun `she stops it in the silence after a page has turned`() {
        fun late(word: Int) = 5 + word / 2.7 + if (word >= 230) 4.5 else 0.0
        val f = Follow(pages, voice, { _, _ -> null }, total - 1, wait = { pass(it / 1000.0) }, beforehand = Known((0 until total).map { Spoken(late(it), it) }))
        shown = 0; voice.position = late(225); until = late(229) - late(225) + 3; try { runBlocking { f.run() } } catch (_: Done) {}
        assertEquals(1, shown); assertTrue("${voice.position}", voice.position in late(229) + 2.8..late(230) - 1); assertTrue(f.isOn(voice.position)); assertTrue("skipped back", !f.isOn(voice.position - 15))
    }

    @Test fun `what a recording leaves out, at the end of a page or for whole pages`() {
        // The end of page 2, a bit in the middle of page 3, and from the middle of page 5 to the middle of page 8.
        val cuts = listOf(660..695, 800..830, 1_250..1_960)
        fun isIn(w: Int) = cuts.none { w in it }
        fun later(w: Int) = 5 + (w - cuts.sumOf { c -> (w - c.first).coerceIn(0, c.count()) }) / 2.7
        val spoken = (0 until total).filter { isIn(it) && it % 7 != 0 }.map { Spoken(later(it), it) }
        for (known in listOf(Known(spoken), null)) {
            val f = Follow(pages, voice, { start, _ -> samples++; pass(1.7); spoken.filter { it.at in start..start + 15 }.takeIf { it.size >= 6 } }, total - 1, wait = { pass(it / 1000.0) }, beforehand = known)
            shown = 0; turns.clear(); samples = 0; voice.position = later(100); clock = 0.0; until = later(2_600) - later(100); try { runBlocking { f.run() } } catch (_: Done) {}
            assertEquals("$turns", listOf(1, 2, 3, 4, 5, 8, 9, 10, 11), turns.map { it.first }); for ((page, at) in turns) { val first = book[page].first { isIn(it) }; assertTrue("page $page at $at, its first word that's read at ${later(first)}", at - later(first) in -1.8..1.0) }
            assertTrue("$samples", if (known != null) samples == 0 else samples < 26)
        }
    }

    @Test fun `away, and back when she's really there, without listening`() {
        val f = knowing(isAway = true); shown = 3; voice.position = at(100); clock = 0.0; until = 320.0
        events += 200.0 to { assertEquals(Following.AWAY, f.state.value); assertEquals(3, shown) }; try { runBlocking { f.run() } } catch (_: Done) {}
        assertEquals(Following.WITH, f.state.value); assertEquals(0, samples); assertTrue(turns.isNotEmpty()); turns.forEach { (page, at) -> assertOnTime(page, at) }
    }

    @Test fun `waking up in the music between two chapters turns the page, and doesn't spin`() {
        // The words of page 5 begin 40 s after those of page 4 end.
        fun later(w: Int) = at(w) + if (w >= book[5].first) 40 else 0
        val f = Follow(pages, voice, { _, _ -> samples++; pass(1.7); null }, total - 1, wait = { pass(it / 1000.0) }, beforehand = Known((0 until total).map { Spoken(later(it), it) }))
        shown = 4; voice.position = later(book[4].last) + 20; until = 60.0; try { runBlocking { f.run() } } catch (_: Done) {}
        assertEquals(listOf(5), turns.map { it.first }); assertTrue(turns[0].second < later(book[4].last) + 22); assertEquals(0, samples)
    }

    @Test fun `a line that's in the book twice takes the page nowhere`() {
        // One sample in the first minutes sounds like a place far on, whenever it's asked for.
        for (from in listOf(20.0, 60.0, 85.0)) {
            mishears = { start -> if (start in from..from + 12) List(30) { Spoken(start + it / 2.7, 8_000 + it) } else null }
            turns.clear(); clock = 0.0; run(from = 100, seconds = 300)
            assertTrue("$from: $turns", turns.size >= 2 && turns.all { (page, _) -> page <= 5 }); turns.forEach { (page, at) -> assertOnTime(page, at, 12.0) }
        }
    }

    @Test fun `far away, two samples have to agree`() {
        // The page is at the beginning, and the voice far on: that's not where it's looked for first.
        shown = 0; voice.position = at(7_000); until = 10.0; try { runBlocking { follow.run() } } catch (_: Done) {}
        assertTrue(7_000 in book[shown]); assertEquals(1, turns.size); assertTrue("$samples", samples in 2..4)
    }

    @Test fun `without a network it tries again`() {
        val offline = Follow(pages, voice, { _, _ -> pass(1.0); samples++; throw IOException() }, total - 1, wait = { pass(it / 1000.0) }); shown = 0; voice.position = at(100); until = 100.0
        try { runBlocking { offline.run() } } catch (_: Done) {}; assertTrue(turns.isEmpty()); assertTrue("$samples", samples in 5..12)
    }
}
