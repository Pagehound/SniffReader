package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.BookWords
import codes.noli.sniffreader.data.Ears
import codes.noli.sniffreader.data.Followed
import codes.noli.sniffreader.data.FakeAbs
import codes.noli.sniffreader.data.OpenBook
import codes.noli.sniffreader.data.OpenBookTesting
import codes.noli.sniffreader.data.Texts
import codes.noli.sniffreader.data.Together
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.Following
import codes.noli.sniffreader.domain.Heard
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Words
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.readium.r2.shared.publication.Locator
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.random.Random

/** The voice in an open book: what follows, what she's asked, and pages that turn. The book has 2 chapters of 1,000 words and 20 pages, and the voice reads eight times as fast. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ReaderVoiceTest : OpenBookTesting() {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "screen") }
    private val main = object : kotlinx.coroutines.CoroutineDispatcher() {
        override fun isDispatchNeeded(context: kotlin.coroutines.CoroutineContext) = Thread.currentThread().name != "screen"
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { if (!thread.isShutdown) thread.execute(block) }
    }
    @Volatile private var broke: Throwable? = null
    private val screen = CoroutineScope(main + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> broke = e })
    private val r = Random(5)
    private val chapters = List(2) { List(1_000) { "w" + "abcdefghij"[r.nextInt(10)] + "klmnopqrst"[(10 * r.nextDouble() * r.nextDouble()).toInt()] + "aeiou"[r.nextInt(5)] }.joinToString(" ") }
    private val all = chapters.flatMap(Words::of)
    private fun second(word: Int) = 20 + word * .4

    private lateinit var file: BookFile
    private lateinit var open: OpenBook
    private lateinit var reading: Reading
    private val words = object : BookWords {
        override val text = BookText(chapters)
        @Volatile override var checksum = "v1"
        override suspend fun spot(word: Int) = word / 1_000 to ChapterSpot(word % 1_000 / 1_000.0, "body", "at ${word % 1_000 / 1_000.0}", "")
        override suspend fun place(word: Int): Place = spot(word).let { (c, s) -> file.place(c, s) }
        override suspend fun word(place: Place) = file.spot(place.locatorJson)?.let { (c, s) -> c * 1_000 + Math.round(s.progression * 1_000).toInt() }
        override suspend fun word(record: ServerRecord) = (record.percentage * 2_000).toInt()
        override suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?) = chapter * 1_000 + first!!.quote!!.toInt()..chapter * 1_000 + last!!.quote!!.toInt()
    }
    @Volatile private var voiced: (Int) -> String = { all[it] }
    @Volatile private var offline = false
    /** Runs before anything is looked up in the ebook's text. */
    @Volatile private var looksUp: suspend () -> Unit = {}
    private val ears = Ears { _, start, seconds -> if (offline) throw IOException("offline"); all.indices.filter { second(it) >= start && second(it) < start + seconds }.map { Heard(voiced(it), second(it)) } }

    private val on = MutableStateFlow(false)
    private var began = 0L; private var from = 0.0
    private val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val voice = object : BookVoice {
        override val on = this@ReaderVoiceTest.on
        override val isThere get() = isOn
        override val isOn get() = this@ReaderVoiceTest.on.value
        override val speed = 8f
        override val position get() = if (isOn) from + (System.nanoTime() - began) / 1e9 * speed else from
        override fun listen() { from = runBlocking { h.heard("one").seconds ?: 0.0 }; began = System.nanoTime(); said += "listen"; this@ReaderVoiceTest.on.value = true }
        override suspend fun hush() { if (isOn) { val at = position; h.listening.heard("one", at, h.begin("one")); from = at; this@ReaderVoiceTest.on.value = false }; said += "hush" }
    }
    private val kept = MutableStateFlow(true)
    private val together by lazy { Together(h.dao, h.audio, h.accounts, h.progress, h.listening, ears, object : Texts { override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T? = withContext(Dispatchers.Default) { looksUp(); use(words) } }, { places }, h.queue::push) }
    private var places = Places.TOGETHER
    private val rv by lazy { ReaderVoice(1, together, voice, screen, MutableStateFlow(true), kept, { false }, {}, flowOf(true), { open.stop() }, { json -> file.spot(json)?.let { "C${it.first}" } }, { "C$it" }) }

    private inner class View : PageView {
        var chapter = 0; var page = 0
        /** How long until a page says it's there. */
        @Volatile var late = 20L
        @Volatile var mark: String? = null
        override fun go(locator: Locator) { val at = locator.text.highlight?.removePrefix("at ")?.toDoubleOrNull() ?: locator.locations.progression ?: 0.0; show(file.chapterOf(locator.href)!!, (at * 20 + 1e-9).toInt()) }
        override fun turn(by: Int) { val n = chapter * 20 + page + by; show(n / 20, n % 20) }
        fun show(c: Int, p: Int) { chapter = c; page = p; screen.launch { delay(late); reading.report(PageReport(c, p, 20, file.locator(c, ChapterSpot(p / 20.0)))) } }
        override suspend fun script(js: String): String = when {
            "data-sr-mark" in js -> { mark = Regex("\"at ([0-9.]+)\"").find(js)?.groupValues?.get(1)?.let { "$chapter:$it" }; "null" }
            "/* edges */" in js -> """{"first":{"css":"body","before":"","quote":"${page * 50}"},"last":{"css":"body","before":"","quote":"${page * 50 + 49}"}}"""
            "getAttribute('style')" in js -> "\"x\""
            js.startsWith("[") -> "[$page,20]"
            else -> Regex("\"at ([0-9.]+)\"").find(js)?.let { if ((it.groupValues[1].toDouble() * 20 + 1e-9).toInt() == page) "$page" else "-1" } ?: "$page"
        }
    }
    private val view = View()

    @Before fun begin(): Unit = runBlocking {
        Dispatchers.setMain(main); h.abs.add(FakeAbs.Item("one", "First")); ready(); h.addAudiobooks()
        file = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!; assertTrue(together.prove(1))
    }
    @After fun end() { screen.cancel(); Dispatchers.resetMain(); thread.shutdown(); file.close() }

    private suspend fun page() = view.chapter * 20 + view.page
    private suspend fun opens() { open = open(); reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING } }
    private suspend fun reads(word: Int) { h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, runBlocking { words.place(word) }) } }
    private suspend fun hears(word: Int) { h.listening.heard("one", second(word), h.begin("one")) }
    private suspend fun until(what: String, condition: suspend () -> Boolean) { repeat(1_000) { broke?.let { throw AssertionError("it broke", it) }; if (condition()) return; Thread.sleep(10) }; throw AssertionError("never: $what. page ${page()}, ${rv.line.value}, ${rv.following.value}, voice at ${voice.position}, $said, ${h.heard("one")}") }
    /** Whatever she does comes on the main thread, in one go. */
    private suspend fun ui(what: () -> Unit) = withContext(main) { what() }
    private suspend fun turn(by: Int) = withContext(main) { assertTrue(reading.turn(by)); rv.sheTurned() }

    @Test fun `read along rejects a delayed library locator after the pending turn has been saved`() = runBlocking {
        reads(100)
        val stale = state().locatorJson
        open = open()
        reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600)
        reading.start()
        until("on the saved page") { withContext(main) { reading.startPage(stale)?.page == 2 } }
        ui { assertTrue(reading.turn(1)) }
        until("new page on screen") { withContext(main) { reading.page.value?.page == 3 && reading.visible() != null } }
        open.stop()
        val saved = state().locatorJson
        ui {
            assertTrue(open.awaiting() == null)
            assertTrue(stale != saved)
            assertEquals(null, reading.startPage(stale))
            assertEquals(null, reading.startPage(null))
            assertEquals(3, reading.startPage(saved)?.page)
        }
    }

    @Test fun `a confirmed paused player moves only the visible page and a manual turn clears its cue`() = runBlocking {
        reads(100)
        val paused = object : BookVoice by voice {
            override val isThere = true
            override val position = 600.0
        }
        val controller = ReaderVoice(1, together, paused, screen, MutableStateFlow(true), kept, { false }, {},
            flowOf(false), { open.stop() }, { null }, { "C$it" }, explicit = true)
        kept.value = false
        open = open()
        reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600)
        reading.start()
        screen.launch { controller.run(reading) }
        until("her own place") { page() == 2 && reading.stage.value == Reading.Stage.READING }
        val direct = state()
        ui {
            controller.beginSession(Known(intArrayOf(100, 1_320), doubleArrayOf(60.0, 600.0), doubleArrayOf()))
            kept.value = true
        }
        until("paused cue") { page() == 26 && view.mark != null }
        open.stop()
        assertEquals(direct, state())
        assertTrue(said.isEmpty())
        ui { assertTrue(reading.turn(1)); controller.sheTurned() }
        until("her turn is reported") { reading.page.value?.let { it.chapter == 1 && it.page == 7 } == true && view.mark == null }
        assertTrue(said.isEmpty())
        open.stop()
        assertTrue(state().localRevision > direct.localRevision)
    }

    @Test fun `in a gap a paused player neither moves the page nor shows a cue`() = runBlocking {
        reads(100)
        val paused = object : BookVoice by voice {
            override val isThere = true
            override val position = 604.0
        }
        val controller = ReaderVoice(1, together, paused, screen, MutableStateFlow(true), kept, { false }, {},
            flowOf(true), { open.stop() }, { null }, { "C$it" }, explicit = true)
        controller.beginSession(Known(intArrayOf(1_320), doubleArrayOf(600.0), doubleArrayOf(602.0, 606.0)))
        open = open()
        reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600)
        reading.start()
        screen.launch { controller.run(reading) }
        until("her page") { page() == 2 && reading.stage.value == Reading.Stage.READING }
        delay(300)
        assertEquals(2, page())
        assertEquals(null, view.mark)
        assertTrue(!controller.canReturn())
        assertTrue(said.isEmpty())
    }

    @Test fun `she opens the book where she had listened, and finds her way back`() = runBlocking {
        reads(100); together.audioFollows(1); hears(1_320); opens(); until("the voice's page") { page() == 26 }; until("the line") { rv.line.value == VoiceLine.Went("C0") }; until("the bar") { view.mark in listOf("1:0.32", "1:0.321", "1:0.319") }
        ui { rv.back(toHers = true) }; until("her page") { page() == 2 }; assertEquals(VoiceLine.None, rv.line.value); until("the audio too") { abs(h.heard("one").seconds!! - second(100)) < 1 }
    }

    @Test fun `it stopped on this very page, so nothing moves`() = runBlocking {
        reads(100); together.audioFollows(1); hears(130); opens(); until("the bar") { view.mark != null }; assertEquals(2, page()); assertEquals(VoiceLine.None, rv.line.value)
    }

    @Test fun `listen from this page, and the pages turn with the voice`() = runBlocking {
        opens(); turn(1); delay(60); turn(1); delay(60); ui { rv.listenHere { said += "elsewhere" } }; until("it reads") { on.value }; assertEquals(listOf("hush", "listen"), said); assertTrue("${voice.position}", abs(from - second(100)) < 1)
        until("two pages on") { page() == 4 }; assertEquals(Following.WITH, rv.following.value); assertTrue("at ${voice.position}, page 4 begins at ${second(200)}", abs(voice.position - second(200)) < 8); assertEquals("C0", rv.chapter.value)
        // Her own turn. The voice goes on, and waits to be asked back.
        turn(3); until("away") { rv.following.value == Following.AWAY }; delay(1_500); assertEquals(7, page()); ui { rv.comeBack() }; until("back at the voice") { page() < 7 && rv.following.value == Following.WITH }
        val there = page(); voice.hush(); until("silent") { rv.following.value == null }; until("tied") { together.look(1)!!.step == codes.noli.sniffreader.domain.Step.NOTHING }; assertEquals(there, page())
    }

    @Test fun `a page that isn't read aloud, and no network`() = runBlocking {
        voiced = { if (it in 1_200..1_999) "x$it" else all[it] }; reads(1_700); opens(); ui { rv.listenHere {} }; until("not found") { rv.line.value is VoiceLine.NotFound }; assertEquals(listOf("hush"), said); ui { rv.listenThere() }; assertEquals("listen", said.last()); voice.hush()
        offline = true; ui { rv.listenHere {} }; until("offline") { (rv.line.value as? VoiceLine.NotFound)?.offline == true }; ui { rv.cancel() }; assertEquals(VoiceLine.None, rv.line.value)
    }

    @Test fun `both have moved, so she's asked, and it begins with her answer`() = runBlocking {
        reads(100); together.audioFollows(1); reads(300); hears(1_500); rv.wantsVoice = true; opens(); until("asked") { rv.line.value == VoiceLine.Ask("C1") }; assertTrue(said.isEmpty())
        ui { rv.answer(there = true) }; until("there") { page() == 30 }; until("and it reads") { "listen" in said }; assertTrue(abs(from - second(1_500)) < 1)
    }

    @Test fun `stay here moves the audio, and turning the page is an answer too`() = runBlocking {
        reads(100); together.audioFollows(1); reads(300); hears(1_500); opens(); until("asked") { rv.line.value is VoiceLine.Ask }; ui { rv.answer(there = false) }; until("the audio is here") { abs(h.heard("one").seconds!! - second(300)) < 1 }; assertEquals(6, page())
        places = Places.ASK; hears(900); rv.sheTurned(); assertEquals(VoiceLine.None, rv.line.value)
    }

    @Test fun `her page is still hers when the screen comes back`() = runBlocking {
        val lit = MutableStateFlow(true); val rv = ReaderVoice(1, together, voice, screen, lit, kept, { false }, {}, flowOf(false), { open.stop() }, { null }, { "C$it" })
        reads(100); together.audioFollows(1); open = open(); reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING }
        voice.listen(); until("with") { rv.following.value == Following.WITH }; withContext(main) { assertTrue(reading.turn(9)); rv.sheTurned() }; until("away") { rv.following.value == Following.AWAY }
        val hers = page(); lit.value = false; until("dark") { rv.following.value == null }; lit.value = true; until("away as before") { rv.following.value == Following.AWAY }; delay(500); assertEquals(hers, page())
        // A pause and Play on the headset don't take it either.
        voice.hush(); until("silent") { rv.following.value == null }; voice.listen(); until("still away") { rv.following.value == Following.AWAY }; delay(500); assertEquals(hers, page())
        ui { rv.comeBack() }; until("with again") { rv.following.value == Following.WITH && page() < hers }
    }

    @Test fun `paused, she reads on, and Play goes on from her page`() = runBlocking {
        reads(100); opens(); ui { rv.listenHere {} }; until("it reads") { on.value }; until("with") { rv.following.value == Following.WITH }; delay(300); voice.hush(); until("silent") { rv.following.value == null }; val stopped = voice.position; val there = page()
        // Right away it goes on where it stopped, without looking for anything.
        said.clear(); until("tied") { together.look(1)!!.step == codes.noli.sniffreader.domain.Step.NOTHING }; ui { rv.play() }; until("it goes on") { on.value }; assertEquals(listOf("listen"), said); assertTrue(abs(from - stopped) < .1); voice.hush(); until("silent") { rv.following.value == null }
        // A page on and back again: still where it stopped, not at the top of the page.
        val again = voice.position; turn(1); delay(80); turn(-1); delay(80); ui { rv.play() }; until("it goes on") { on.value }; assertTrue("$from $again", abs(from - again) < .5); voice.hush(); until("silent") { rv.following.value == null }
        // Three pages on: from the first word of her page.
        val at = page(); assertTrue(at - there <= 2); repeat(3) { turn(1); delay(80) }; ui { rv.play() }; until("it reads") { on.value }; assertEquals(second((at + 3) * 50), from, 1.0); until("with her") { rv.following.value == Following.WITH }; assertTrue(page() >= at + 3)
    }

    @Test fun `the way back doesn't cover page after page`() = runBlocking {
        reads(100); together.audioFollows(1); hears(1_320); opens(); until("the line") { rv.line.value is VoiceLine.Went }; voice.listen(); until("the voice turns the page") { page() > 26 }; until("gone") { rv.line.value == VoiceLine.None }
        assertTrue(together.wayBackForPage(1) != null)
    }

    @Test fun `skipped and paused before the page came along - the old page isn't tied to the new second`() = runBlocking {
        reads(100); opens(); ui { rv.listenHere {} }; until("it reads") { on.value }; until("a page on") { page() >= 3 }; val there = page()
        // The voice is ten pages on, and nobody has listened there yet.
        offline = true; began -= 25_000_000_000; ui { rv.skipped() }; voice.hush(); until("silent") { rv.following.value == null }; delay(300); offline = false
        assertEquals(codes.noli.sniffreader.domain.Step.PAGE_FOLLOWS, together.look(1)!!.step); assertEquals(there, page()); assertEquals(Followed.DONE, together.pageFollows(1)); until("the voice's page") { page() >= there + 9 }
    }

    /** Something was heard here that her phone doesn't know, and it went on too. She opens the book to read. */
    private suspend fun elsewhere() {
        reads(100); together.audioFollows(1, asked = true); h.listening.push(h.key, "one"); hears(300); h.abs.elsewhere("one", second(1_320))
        opens(); until("asked") { rv.line.value is VoiceLine.Elsewhere }; assertEquals(2, page()); assertEquals(codes.noli.sniffreader.domain.Step.NOTHING, together.look(1)!!.step)
    }
    private suspend fun settled() { until("nothing is open") { together.look(1)!!.let { it.elsewhere == null && it.step == codes.noli.sniffreader.domain.Step.NOTHING } }; assertEquals(VoiceLine.None, rv.line.value) }

    @Test fun `she turns a page before the question is there - it doesn't come any more`() = runBlocking {
        reads(100); together.audioFollows(1, asked = true); h.listening.push(h.key, "one"); hears(300); h.abs.elsewhere("one", second(1_320))
        val asked = java.util.concurrent.CountDownLatch(1); looksUp = { asked.countDown(); delay(600) }
        opens(); until("it looks for the chapter") { asked.count == 0L }; turn(1); delay(1_500); assertEquals(VoiceLine.None, rv.line.value); assertEquals(3, page())
        looksUp = {}; assertTrue(together.look(1)!!.elsewhere != null)
    }

    @Test fun `she jumps to a chapter that takes its time, and wants to hear it - the voice begins there`() = runBlocking {
        reads(100); together.audioFollows(1, asked = true); open = open(); reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 5_000); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING }
        view.late = 2_000; withContext(main) { assertTrue(reading.jump(file.locator(1, ChapterSpot(.3)))); rv.sheTurned() }; delay(100); ui { rv.listenHere {} }
        until("it reads") { on.value }; assertTrue("$from", abs(from - second(1_300)) < 1); voice.hush()
    }

    @Test fun `heard here and on her phone - she goes to where her phone is`() = runBlocking {
        elsewhere(); ui { rv.answer(there = true) }; until("where her phone is") { page() == 26 }; settled(); assertEquals(second(1_320), h.heard("one").seconds!!, 0.0)
    }

    @Test fun `heard here and on her phone - she stays, and the audio comes to her page`() = runBlocking {
        elsewhere(); ui { rv.answer(there = false) }; until("along") { abs(h.heard("one").seconds!! - second(100)) < 1 }; settled(); assertEquals(2, page()); h.listening.push(h.key, "one"); assertEquals(second(100), h.abs.place("one")!!.seconds, 1.0)
    }

    @Test fun `finished on her phone while something was heard here - she marks it, and the book is finished`() = runBlocking {
        reads(100); together.audioFollows(1, asked = true); h.listening.push(h.key, "one"); hears(300); reads(150); h.abs.elsewhere("one", second(2_000), finished = true)
        opens(); until("asked") { (rv.line.value as? VoiceLine.Elsewhere)?.shown?.finished == true }; ui { rv.answer(there = true) }; until("finished") { reading.stage.value == Reading.Stage.FINISHED }
        assertEquals(codes.noli.sniffreader.domain.ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.toState().status); assertEquals(codes.noli.sniffreader.domain.ReadStatus.FINISHED, h.heard("one").status)
    }

    @Test fun `the page's question comes late, over the one about the audio - her answer is enough`() = runBlocking {
        elsewhere(); ui { rv.pageAnswers() }; assertEquals(VoiceLine.None, rv.line.value); assertTrue(together.look(1)!!.elsewhere != null)
    }

    @Test fun `asked about another device's page, she just reads on - and the voice still begins at her page and turns the next ones`() = runBlocking {
        reads(100); h.progress.push(h.key, 1); reads(120); other(1_300 / 2_000.0); opens(); until("asked") { open.question.value != null }; assertEquals(2, page())
        turn(1); delay(60); turn(1); delay(60); ui { rv.listenHere {} }; until("it reads") { on.value }; assertTrue("$from", abs(from - second(200)) < 1); until("a page on") { page() == 5 }; assertEquals(Following.WITH, rv.following.value)
        assertTrue("it's still open, for the next time", open.question.value != null); voice.hush()
    }

    @Test fun `another device has both the page and the audio at one place - after her answer they're together here too`() = runBlocking {
        reads(100); together.audioFollows(1, asked = true); h.listening.push(h.key, "one"); h.progress.push(h.key, 1); h.abs.elsewhere("one", second(1_330)); other(1_300 / 2_000.0)
        opens(); until("asked") { open.question.value != null }; delay(300); assertEquals(VoiceLine.None, rv.line.value)
        ui { rv.leaves(far = true) }; open.answer(open.question.value!!, yes = true); withContext(main) { rv.pageAnswered() }
        until("there") { page() == 26 }; until("together") { together.look(1)!!.step == codes.noli.sniffreader.domain.Step.NOTHING }; assertEquals(second(1_330), h.heard("one").seconds!!, 0.0); assertEquals(VoiceLine.None, rv.line.value)
    }

    @Test fun `while she reads, the audio goes along every now and then`() = runBlocking {
        val rv = ReaderVoice(1, together, voice, screen, MutableStateFlow(true), kept, { false }, {}, flowOf(false), { open.stop() }, { "C0" }, { "C$it" }, leadAfter = 400)
        suspend fun turn(by: Int) = withContext(main) { if (reading.turn(by)) rv.sheTurned() }
        reads(100); together.audioFollows(1); open = open(); reading = Reading(file, open, view, screen, MutableStateFlow(true)); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING }
        val was = h.heard("one").seconds!!; delay(900); assertEquals("she has only looked at it", was, h.heard("one").seconds!!, 0.0)
        turn(1); until("page 3") { page() == 3 }; until("along") { abs(h.heard("one").seconds!! - second(150)) < 1.5 }; assertEquals(3, page())
        turn(1); turn(1); until("page 5") { page() == 5 }; until("along again") { abs(h.heard("one").seconds!! - second(250)) < 1.5 }
        // She turns on while the first word of the page before is looked up, and that page is saved.
        turn(1); looksUp = { looksUp = {}; turn(1); delay(700) }; until("page 7") { page() == 7 }; until("along with that one") { abs(h.heard("one").seconds!! - second(350)) < 1.5 }; assertEquals(codes.noli.sniffreader.domain.Step.NOTHING, together.look(1)!!.step)
        // She wants to hear it before it was looked for.
        turn(1); delay(100); ui { rv.play() }; until("it reads") { on.value }; assertTrue("${h.heard("one").seconds}", abs(from - second(400)) < 1.5); voice.hush(); rv.close()
    }

    @Test fun `back to her own page while it reads, and the voice's page isn't saved over it`() = runBlocking {
        reads(100); together.audioFollows(1); hears(1_320); opens(); until("the line") { rv.line.value is VoiceLine.Went }; voice.listen(); until("with") { rv.following.value == Following.WITH && rv.line.value is VoiceLine.Went }
        ui { rv.back(toHers = true) }; until("her page") { page() == 2 }; until("away") { rv.following.value == Following.AWAY }; delay(1_500); assertEquals(2, page()); open.stop(); voice.hush(); delay(300)
        assertEquals(2, (file.spot(h.dao.state(h.key, 1)!!.toState().locatorJson!!)!!.second.progression * 20 + 1e-6).toInt())
    }

    @Test fun `the screen goes dark while the voice's page is on its way - that page is forgotten`() = runBlocking {
        val lit = MutableStateFlow(true); val rv = ReaderVoice(1, together, voice, screen, lit, kept, { false }, {}, flowOf(false), { open.stop() }, { "C0" }, { "C$it" })
        reads(100); together.audioFollows(1); open = open(); reading = Reading(file, open, view, screen, lit, limit = 5_000); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING }
        // The voice is in the next chapter, and that takes a while to show.
        hears(1_300); view.late = 1_500; voice.listen(); until("on its way") { view.chapter == 1 }; lit.value = false; until("let go") { rv.following.value == null }
        delay(300); voice.hush(); hears(1_700); view.late = 20; lit.value = true; until("where the voice stopped") { view.chapter == 1 && page() == 34 }; until("nothing to do") { together.look(1)!!.step == codes.noli.sniffreader.domain.Step.NOTHING }
        assertEquals(1_700, (file.spot(h.dao.state(h.key, 1)!!.toState().locatorJson!!)!!.let { (c, s) -> c * 1_000 + Math.round(s.progression * 1_000).toInt() }) / 50 * 50)
    }

    @Test fun `it reads on behind the dark screen and stops there, and the page is the voice's when it's light`() = runBlocking {
        val lit = MutableStateFlow(true); val rv = ReaderVoice(1, together, voice, screen, lit, kept, { false }, {}, flowOf(false), { open.stop() }, { "C0" }, { "C$it" })
        reads(100); together.audioFollows(1); open = open(); reading = Reading(file, open, view, screen, MutableStateFlow(true), limit = 600); reading.start(); screen.launch { rv.run(reading) }; until("a page") { reading.stage.value == Reading.Stage.READING }
        lit.value = false; delay(100); hears(1_320); assertEquals(2, page()); lit.value = true; until("the voice's page") { page() == 26 }; until("the way back") { rv.line.value is VoiceLine.Went }
    }

    @Test fun `heard to the end and reading it again, Listen begins at her page`() = runBlocking {
        reads(300); h.listening.markFinished(1); h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(codes.noli.sniffreader.domain.ProgressRules.markUnread(it), runBlocking { words.place(400) }) }
        assertEquals(codes.noli.sniffreader.domain.ReadStatus.FINISHED, h.heard("one").status); rv.wantsVoice = true; opens(); until("it reads") { on.value }; assertEquals(second(400), from, 1.0)
    }

    @Test fun `another edition is proven again before it reads`() = runBlocking {
        reads(300); opens(); words.checksum = "v2"; ui { rv.listenHere { said += "elsewhere" } }; until("it reads") { on.value }; assertTrue(abs(from - second(300)) < 1); assertEquals(Proof.PROVEN, h.recording("one").proof)
    }

    @Test fun `the pages begin to turn as soon as it's proven`() = runBlocking {
        kept.value = false; reads(100); hears(100); opens(); voice.listen(); delay(300); assertEquals(null, rv.following.value); kept.value = true; until("with") { rv.following.value == Following.WITH }; until("a page on") { page() >= 3 }
    }
}
