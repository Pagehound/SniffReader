package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.Heard
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Step
import codes.noli.sniffreader.domain.Words
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.math.abs
import kotlin.random.Random

/** The page and the audio of a book, at one place. The words are made up, and so is the voice: 2.5 of them a second after 20 s of credits. */
@RunWith(AndroidJUnit4::class)
class TogetherTest {
    private val r = Random(3)
    private val vocabulary = List(900) { n -> "bdfghklmnprst".let { c -> "${c[n % 13]}${"aeiou"[n % 5]}${c[n / 13 % 13]}${"aeiou"[n / 65 % 5]}${if (n > 400) "n" else ""}" } }
    private val chapters = List(4) { List(600) { vocabulary[(900 * r.nextDouble() * r.nextDouble()).toInt()] }.joinToString(" ") }
    private val all = chapters.flatMap(Words::of)
    private fun second(word: Int) = 20 + word * .4
    private fun word(second: Double) = ((second - 20) / .4).toInt()

    private val book = object : BookWords {
        override val text = BookText(chapters)
        @Volatile override var checksum = "v1"
        override suspend fun place(word: Int) = page(word)
        override suspend fun spot(word: Int) = text.chapterOf(word) to codes.noli.sniffreader.domain.ChapterSpot(0.0)
        override suspend fun word(place: Place): Int? = JSONObject(place.locatorJson).optInt("word", -1).takeIf { it >= 0 }
        override suspend fun word(record: ServerRecord): Int? = (record.percentage * all.size).toInt()
        override suspend fun words(chapter: Int, first: codes.noli.sniffreader.domain.ChapterSpot?, last: codes.noli.sniffreader.domain.ChapterSpot?) = IntRange.EMPTY
    }
    private fun page(word: Int) = Place("""{"word":$word}""", 1 + word / 600, word.toDouble() / all.size)
    private val texts = object : Texts { @Volatile var isHere = true; override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T? = if (isHere) use(book) else null }
    /** Runs before each sample. */
    @Volatile private var listens: suspend () -> Unit = {}
    private var samples = 0
    @Volatile private var reads: (Int) -> String = { all[it] }
    private val ears = Ears { _: RecordingEntity, start, seconds -> samples++; listens(); all.indices.filter { second(it) >= start && second(it) < start + seconds }.map { Heard(if (it % 10 == 9) "zzz" else reads(it), second(it)) } }

    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }
    private val h = Harness(cwa)
    private val abs = h.abs.apply { add(FakeAbs.Item("one", "First")) }
    private var places = Places.TOGETHER
    private var reading = false
    private val together = Together(h.dao, h.audio, h.accounts, h.progress, h.listening, ears, texts, { places }, h.queue::push, isReading = { reading })
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Before fun ready() = runBlocking { h.signInAndSync(); h.runDownloads(); h.addAudiobooks(); assertTrue(together.prove(1)); samples = 0; Unit }
    @After fun close() { scope.cancel(); h.close() }

    private suspend fun pageAt() = h.dao.state(h.key, 1)?.toState() ?: codes.noli.sniffreader.domain.ProgressState()
    private suspend fun tie() = h.audio.tie(h.key, "one")?.tie
    private suspend fun step() = together.look(1)!!.step
    /** She turns to that page. */
    private suspend fun read(word: Int) { h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, page(word)) } }
    private suspend fun hear(second: Double) { assertNotNull(h.listening.heard("one", second, h.begin("one"))) }
    private suspend fun open() = h.progress.open(1, scope)!!

    @Test fun `it's only proven when the voice reads this book, in order`() = runBlocking {
        assertEquals(Proof.PROVEN, h.recording("one").proof); assertTrue(together.prove(1)); assertEquals(0, samples) // Once is enough.
        book.checksum = "v2"; reads = { "x$it" }; assertTrue(together.prove(1)); assertEquals(Proof.DIFFERENT, h.recording("one").proof)
        book.checksum = "v3"; reads = { all[it] }; listens = { throw IOException("offline") }; assertFalse(together.prove(1))
        listens = {}; assertTrue(together.prove(1)); assertEquals(Proof.PROVEN, h.recording("one").proof)
        // Music at one of the places.
        book.checksum = "v4"; samples = 0; reads = { if (second(it) in 490.0..530.0) "la" else all[it] }; assertTrue(together.prove(1)); assertEquals(Proof.PROVEN, h.recording("one").proof); assertEquals(4, samples)
        // Another language isn't even listened to.
        abs.items["one"] = abs.items["one"]!!.copy(language = "German", updatedAt = 5, tracks = 2); h.recordings.sync(); samples = 0; assertTrue(together.prove(1)); assertEquals(Proof.DIFFERENT, h.recording("one").proof); assertEquals(0, samples)
        texts.isHere = false; book.checksum = "v5"; abs.items["one"] = abs.items["one"]!!.copy(language = null, updatedAt = 6, tracks = 1); h.recordings.sync(); assertFalse(together.prove(1)) // The ebook isn't here.
    }

    @Test fun `she reads, and the audio follows`() = runBlocking {
        assertEquals(Step.NOTHING, step()); read(900); assertEquals(Step.AUDIO_FOLLOWS, step())
        assertEquals(Followed.DONE, together.audioFollows(1))
        val a = h.heard("one"); assertEquals(second(900), a.seconds!!, 1.0); assertTrue(a.onlyFollowed); assertEquals(ReadStatus.READING, a.status); assertTrue("one" in h.queue.listening)
        assertEquals(Step.NOTHING, step()); assertEquals(Followed.NOT_NOW, together.audioFollows(1)); assertNull(together.wayBackForAudio(1))
        // From there it's close.
        samples = 0; read(930); together.audioFollows(1); assertEquals(second(930), h.heard("one").seconds!!, 1.0); assertEquals(1, samples)
    }

    @Test fun `she listens, and the page follows`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(1_500)); assertEquals(Step.PAGE_FOLLOWS, step())
        assertEquals(Followed.DONE, together.pageFollows(1)); assertTrue(abs(word() - 1_500) <= 2); assertEquals(Step.NOTHING, step()); assertTrue((h.key to 1L) in h.queue.pushes)
        // There's a way back to her own page, also after more listening, and the audio goes with it.
        hear(second(1_700)); together.pageFollows(1); assertTrue(abs(word() - 1_700) <= 2)
        val back = together.wayBackForPage(1)!!; assertEquals(300, JSONObject(back.place!!.locatorJson).getInt("word")); samples = 0
        assertTrue(together.pageGoesBack(1)); assertEquals(300, word()); assertEquals(second(300), h.heard("one").seconds!!, 1.0); assertEquals(0, samples); assertEquals(Step.NOTHING, step()); assertNull(together.wayBackForPage(1))
        // And the audio has one of its own, to where she had listened.
        assertEquals(second(1_700), together.wayBackForAudio(1)!!.seconds!!, 1.0); assertTrue(together.audioGoesBack(1)); assertEquals(second(1_700), h.heard("one").seconds!!, 1.0)
    }
    private suspend fun word() = JSONObject(pageAt().locatorJson!!).getInt("word")

    @Test fun `the voice turns the pages of an open book, and none of them counts as hers`() = runBlocking {
        val open = open(); open.landed(open.target.value!!, page(0)); assertTrue(open.turn()); open.report(page(300)); open.stop(); together.audioFollows(1); val at = open.target.value
        hear(second(340)); assertTrue(open.follow()); open.report(page(450)); assertEquals(Followed.DONE, together.voiceTurned(1, first = 450) { 451 })
        assertEquals(450, word()); assertTrue(open.target.value === at) // It isn't sent anywhere. She's on that page.
        hear(second(600)); assertTrue(open.follow()); open.report(page(600)); together.voiceTurned(1, 600) { 602 }; assertEquals(Step.NOTHING, step())
        open.stop(); assertEquals(600, word()); assertEquals(300, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word"))
        // Her own turn is hers again, and until it's saved the voice leaves the page alone.
        assertTrue(open.turn()); open.report(page(750)); assertFalse(open.follow()); open.stop(); assertTrue(open.follow()); assertEquals(750, word()); assertEquals(Step.AUDIO_FOLLOWS, step())
    }

    @Test fun `on her phone too`() = runBlocking {
        read(300); together.audioFollows(1); h.listening.push(h.key, "one"); abs.elsewhere("one", second(1_200)); h.recordings.sync()
        assertEquals(Step.PAGE_FOLLOWS, step()); together.pageFollows(1); assertTrue(abs(word() - 1_200) <= 2)
    }

    @Test fun `what she does while the app listens is worth more`() = runBlocking {
        read(300); listens = { listens = {}; read(310) }; assertEquals(Followed.NOT_NOW, together.audioFollows(1)); assertEquals(null, h.heard("one").seconds); assertNull(tie())
        together.audioFollows(1); hear(second(1_000)); listens = { listens = {}; hear(second(1_100)) }; assertEquals(Followed.NOT_NOW, together.pageFollows(1)); assertEquals(310, word())
        // The voice has begun in the meantime.
        together.pageFollows(1); read(500); listens = { listens = {}; h.listening.started("one", 1000.0) }; assertEquals(Followed.NOT_NOW, together.audioFollows(1)); assertEquals(second(1_100), h.heard("one").seconds!!, 0.1); h.listening.playing = null
    }

    @Test fun `both have moved`() = runBlocking {
        read(300); together.audioFollows(1); read(400); hear(second(1_500)); assertEquals(Step.BOTH_MOVED, step()); assertFalse(together.stopsWithin(1, 400..599))
        assertEquals(Followed.NOT_NOW, together.pageFollows(1)); assertEquals(400, word()) // Not without asking.
        assertEquals(Followed.DONE, together.pageFollows(1, asked = true)); assertTrue(abs(word() - 1_500) <= 2); assertEquals(400, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word"))
        // By herself at the same page.
        read(1_600); hear(second(1_660)); assertEquals(Step.BOTH_MOVED, step()); assertTrue(together.stopsWithin(1, 1_600..1_800)); assertEquals(Step.NOTHING, step()); assertEquals(1_600, word()); assertEquals(second(1_660), h.heard("one").seconds!!, 0.0)
    }

    @Test fun `the audio goes back together with the page it belonged to, and not with the one she has read to since`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(1_500)); assertEquals(Followed.DONE, together.pageFollows(1)); read(2_000); assertEquals(Followed.DONE, together.audioFollows(1)); assertEquals(second(2_000), h.heard("one").seconds!!, 1.0)
        val back = together.wayBackForAudio(1)!!; assertEquals(second(1_500), back.seconds!!, .5); assertEquals(1_500.0, JSONObject(back.page!!.locatorJson).getInt("word").toDouble(), 2.0)
        assertTrue(together.audioGoesBack(1)); assertEquals(second(1_500), h.heard("one").seconds!!, .5); assertTrue(abs(word() - 1_500) <= 2); assertEquals(Step.NOTHING, step())
    }

    @Test fun `another text of the same book is proven, and nothing of the old one is left`() = runBlocking {
        hear(second(1_500)); together.pageFollows(1); assertNotNull(tie()); assertTrue(together.isProven(1)); book.checksum = "v2"
        assertTrue(together.prove(1)); assertEquals(Proof.PROVEN, h.recording("one").proof); assertNull(h.audio.tie(h.key, "one"))
        // Other files while it's being proven: that was about the old ones.
        book.checksum = "v3"; listens = { listens = {}; abs.items["one"] = abs.items["one"]!!.copy(updatedAt = 7, tracks = 3); h.recordings.sync() }
        assertFalse(together.prove(1)); assertEquals(Proof.UNKNOWN, h.recording("one").proof); assertTrue(together.prove(1)); assertEquals(Proof.PROVEN, h.recording("one").proof)
    }

    @Test fun `other files while a word is looked for - the second that was found isn't used`() = runBlocking {
        hear(second(300)); together.pageFollows(1); read(1_800); val before = h.heard("one").seconds; var n = 0
        listens = { if (++n == 1) { listens = {}; abs.items["one"] = abs.items["one"]!!.copy(updatedAt = 8, tracks = 2); h.recordings.sync() } }
        assertTrue(together.audioFollows(1) != Followed.DONE); assertEquals(before, h.heard("one").seconds); assertNull(h.audio.tie(h.key, "one")); assertEquals(1_800, word())
    }

    @Test fun `it stopped on the page she's on`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(420)); assertEquals(Step.PAGE_FOLLOWS, step()); assertFalse(together.stopsWithin(1, 100..299)); assertTrue(together.stopsWithin(1, 300..520))
        assertEquals(300, word()); assertEquals(Step.NOTHING, step()); assertNull(together.wayBackForPage(1)) // Nothing has moved.
        read(700); hear(second(750)); assertEquals(Step.BOTH_MOVED, step()); assertTrue(together.stopsWithin(1, 700..900)); assertEquals(Step.NOTHING, step())
    }

    @Test fun `what isn't read aloud stays where it is`() = runBlocking {
        read(300); together.audioFollows(1); val before = h.heard("one"); val tie = tie()
        reads = { if (it in 1_900..2_400) "nn$it" else all[it] }; read(2_100)
        assertEquals(Followed.NOT_FOUND, together.audioFollows(1)); assertEquals(before, h.heard("one")); assertEquals(tie, tie())
        listens = { throw IOException("offline") }; assertEquals(Followed.NO_NETWORK, together.audioFollows(1)); assertEquals(tie, tie())
    }

    @Test fun `apart, or another text, nothing follows`() = runBlocking {
        read(300); places = Places.APART; assertEquals(Step.NOTHING, step()); assertEquals(Followed.NOT_NOW, together.audioFollows(1)); places = Places.TOGETHER; together.audioFollows(1); assertNotNull(tie())
        read(400); book.checksum = "another edition"; assertEquals(Followed.NOT_NOW, together.audioFollows(1)); assertEquals(Proof.UNKNOWN, h.recording("one").proof); assertNull(tie())
        assertTrue(together.prove(1)); assertEquals(Step.BOTH_MOVED, step())
    }

    @Test fun `an open book goes there at once, and a page she turns first stays`() = runBlocking {
        val open = open(); open.landed(open.target.value!!, page(0)); assertTrue(open.turn()); open.report(page(300)); open.stop(); together.audioFollows(1)
        hear(second(1_500)); val before = open.target.value; assertEquals(Followed.DONE, together.pageFollows(1)); assertTrue(open.target.value !== before); assertFalse(open.turn()) // On the way.
        open.landed(open.target.value!!, page(1_500)); hear(second(1_800)); listens = { listens = {}; assertTrue(open.turn()); open.report(page(1_520)) }
        assertEquals(Followed.NOT_NOW, together.pageFollows(1)); assertEquals(1_520, word())
    }

    @Test fun `a page only the Calibre server knows is found, and can be gone back to`() = runBlocking {
        h.dao.book(h.key, 1)!!.partialMd5!!.let { md5 -> cwa.progress["dev/$md5"] = JSONObject().put("document", md5).put("progress", "/body/DocFragment[2]").put("percentage", .25).put("device_id", "KO").put("timestamp", 1) }; h.progress.hydrate(h.accounts.current()!!, 1); assertNull(pageAt().locatorJson); assertEquals(Step.AUDIO_FOLLOWS, step())
        assertEquals(Followed.DONE, together.audioFollows(1)); assertEquals(second(all.size / 4), h.heard("one").seconds!!, 1.0)
        hear(second(1_500)); together.pageFollows(1); assertTrue(together.pageGoesBack(1)); assertEquals("the page it means", all.size / 4, word()); assertEquals(.25, pageAt().totalProgression, 1e-3); assertTrue(pageAt().dirty)
    }

    @Test fun `asleep to the end, and only the Calibre server knew her page`() = runBlocking {
        h.listening.pageOf = together::pageOf
        h.dao.book(h.key, 1)!!.partialMd5!!.let { md5 -> cwa.progress["dev/$md5"] = JSONObject().put("document", md5).put("progress", "/body/DocFragment[2]").put("percentage", .25).put("device_id", "KO").put("timestamp", 1) }; h.progress.hydrate(h.accounts.current()!!, 1); assertNull(pageAt().locatorJson)
        hear(995.0); assertEquals(ReadStatus.FINISHED, pageAt().status); val back = together.wayBackForPage(1)!!; assertEquals(all.size / 4, JSONObject(back.place!!.locatorJson).getInt("word")); assertEquals(ReadStatus.READING, back.status)
        assertTrue(together.pageGoesBack(1)); assertEquals(all.size / 4, word()); assertEquals(ReadStatus.READING, pageAt().status)
    }

    @Test fun `in the background, whichever side has moved is followed`() = runBlocking {
        read(300); assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(300), h.heard("one").seconds!!, 1.0)
        h.listening.push(h.key, "one"); abs.elsewhere("one", second(1_200)); assertEquals(Arranged.DONE, together.arrange(1)); assertTrue(abs(word() - 1_200) <= 2) // It asks the server first.
        read(1_300); hear(second(1_900)); assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(1_300, word()); assertEquals(Step.BOTH_MOVED, step()) // She's asked when she opens it.
        read(1_890); assertEquals(Arranged.DONE, together.arrange(1)); assertEquals("how far her page goes isn't known here", Step.BOTH_MOVED, step()); assertTrue(together.stopsWithin(1, 1_890..2_000)); assertEquals(Step.NOTHING, step())
        read(400); val open = open(); reading = true; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(1_900), h.heard("one").seconds!!, 1.0); open.close(); reading = false // A book on the screen is its reader's.
        places = Places.ASK; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(1_900), h.heard("one").seconds!!, 1.0); places = Places.TOGETHER
        listens = { throw IOException("offline") }; assertEquals(Arranged.LATER, together.arrange(1)); listens = {}; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(400), h.heard("one").seconds!!, 1.0)
    }

    @Test fun `her reader asks while she reads - the audio goes along, and her phone comes first`() = runBlocking {
        suspend fun shows(word: Int) { read(word); together.pageBegins(1, word, together.pageRevision(1)!!) }
        shows(300); val open = open(); reading = true; assertEquals(Arranged.DONE, together.arrange(1, byReader = true)); assertEquals(second(300), h.heard("one").seconds!!, 1.0); assertEquals(300, word()); assertEquals(Step.NOTHING, step())
        // She turns on while it's looked for. That one doesn't count, and the next one does.
        shows(500); listens = { listens = {}; shows(700) }; together.arrange(1, byReader = true); assertEquals(second(300), h.heard("one").seconds!!, 1.0); assertEquals(Step.AUDIO_FOLLOWS, step()); together.arrange(1, byReader = true); assertEquals(second(700), h.heard("one").seconds!!, 1.0)
        // A word that was looked up for the page before belongs to no other one, and without a word the audio waits.
        val before = together.pageRevision(1)!!; read(900); together.pageBegins(1, 700, before); assertEquals(Arranged.BUSY, together.arrange(1, byReader = true)); assertEquals(second(700), h.heard("one").seconds!!, 1.0); assertEquals(Step.AUDIO_FOLLOWS, step())
        // Her phone went on meanwhile: both have moved, and the page she's reading stays.
        h.listening.push(h.key, "one"); shows(800); abs.elsewhere("one", second(1_500)); assertEquals(Arranged.DONE, together.arrange(1, byReader = true)); assertEquals(800, word()); assertEquals(second(1_500), h.heard("one").seconds!!, 1.0)
        open.close(); reading = false
    }

    /** Page at 300, heard here to 700 without a network, and her phone is at 1,500. */
    private suspend fun elsewhere(finished: Boolean = false): codes.noli.sniffreader.domain.ServerListening {
        read(300); together.audioFollows(1, asked = true); h.listening.push(h.key, "one"); hear(second(700)); abs.elsewhere("one", second(1_500), finished); together.ask(1); return together.look(1)!!.elsewhere!!
    }

    @Test fun `heard here and on her phone, and she stays - nothing is sent until her page is found`() = runBlocking {
        val shown = elsewhere(); var sent: Any? = null; listens = { sent = h.listening.push(h.key, "one") }
        assertEquals(Followed.DONE, together.answer(1, shown, there = false)); assertEquals(codes.noli.sniffreader.data.PushResult.NOTHING_TO_SEND, sent); assertEquals(second(300), h.heard("one").seconds!!, 1.0); assertNull(h.heard("one").conflict); assertEquals(Step.NOTHING, step())
        assertEquals(second(1_500), abs.place("one")!!.seconds, 0.0); listens = {}; h.listening.push(h.key, "one"); assertEquals(second(300), abs.place("one")!!.seconds, 1.0)
    }

    @Test fun `she stays, and her page isn't found - she's asked again the next time`() = runBlocking {
        val shown = elsewhere(); reads = { if (it in 100..600) "zzz" else all[it] }; val a = h.heard("one")
        assertEquals(Followed.NOT_FOUND, together.answer(1, shown, there = false)); assertEquals(a, h.heard("one")); h.listening.push(h.key, "one"); assertEquals(second(1_500), abs.place("one")!!.seconds, 0.0); assertEquals(shown, together.look(1)!!.elsewhere)
        // Her phone has gone on while it's looked for: that's another question.
        reads = { all[it] }; listens = { listens = {}; abs.elsewhere("one", second(1_700)); together.ask(1) }
        assertEquals(Followed.NOT_NOW, together.answer(1, shown, there = false)); assertEquals(second(1_700), together.look(1)!!.elsewhere!!.seconds, 0.0)
    }

    @Test fun `she had finished it on her phone, and marks it here`() = runBlocking {
        val shown = elsewhere(finished = true); read(500); assertEquals(Followed.DONE, together.answer(1, shown, there = true)); assertEquals(ReadStatus.FINISHED, pageAt().status); assertEquals(ReadStatus.FINISHED, h.heard("one").status)
    }

    @Test fun `she had finished it on her phone, and has begun again there before she answers - nothing is marked`() = runBlocking {
        val shown = elsewhere(finished = true); abs.elsewhere("one", 240.0); together.ask(1); val a = h.heard("one"); val p = pageAt()
        assertEquals(Followed.NOT_NOW, together.answer(1, shown, there = true)); assertEquals(a, h.heard("one")); assertEquals(p, pageAt()); assertEquals(240.0, together.look(1)!!.elsewhere!!.seconds, 0.0)
        // The recording is gone from the server, and its question with it. The book stays as it is.
        h.queue.pushes.clear(); h.audio.deleteRecording(h.key, "one"); assertEquals(false, h.listening.markFinished(1, shown)); assertEquals(Followed.NOT_NOW, together.answer(1, shown, there = true)); assertEquals(p, pageAt()); assertTrue(h.queue.pushes.isEmpty())
    }

    @Test fun `she goes to where her phone is, and that page can't be found yet - it follows later`() = runBlocking {
        val shown = elsewhere(); listens = { throw IOException("offline") }; assertEquals(Followed.NO_NETWORK, together.answer(1, shown, there = true)); assertEquals(second(1_500), h.heard("one").seconds!!, 0.0); assertEquals(300, word()); assertEquals(Step.PAGE_FOLLOWS, step())
        listens = {}; assertEquals(Arranged.DONE, together.arrange(1)); assertTrue(abs(word() - 1_500) <= 2); assertEquals(Step.NOTHING, step())
    }

    @Test fun `a page that isn't read aloud is told apart`() = runBlocking {
        assertEquals(Followed.DONE, together.run { read(300); audioFollows(1) }); reads = { if (it in 900..1_700) "zzz" else all[it] }; read(1_300); assertEquals(Arranged.NOT_FOUND, together.arrange(1)); assertEquals(second(300), h.heard("one").seconds!!, 1.0)
    }

    @Test fun `she only switches the device off - the audio goes along, and the page is left to the reader`() = runBlocking {
        read(300); val open = open(); reading = true; assertEquals(Arranged.DONE, together.arrange(1)); assertNull(h.heard("one").seconds); reading = false; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(300), h.heard("one").seconds!!, 1.0)
        hear(second(1_200)); assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(300, word()); assertEquals(Step.PAGE_FOLLOWS, step()); open.close(); assertEquals(Arranged.DONE, together.arrange(1)); assertTrue(abs(word() - 1_200) <= 2)
        // Another book is on the screen, or read aloud. That one comes first.
        read(1_500); reading = true; assertEquals(Arranged.BUSY, together.arrange(1)); reading = false; h.listening.playing = "two"; assertEquals(Arranged.BUSY, together.arrange(1)); h.listening.playing = null; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(1_500), h.heard("one").seconds!!, 1.0)
    }

    @Test fun `she begins to read another book while this one is looked for`() = runBlocking {
        read(1_900); var n = 0; samples = 0; listens = { if (++n == 1) reading = true }; assertEquals(Arranged.BUSY, together.arrange(1)); assertEquals(1, samples); assertNull(h.heard("one").seconds)
        reading = false; listens = {}; assertEquals(Arranged.DONE, together.arrange(1)); assertEquals(second(1_900), h.heard("one").seconds!!, 1.0)
    }

    @Test fun `heard to the end with the page along - the way back is still to her own page`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(1_000)); assertEquals(Followed.DONE, together.voiceTurned(1, 1_000) { word(it) }); hear(second(2_300)); together.voiceTurned(1, 2_300) { word(it) }
        assertEquals(300, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word")); hear(995.0); assertEquals(ReadStatus.FINISHED, pageAt().status)
        // The voice goes off, and another page was just on its way.
        assertEquals(Followed.NOT_NOW, together.voiceTurned(1, 2_390) { word(it) }); assertEquals(Followed.NOT_NOW, together.voiceTurned(1, 2_300, stopped = true) { word(it) }); assertEquals(Followed.NOT_NOW, together.stopped(1, 2_300) { word(it) })
        assertEquals(300, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word")); assertTrue(together.pageGoesBack(1)); assertEquals(300, word()); assertEquals(ReadStatus.READING, pageAt().status)
    }

    @Test fun `she has read on here without a network, and her phone finishes the book - hers stays where she is`() = runBlocking {
        // The audio only followed her page, and nobody knows that yet. So the end on the phone comes from another place.
        read(300); together.audioFollows(1); assertTrue(h.heard("one").onlyFollowed && h.heard("one").dirty); abs.elsewhere("one", 1_000.0, finished = true); h.listening.ask("one")
        assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.READING, pageAt().status); assertEquals(300, word()); assertNull(tie()); assertNull(together.wayBackForPage(1))
    }

    @Test fun `asked about her phone's end - with a tie it's as if she had heard it here`() = runBlocking {
        hear(second(1_000)); together.pageFollows(1); h.listening.push(h.key, "one"); hear(second(1_020)); assertEquals(Followed.DONE, together.pageFollows(1)); abs.elsewhere("one", 1_000.0, finished = true); h.listening.ask("one")
        val shown = h.heard("one").conflict!!; assertTrue(shown.finished); h.listening.answer("one", shown, there = true); assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.FINISHED, pageAt().status)
    }

    @Test fun `going back tells both servers, and not while it plays`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(1_500)); together.pageFollows(1); h.queue.listening.clear(); assertTrue(together.pageGoesBack(1)); assertTrue("one" in h.queue.listening); assertEquals(second(300), h.heard("one").seconds!!, 1.0)
        hear(second(1_600)); together.pageFollows(1); h.listening.playing = "one"
        assertTrue(together.pageGoesBack(1)); assertEquals(300, word()); assertEquals("the voice goes on, only the page goes back", second(1_600), h.heard("one").seconds!!, 1.0); h.listening.playing = null
    }

    @Test fun `the page she had just turned to is the one the end notes`() = runBlocking {
        val open = open(); open.landed(open.target.value!!, page(0)); assertTrue(open.turn()); open.report(page(390)); hear(995.0) // Not saved yet when the end comes.
        assertEquals(ReadStatus.FINISHED, pageAt().status); assertEquals(390, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word")); open.close()
    }

    @Test fun `her phone's place comes, and the page is told`() = runBlocking {
        h.queue.together.clear(); read(300); together.audioFollows(1); h.listening.push(h.key, "one"); abs.elsewhere("one", second(1_200)); h.recordings.sync(); assertEquals(listOf(1L), h.queue.together.toList())
        // The audio had only followed, and what comes from the phone is older than her page: both have moved.
        together.pageFollows(1); read(1_500); together.audioFollows(1); h.listening.push(h.key, "one"); abs.elsewhere("one", second(1_250)); h.recordings.sync(); assertEquals(Step.BOTH_MOVED, step()); assertNotNull(together.wayBackForPage(1))
    }

    @Test fun `finished on her phone - the book too, unless she has read on`() = runBlocking {
        read(300); together.audioFollows(1); h.listening.push(h.key, "one"); abs.elsewhere("one", 1000.0, finished = true); h.recordings.sync()
        assertEquals(ReadStatus.FINISHED, pageAt().status); assertEquals(300, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word"))
        assertTrue(together.pageGoesBack(1)); assertEquals(ReadStatus.READING, pageAt().status); assertEquals(300, word()); assertEquals(ReadStatus.READING, h.heard("one").status) // She had fallen asleep.
        h.listening.push(h.key, "one"); assertFalse(abs.place("one")!!.finished)
        read(700); abs.elsewhere("one", 1000.0, finished = true); h.recordings.sync(); assertEquals(ReadStatus.READING, pageAt().status); assertEquals(700, word())
    }

    @Test fun `heard to the end here, and read to the end`() = runBlocking {
        read(300); together.audioFollows(1); hear(second(500)); val r = h.begin("one"); assertNotNull(h.listening.heard("one", 995.0, r)); assertEquals(ReadStatus.FINISHED, pageAt().status)
        assertEquals(300, JSONObject(together.wayBackForPage(1)!!.place!!.locatorJson).getInt("word")); assertTrue(together.pageGoesBack(1)); assertEquals(300, word())
        together.readToTheEnd(1); assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(Step.NOTHING, step())
    }
}
