package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.OpenBook
import codes.noli.sniffreader.data.OpenBookTesting
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.reader.Reading.Stage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.readium.r2.shared.publication.Locator
import kotlin.math.abs

/** Getting to a page, turning pages and reaching the end, with a stand-in for the WebView. */
class ReadingTest : OpenBookTesting() {
    /** Like Android's Main.immediate: one thread, and what already runs there goes on at once instead of queueing. That order matters. */
    private val thread = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "screen") }
    private val main = object : kotlinx.coroutines.CoroutineDispatcher() {
        override fun isDispatchNeeded(context: kotlin.coroutines.CoroutineContext) = Thread.currentThread().name != "screen"
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { if (!thread.isShutdown) thread.execute(block) }
    }
    private val screen = CoroutineScope(main + SupervisorJob())
    private val started = MutableStateFlow(true)
    private lateinit var file: BookFile
    private lateinit var open: OpenBook
    private lateinit var reading: Reading

    @After fun closeScreen() { screen.cancel(); thread.shutdown(); if (::file.isInitialized) file.close() }

    /** Two chapters of [pages] pages. Reports come [late] ms after the page. */
    private inner class FakeView(var pages: Int = 10, var late: Long = 20) : PageView {
        var chapter = 0; var page = 0
        val jumps = ArrayList<Locator>(); val turns = ArrayList<Int>()
        /** What a jump really shows. Null: nothing at all. */
        var shows: (Locator) -> Pair<Int, Int>? = { file.chapterOf(it.href)!! to (((it.text.highlight?.removePrefix("at ")?.toDoubleOrNull() ?: it.locations.progression ?: 0.0) * pages + 1e-9).toInt()).coerceAtMost(pages - 1) }
        var picture = false
        var quoteOnScreen: () -> Boolean = { true }
        /** The page view hangs: scripts never come back, and can't be cancelled. */
        var hangs = false

        override fun go(locator: Locator) { jumps += locator; shows(locator)?.let { (c, p) -> show(c, p) } }
        override fun turn(by: Int) { turns += by; show(chapter, (page + by).coerceIn(0, pages - 1)) }
        /** Where the first letter of the page is, in the chapter. A quote of ours is "at <that>". */
        private fun at() = page.toDouble() / pages
        var fonts = "loaded"
        /** Lines of Contents that begin on this page or before. */
        var begun = 1
        /** How long an answer takes. */
        var slow = 1L
        override suspend fun script(js: String): String {
            if (hangs) kotlin.coroutines.suspendCoroutine<Unit> { }
            delay(slow)
            return when {
                "getAttribute('style')" in js -> "\"$pages|$pages|$fonts\""
                js.startsWith("[") -> "[$page,$pages]"
                "getElementById" in js -> "$begun"
                "/* edges */" in js -> if (picture) """{"first":null,"last":null}""" else """{"first":{"css":"body","before":"","quote":"at ${at()}"},"last":{"css":"body","before":"","quote":"up to ${at() + 1.0 / pages}"}}"""
                "quote: node.data" in js -> if (picture) "null" else """{"css":"body > *:nth-child(1)","before":"","quote":"at ${at()}"}"""
                else -> Regex("\"at ([0-9.]+)\"").find(js)?.let { m -> if ((m.groupValues[1].toDouble() * pages + 1e-9).toInt() == page) "$page" else "-1" } ?: if (quoteOnScreen()) "$page" else "-1"
            }
        }
        /** Another text size, as Readium does it: the same page number, whatever is on it now. */
        fun resize(now: Int) { pages = now; page = page.coerceAtMost(now - 1); show(chapter, page) }

        fun show(c: Int, p: Int) {
            chapter = c; page = p
            screen.launch { delay(late); reading.report(PageReport(c, p, pages, file.locator(c, codes.noli.sniffreader.domain.ChapterSpot(p.toDouble() / pages)))) }
        }
    }

    private suspend fun begin(view: FakeView, limit: Long = 600) {
        file = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!
        open = open()
        reading = Reading(file, open, view, screen, started, limit = limit)
        reading.start()
    }

    private suspend fun until(stage: Stage) { withTimeout(5000) { reading.stage.first { it == stage } } }
    /** Waits for the reader to set off [times] times. */
    private suspend fun FakeView.jumped(times: Int = 1) = withTimeout(5000) { while (jumps.size < times) delay(10) }
    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(main) { block() }
    private suspend fun turn(by: Int = 1) = onMain { reading.turn(by) }

    @Test fun `a new book lands on its first page, and going back from there does nothing`() = runBlocking {
        ready(); val v = FakeView(); begin(v); until(Stage.READING)
        assertFalse(turn(-1)); assertTrue(v.turns.isEmpty()); open.stop(); assertNull(state().locatorJson)
        assertTrue(turn()); delay(60); open.stop()
        assertEquals(1, state().spineIndex); assertEquals(ReadStatus.READING, state().status); assertTrue(state().totalProgression > 0)
    }

    @Test fun `ribbon captures a stable passage even when narration goes on`() = runBlocking {
        ready(); val view = FakeView(); begin(view); until(Stage.READING)
        suspend fun visible() = onMain { reading.visible()?.let { file.spot(it.locatorJson)?.second?.quote } }
        withTimeout(2000) { while (visible() != "at 0.0") delay(10) }
        open.stop()
        assertNull(state().locatorJson)
        assertTrue(turn())
        withTimeout(2000) { while (visible() != "at 0.1") delay(10) }
        open.stop()
        val direct = state()
        assertEquals("at 0.1", file.spot(direct.locatorJson!!)!!.second.quote)
        assertTrue(onMain { reading.follow() })
        withTimeout(2000) { while (visible() != "at 0.2") delay(10) }
        val captured = onMain { reading.visible() }!!
        assertTrue(onMain { reading.follow() })
        withTimeout(2000) { while (visible() != "at 0.3") delay(10) }
        assertEquals("at 0.2", file.spot(captured.locatorJson)!!.second.quote)
        open.stop()
        assertEquals(direct, state())
    }

    @Test fun `a picture has a chapter and fraction without borrowing text from the last page`() = runBlocking {
        ready(); val view = FakeView(); begin(view); until(Stage.READING)
        view.picture = true
        assertTrue(turn())
        withTimeout(2000) { reading.page.first { it?.page == 1 } }
        open.stop()
        val (chapter, spot) = file.spot(state().locatorJson!!)!!
        assertEquals(0, chapter)
        assertEquals(.1, spot.progression, .001)
        assertNull(spot.quote)
    }

    /** Her place, saved in the file as it was then. */
    private suspend fun saved(chapter: Int, inChapter: Double, inBook: Double, name: String? = null) {
        val f = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!
        val json = f.locator(chapter, codes.noli.sniffreader.domain.ChapterSpot(inChapter)).toJSON().apply { if (name != null) put("href", name) }.toString(); f.close()
        h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, codes.noli.sniffreader.domain.Place(json, chapter + 1, inBook)) }
    }
    private suspend fun opensAt(): Pair<Int, Int> { val v = FakeView(); begin(v); until(Stage.READING); return v.chapter to v.page }
    private suspend fun inBook(chapter: Int, inChapter: Double) = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!.let { f -> f.scale.inBook(chapter, inChapter).also { f.close() } }

    @Test fun `marked finished in the middle, it still opens on her page`() = runBlocking {
        ready(); saved(0, .5, inBook(0, .5)); h.progress.markFinished(1, 1); assertEquals(1.0, state().totalProgression, 0.0); assertEquals(0 to 5, opensAt())
    }

    @Test fun `a new edition in which the chapters are called something else`() = runBlocking {
        ready(); saved(1, .5, inBook(1, .5), name = "gone.xhtml"); assertEquals(1, opensAt().first); assertTrue(reading.page.value!!.page in 4..6)
    }

    @Test fun `a new edition in which her chapter's name is another chapter's now`() = runBlocking {
        ready(); saved(0, .1, inBook(1, .5)); assertEquals(1, opensAt().first); assertTrue(reading.page.value!!.page in 4..6)
    }

    @Test fun `the voice turns pages, and they aren't hers`() = runBlocking {
        ready(); val v = FakeView(); begin(v); until(Stage.READING); assertTrue(turn()); delay(60); open.stop(); val hers = state()
        val e = onMain { reading.edges() }!!; assertEquals(0, e.chapter); assertEquals("at 0.1", e.first!!.quote); assertEquals("up to 0.2", e.last!!.quote)
        assertTrue(onMain { reading.follow() }); assertNull("on its way", onMain { reading.edges() }); delay(60); assertEquals(2, v.page); assertEquals("at 0.2", onMain { reading.edges() }!!.first!!.quote)
        open.stop(); assertEquals(hers, state()) // Whoever turned it saves it.
        assertTrue(onMain { reading.follow(1, codes.noli.sniffreader.domain.ChapterSpot(.7, "body", "at 0.7", "")) }); assertEquals(1 to 7, v.chapter to v.page); assertEquals(7, reading.page.value!!.page); open.stop(); assertEquals(hers, state())
        v.show(1, 9); delay(60); assertFalse("the last page of the book", onMain { reading.follow() }); assertEquals(Stage.READING, reading.stage.value)
        v.picture = true; onMain { reading.edges() }!!.let { assertNull(it.first); assertNull(it.last) }
        assertTrue(turn(-1)); delay(60); open.stop(); assertTrue(state().localRevision > hers.localRevision) // And this one is hers again.
    }

    @Test fun `she turns while the voice's page is on its way, and hers counts`() = runBlocking {
        ready(); val v = FakeView(); begin(v); until(Stage.READING); val spot = codes.noli.sniffreader.domain.ChapterSpot(.7, "body", "at 0.7", ""); v.slow = 15; v.late = 150; var inBetween = 0
        for (after in 0L..240L step 30) {
            v.show(0, 2); delay(400); open.stop(); var went: Boolean? = null
            screen.launch { went = reading.follow(1, spot) }; delay(after); val before = went; assertTrue(turn()); if (before == null) inBetween++
            delay(500); assertEquals("after $after ms", before ?: false, went); open.stop()
            assertEquals("after $after ms", v.page / 10.0, org.json.JSONObject(state().locatorJson!!).getJSONObject("locations").getDouble("progression"), .001); assertEquals(v.page, reading.page.value!!.page)
        }
        assertTrue("$inBetween", inBetween >= 3)
    }

    @Test fun `a page the voice wants that never comes changes nothing`() = runBlocking {
        ready(); val v = FakeView(); begin(v, limit = 300); until(Stage.READING); v.shows = { null }
        assertFalse(onMain { reading.follow(1, codes.noli.sniffreader.domain.ChapterSpot(.7, "body", "at 0.7", "")) }); assertEquals(Stage.READING, reading.stage.value); assertEquals(0, reading.page.value!!.chapter)
        delay(600); assertTrue(turn()) // She can go on.
    }

    @Test fun `the start of a long chapter shows for a moment - no tap counts until her words are there`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900")
        val v = FakeView(); var there = false; v.quoteOnScreen = { there }; v.shows = { 1 to 0 }
        begin(v); v.jumped(); delay(200)
        assertEquals(Stage.LANDING, reading.stage.value); assertFalse(turn())
        assertTrue(v.jumps.single().text.highlight!!.isNotBlank())
        there = true; onMain { v.show(1, 6) }; until(Stage.READING); delay(60)
        assertTrue(turn()); delay(60); open.stop()
        assertEquals(3, state().spineIndex); assertEquals(0.7, org.json.JSONObject(state().locatorJson!!).getJSONObject("locations").getDouble("progression"), 0.001)
    }

    @Test fun `her words can't be found - it goes by position, and gives up only after that`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900")
        val v = FakeView(); v.quoteOnScreen = { false }
        begin(v, limit = 300); until(Stage.READING)
        assertEquals(2, v.jumps.size); assertNull(v.jumps.last().text.highlight); assertEquals(v.jumps[0].locations.progression, v.jumps[1].locations.progression)
    }

    @Test fun `a page view that never answers doesn't keep her out`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900"); val v = FakeView(); v.hangs = true
        begin(v, limit = 1500); until(Stage.READING); assertEquals(2, v.jumps.size); assertTrue(turn())
    }

    @Test fun `the first try shows nothing at all, the second one does`() = runBlocking {
        ready(); other(0.61); val v = FakeView(); val usual = v.shows; v.shows = { if (v.jumps.size == 1) null else usual(it) }
        begin(v, limit = 300); until(Stage.READING); assertEquals(2, v.jumps.size)
    }

    @Test fun `a page that never comes ends in the error screen, but not while the device sleeps`() = runBlocking {
        ready(); other(0.61); val v = FakeView(); v.shows = { null }; started.value = false
        begin(v, limit = 300); v.jumped(); delay(900); assertEquals(Stage.LANDING, reading.stage.value)
        started.value = true; until(Stage.LOST); assertFalse(turn())
        open.stop(); assertNull(state().locatorJson)
    }

    @Test fun `a page that's too far off isn't hers`() = runBlocking {
        ready(); other(0.61); val v = FakeView(pages = 40); v.shows = { 1 to 0 }
        begin(v, limit = 3000); v.jumped(); delay(300); assertEquals(Stage.LANDING, reading.stage.value)
        val at = v.jumps.last().locations.progression!!
        onMain { v.show(1, (at * 40).toInt() + 2) }; until(Stage.READING)
    }

    @Test fun `a jump to the page that's already there lands without a new report`() = runBlocking {
        ready(); other(0.61); val v = FakeView(); begin(v, limit = 2000); until(Stage.READING); val first = v.page; delay(60)
        v.shows = { null } // Readium has nothing to do, so it says nothing.
        val at = open.target.value!!.at as codes.noli.sniffreader.data.OpenAt.Server
        other(at.record.percentage, "/body/DocFragment[3]"); h.progress.hydrate(h.accounts.current()!!, 1)
        withTimeout(3000) { while (v.jumps.size < 2 || reading.stage.value != Stage.READING) delay(20) }
        assertEquals(first, v.page); assertTrue(turn())
    }

    @Test fun `larger text keeps her words on the page, and nothing in between is saved`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40); begin(v, limit = 2000); until(Stage.READING); assertTrue(turn()); delay(60)
        val before = v.page; val at = before / 40.0; assertTrue(before > 5); val seen = ArrayList<Double>(); open.stop()
        val watch = screen.launch { while (true) { open.stop(); state().locatorJson?.let { seen += org.json.JSONObject(it).getJSONObject("locations").getDouble("progression") }; delay(20) } }
        onMain { reading.relayout { v.resize(60) } }; watch.cancel()
        assertEquals((at * 60 + 1e-9).toInt(), v.page); assertEquals(60, reading.page.value!!.pages); assertTrue("$seen", seen.all { abs(it - at) < 1.0 / 40 })
        // Two more changes go back to the page she started from, not a little further away each time.
        onMain { reading.relayout { v.resize(33) } }; onMain { reading.relayout { v.resize(40) } }; assertEquals(before, v.page); assertEquals(Stage.READING, reading.stage.value); assertTrue(turn())
    }

    @Test fun `her words and her position are both gone after a change - nothing counts, and her place is kept`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40); begin(v, limit = 700); until(Stage.READING); assertTrue(turn()); delay(60); open.stop(); val kept = state().locatorJson
        v.shows = { 1 to 0 }; onMain { reading.relayout { v.resize(90); v.show(1, 0) } }; delay(100); open.stop(); assertEquals(Stage.LOST, reading.stage.value); assertEquals(kept, state().locatorJson); assertFalse(turn())
        onMain { v.show(1, 3) }; delay(100); open.stop(); assertEquals(kept, state().locatorJson) // Readium reports one more page, too late.
    }

    @Test fun `a page view that hangs during a change of the text doesn't lock her in for long`() = runBlocking {
        ready(); val v = FakeView(); begin(v, limit = 1200); until(Stage.READING); delay(60); v.hangs = true
        withTimeout(9_000) { onMain { reading.relayout { v.resize(20) } } }; assertTrue(reading.stage.value == Stage.LOST || turn())
    }

    private suspend fun placeArrives(late: Long) {
        ready(); val v = FakeView(); begin(v, limit = 3000); until(Stage.READING); delay(60); v.fonts = "loading"
        val change = screen.launch { reading.relayout { v.resize(20) } }; delay(250); assertFalse(turn()); v.late = late
        other(0.61, "/body/DocFragment[3]"); h.progress.hydrate(h.accounts.current()!!, 1); withTimeout(3000) { while (reading.page.value?.chapter != 1 || reading.stage.value != Stage.READING) delay(10) }
        v.fonts = "loaded"; delay(700); change.join(); assertEquals(1, reading.page.value!!.chapter); assertEquals(1, v.chapter); assertEquals(1, file.chapterOf(v.jumps.last().href)); assertTrue(turn())
    }
    @Test fun `her place arrives from the server while the text is changing - that's where she ends up`() = runBlocking { placeArrives(late = 20) }
    @Test fun `the same when that place takes a while to load`() = runBlocking { placeArrives(late = 400) }

    @Test fun `the page view dies while it's being asked something, and a new one takes over`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40); begin(v, limit = 1000); until(Stage.READING); delay(60); val book = open
        val sessions = MutableStateFlow(0); val began = MutableStateFlow(0); var current: Reading? = null
        val all = screen.launch { sessions.collectLatest { n -> kotlinx.coroutines.coroutineScope { val r = Reading(file, book, v, this, started, limit = 1000); reading = r; current = r; r.start(); began.value = n; kotlinx.coroutines.awaitCancellation() } } }
        withTimeout(3000) { while (current?.stage?.value != Stage.READING) delay(10) }; v.hangs = true; val change = screen.launch { current!!.relayout { v.resize(20) } }; delay(200)
        sessions.value = 1; withTimeout(2_000) { began.first { it == 1 } }; change.join(); val jumps = v.jumps.size; v.hangs = false; until(Stage.READING); assertTrue(v.jumps.size - jumps <= 2); assertTrue(turn()); all.cancel()
    }

    @Test fun `the page view dies during a landing, while it's being asked something`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900"); val v = FakeView(); v.hangs = true; begin(v, limit = 60_000); v.jumped(); delay(200); val book = open; onMain { screen.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() } }
        val sessions = MutableStateFlow(0); val began = MutableStateFlow(-1); var current: Reading? = null
        val all = screen.launch { sessions.collectLatest { n -> kotlinx.coroutines.coroutineScope { val r = Reading(file, book, v, this, started, limit = 60_000); reading = r; current = r; r.start(); began.value = n; kotlinx.coroutines.awaitCancellation() } } }
        withTimeout(2000) { began.first { it == 0 } }; delay(300); assertEquals(Stage.LANDING, current!!.stage.value) // Asked, and no answer.
        v.hangs = false; sessions.value = 1; withTimeout(900) { began.first { it == 1 } }; until(Stage.READING); assertEquals(1, reading.page.value!!.chapter); assertTrue(turn()); all.cancel()
    }

    @Test fun `a landing that begins before the change is applied goes first, and the change comes after it`() = runBlocking {
        ready(); val v = FakeView(); begin(v, limit = 3000); until(Stage.READING); delay(60); v.slow = 250; val applied = ArrayList<Int>()
        val change = screen.launch { reading.relayout { applied += v.chapter; v.resize(20) } }; delay(100); assertTrue(applied.isEmpty()) // Still being asked for her words.
        other(0.61, "/body/DocFragment[3]"); h.progress.hydrate(h.accounts.current()!!, 1); withTimeout(6000) { while (v.chapter != 1) delay(5) }; v.slow = 1; withTimeout(6000) { change.join() }
        assertEquals(listOf(1), applied); assertEquals(Stage.READING, reading.stage.value); assertEquals(1, v.chapter); assertEquals(1, reading.page.value!!.chapter); assertEquals(1, v.jumps.count { file.chapterOf(it.href) == 0 }); assertTrue(turn())
    }

    @Test fun `a change of the text that comes during a landing waits for it`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40, late = 400); begin(v, limit = 3000); v.jumped(); var applied = false
        val change = screen.launch { reading.relayout { applied = true; v.resize(20) } }; delay(150); assertFalse(applied); assertEquals(Stage.LANDING, reading.stage.value); val to = v.page
        change.join(); assertTrue(applied); assertEquals(to / 2, v.page); assertTrue(turn())
    }

    @Test fun `asleep in the middle of a change of the text, it goes on when she's back`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40); begin(v, limit = 1000); until(Stage.READING); delay(60); val before = v.page; val jumps = v.jumps.size
        v.fonts = "loading"; val change = screen.launch { reading.relayout { v.resize(20) } }; delay(200); started.value = false; delay(1500); assertEquals(jumps, v.jumps.size); assertEquals(Stage.READING, reading.stage.value)
        v.fonts = "loaded"; started.value = true; change.join(); assertEquals(before / 2, v.page); assertTrue(turn())
    }

    @Test fun `two jumps in a row - the first one's deadline says nothing about the second`() = runBlocking {
        ready(); other(0.97, "/body/DocFragment[3]"); val v = FakeView(); begin(v, limit = 1000); until(Stage.READING); delay(60); while (v.page < 9) { assertTrue(turn()); delay(60) }
        assertTrue(onMain { reading.jump(file.locator(0)) }); delay(500); assertEquals(0, reading.page.value!!.chapter); v.late = 900; assertTrue(onMain { reading.jump(file.locator(1)) }); delay(650); assertNull(reading.page.value); assertFalse(turn())
        delay(400); assertEquals(1, reading.page.value!!.chapter); assertEquals(Stage.READING, reading.stage.value)
    }

    @Test fun `no page turns while her words are on their way back, and a second change takes over from the first`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(pages = 40, late = 100); begin(v, limit = 2000); until(Stage.READING); delay(150); val before = v.page
        val first = screen.launch { reading.relayout { v.resize(70) } }; delay(50); assertFalse(turn()); assertTrue(v.turns.isEmpty())
        onMain { first.cancel(); first.join(); reading.relayout { v.resize(20) } }; assertEquals(before / 2, v.page); assertTrue(turn())
    }

    @Test fun `more pages after a change on the last page, so the book isn't finished yet`() = runBlocking {
        ready(); other(0.97, "/body/DocFragment[3]"); val v = FakeView(); begin(v, limit = 1000); until(Stage.READING); delay(60); while (v.page < 9) { assertTrue(turn()); delay(60) }
        onMain { reading.relayout { v.pages = 20; v.page = 18 } } // Readium has nothing to move, so it reports nothing.
        assertEquals(20, reading.page.value!!.pages); assertEquals(18, reading.page.value!!.page); assertTrue(turn()); delay(60); assertEquals(Stage.READING, reading.stage.value); turn(); until(Stage.FINISHED)
    }

    @Test fun `a tap while a jump from the last page is still loading doesn't finish the book`() = runBlocking {
        ready(); other(0.97, "/body/DocFragment[3]"); val v = FakeView(); begin(v, limit = 1500); until(Stage.READING); delay(60); while (v.page < 9) { assertTrue(turn()); delay(60) }
        v.late = 900; assertTrue(onMain { reading.jump(file.locator(0)) }); val turns = v.turns.size; delay(650); assertFalse(turn()); assertEquals(turns, v.turns.size); assertEquals(Stage.READING, reading.stage.value)
        delay(400); assertEquals(0, reading.page.value!!.chapter); assertTrue(turn()); assertEquals(ReadStatus.READING, state().status)
    }

    @Test fun `a jump that never arrives doesn't lock her in`() = runBlocking {
        ready(); val v = FakeView(); begin(v, limit = 300); until(Stage.READING); delay(60); v.shows = { null }; assertTrue(onMain { reading.jump(file.locator(1)) }); assertFalse(turn()); delay(500); assertTrue(turn())
    }

    @Test fun `Readium never names the page the words are on, so the page itself is asked`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900"); val v = FakeView(late = 1); v.quoteOnScreen = { v.page == 6 }; v.shows = { 1 to 0 }
        begin(v, limit = 4000); v.jumped(); delay(200); v.late = 60_000; onMain { v.show(1, 6) }; until(Stage.READING); assertEquals(6, reading.page.value?.page ?: -1)
        v.late = 1; assertTrue(turn()); open.stop(); assertTrue((org.json.JSONObject(state().locatorJson!!).getJSONObject("locations").getDouble("progression")) >= .6)
    }

    @Test fun `the words are there before the page is reported - the page before them is never hers`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().900"); val v = FakeView(late = 1); v.quoteOnScreen = { v.page == 6 }; v.shows = { 1 to 0 }
        begin(v, limit = 3000); v.jumped(); delay(200); v.late = 350; onMain { v.show(1, 6) }; until(Stage.READING); assertEquals(6, reading.page.value!!.page)
        assertTrue(turn()); open.stop(); assertTrue((org.json.JSONObject(state().locatorJson!!).getJSONObject("locations").getDouble("progression")) >= .6)
    }

    @Test fun `turning past the last page finishes the book, and going back shows the page again`() = runBlocking {
        ready(); other(0.97, "/body/DocFragment[3]"); val v = FakeView(); begin(v); until(Stage.READING); delay(60)
        while (v.page < 9) { assertTrue(turn()); delay(60) }
        assertEquals(Stage.READING, reading.stage.value); val turns = v.turns.size
        assertTrue(turn()); until(Stage.FINISHED); assertEquals(turns, v.turns.size)
        assertEquals(ReadStatus.FINISHED, state().status)
        assertTrue(turn(-1)); assertEquals(Stage.READING, reading.stage.value); assertEquals(turns, v.turns.size)
    }

    @Test fun `quick taps near the end go to the page view until it has caught up`() = runBlocking {
        ready(); other(0.75, "/body/DocFragment[3]"); val v = FakeView(late = 150); begin(v, limit = 2000); until(Stage.READING); delay(200)
        assertTrue(v.page < 8)
        while (v.page < 8) { turn(); delay(200) }
        turn(); turn() // The second one comes before the last page is reported.
        assertEquals(Stage.READING, reading.stage.value); assertEquals(2, v.turns.takeLast(2).sum())
        delay(250); turn(); until(Stage.FINISHED)
    }

    @Test fun `a new place on the way to an old one - only the new one counts`() = runBlocking {
        readyUnhydrated(); other(0.61); val slow = SlowServer()
        file = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!
        open = open(wait = 50); slow.await()
        val v = FakeView(late = 400); reading = Reading(file, open, v, screen, started, limit = 3000); reading.start()
        v.jumped(); slow.release()
        withTimeout(3000) { open.target.first { it!!.id == 2 } }; until(Stage.READING); delay(500)
        assertEquals(2, v.jumps.size); assertEquals(1, reading.page.value!!.chapter)
        assertTrue(turn()); delay(500); open.stop(); assertEquals(3, state().spineIndex)
    }

    @Test fun `the script escapes whatever a book can contain`() {
        val js = Reading.visible(codes.noli.sniffreader.domain.ChapterSpot(0.0, "body > p", "He said \"no\\n\"\n\u2028</script>", "b'"))
        assertTrue("\\\"no" in js); assertFalse('\u2028' in js); assertFalse("\n\u2028" in js)
    }
}
