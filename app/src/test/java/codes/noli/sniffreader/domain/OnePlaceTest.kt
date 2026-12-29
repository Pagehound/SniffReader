package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synchronizing reading and listening. */
class OnePlaceTest {
    private fun page(progress: Double, revision: Long, status: ReadStatus = ReadStatus.READING) = ProgressState("""{"at":$progress}""", 3, progress, status, localRevision = revision, hydrated = true)
    private fun audio(seconds: Double, revision: Long, status: ReadStatus = ReadStatus.READING) = ListeningState(seconds, status, localRevision = revision, hydrated = true)
    private val unread = ProgressState(hydrated = true); private val unheard = ListeningState(hydrated = true)
    private val tie = Tie(5, 7, 1_200, 400.0)
    private fun step(p: ProgressState, a: ListeningState, t: Tie? = tie, places: Places = Places.TOGETHER, proven: Boolean = true, server: Boolean = true) = OnePlace.step(places, proven, t, p, a, server)

    @Test fun `the table`() {
        assertEquals(Step.NOTHING, step(page(.3, 5), audio(400.0, 7)))
        assertEquals(Step.PAGE_FOLLOWS, step(page(.3, 5), audio(900.0, 8)))
        assertEquals(Step.AUDIO_FOLLOWS, step(page(.4, 6), audio(400.0, 7)))
        assertEquals(Step.BOTH_MOVED, step(page(.4, 6), audio(900.0, 8)))
        assertEquals(Step.PAGE_FOLLOWS, step(page(.3, 5), audio(900.0, 8), places = Places.ASK)) // The same. Whoever calls asks first.
    }

    @Test fun `Play and Pause, and then she reads on - nobody has to be asked`() {
        fun played(from: Double?, at: Double) = step(page(.4, 6), audio(at, 8).copy(startedAt = from))
        assertEquals(Step.AUDIO_FOLLOWS, played(from = 400.0, at = 403.0)); assertEquals(Step.AUDIO_FOLLOWS, played(from = 403.0, at = 406.0)) // Twice.
        assertEquals("the shortest skip there is", Step.BOTH_MOVED, played(from = 400.0, at = 410.0)); assertEquals(Step.PAGE_FOLLOWS, step(page(.3, 5), audio(403.0, 8).copy(startedAt = 400.0)))
        // Her phone went back a little, or she skipped, or it had begun elsewhere.
        assertEquals(Step.BOTH_MOVED, played(from = 400.0, at = 390.0)); assertEquals(Step.BOTH_MOVED, played(from = null, at = 403.0)); assertEquals(Step.BOTH_MOVED, played(from = 200.0, at = 403.0))
    }

    @Test fun `without a tie, what was never begun hasn't moved`() {
        assertEquals(Step.NOTHING, step(unread, unheard, null)); assertEquals(Step.AUDIO_FOLLOWS, step(page(.4, 6), unheard, null))
        assertEquals(Step.PAGE_FOLLOWS, step(unread, audio(900.0, 1), null)); assertEquals(Step.BOTH_MOVED, step(page(.4, 6), audio(900.0, 1), null))
        assertEquals(Step.AUDIO_FOLLOWS, step(page(.4, 6), audio(0.0, 1, ReadStatus.NOT_STARTED), null)) // Marked unread on the phone.
        // A page only the server knows is one too.
        assertEquals(Step.BOTH_MOVED, step(ProgressState(status = ReadStatus.READING, totalProgression = .3, baseline = ServerRecord("x", .3, 1, "y"), hydrated = true), audio(9.0, 1), null))
    }

    @Test fun `nothing follows apart, unproven, unasked or finished`() {
        val p = page(.4, 6); val a = audio(900.0, 7)
        assertEquals(Step.AUDIO_FOLLOWS, step(p, a))
        assertEquals(Step.NOTHING, step(p, a, places = Places.APART)); assertEquals(Step.NOTHING, step(p, a, proven = false))
        assertEquals(Step.NOTHING, step(p.copy(hydrated = false), a)); assertEquals(Step.AUDIO_FOLLOWS, step(p.copy(hydrated = false), a, server = false)) // A folder has nobody to ask.
        assertEquals(Step.NOTHING, step(p, a.copy(hydrated = false)))
        assertEquals(Step.NOTHING, step(p.copy(conflict = ServerRecord("x", .3, 1, "y")), a)); assertEquals(Step.NOTHING, step(p, a.copy(conflict = ServerListening(1.0, false))))
        assertEquals(Step.NOTHING, step(p.copy(status = ReadStatus.FINISHED), a)); assertEquals(Step.NOTHING, step(p, a.copy(status = ReadStatus.FINISHED)))
    }

    @Test fun `following never finishes, and doesn't count as hers`() {
        val a = OnePlace.follow(audio(400.0, 7), 998.0, 1000.0, asked = false)
        assertEquals(985.0, a.seconds!!, 0.0); assertEquals(ReadStatus.READING, a.status); assertTrue(a.onlyFollowed); assertTrue(a.dirty); assertEquals(8, a.localRevision)
        assertFalse(ListeningRules.isEnd(a.seconds!!, 1000.0)); assertEquals(0.0, OnePlace.follow(unheard, 5.0, 8.0, false).seconds!!, 0.0)
        assertEquals(a, OnePlace.follow(a, 985.0, 1000.0, false)) // There already.
        assertFalse(OnePlace.follow(audio(400.0, 7), 500.0, 1000.0, asked = true).onlyFollowed)
        // Heard here, and not sent yet: that's hers.
        assertFalse(OnePlace.follow(audio(400.0, 7).copy(dirty = true), 500.0, 1000.0, false).onlyFollowed)
        assertTrue(OnePlace.follow(audio(400.0, 7).copy(dirty = true, onlyFollowed = true), 500.0, 1000.0, false).onlyFollowed)
        // Heard again after the end: it stays a book she has finished once.
        assertTrue(OnePlace.follow(audio(400.0, 7).copy(wasFinished = true), 500.0, 1000.0, false).wasFinished)
        val p = OnePlace.follow(page(.3, 5), Place("""{"at":0.5}""", 9, .5)); assertEquals(.5, p.totalProgression, 0.0); assertEquals(6, p.localRevision); assertEquals(ReadStatus.READING, p.status)
        assertEquals(ReadStatus.FINISHED, OnePlace.follow(page(1.0, 5, ReadStatus.FINISHED), Place("x", 9, .5)).status) // Hearing a finished book again.
    }

    @Test fun `a note is made the first time, and stays while a side only follows`() {
        val hers = page(.3, 5)
        // She read to 30%, the audio followed. Then she listens on.
        val first = OnePlace.note(null, tie.copy(led = Side.PAGE), hers)!!
        assertEquals(.3, first.progress, 0.0); assertEquals(hers.locatorJson, first.place!!.locatorJson); assertEquals(400.0, first.second!!, 0.0); assertTrue(first.tied)
        // The page follows, and again: the note is still the page she had turned to herself.
        val later = tie.copy(page = 6, audio = 9, second = 900.0, led = Side.AUDIO)
        assertEquals(first, OnePlace.note(first, later, page(.5, 6)))
        // She turns a page herself. The next time that's the one.
        val again = OnePlace.note(first, later, page(.55, 7))!!; assertEquals(.55, again.progress, 0.0); assertNull(again.second); assertFalse(again.tied)
        assertNull(OnePlace.note(null, null, unread)) // Nothing to go back to.
        assertEquals(12.0, OnePlace.note(null, null, hers, heardAt = 12.0)!!.second!!, 0.0)
        // Only the server's copy of it.
        val copy = ServerRecord("/body/DocFragment[4]", .3, 1, "y")
        OnePlace.note(null, null, ProgressState(status = ReadStatus.READING, totalProgression = .3, baseline = copy, hydrated = true))!!.let { assertNull(it.place); assertEquals(copy, it.server) }

        val heard = OnePlace.note(null, tie.copy(led = Side.AUDIO), audio(400.0, 7), page = Place("p", 1, .3))!!
        assertEquals(400.0, heard.seconds!!, 0.0); assertEquals("p", heard.page!!.locatorJson); assertTrue(heard.tied)
        assertEquals(heard, OnePlace.note(heard, tie.copy(led = Side.PAGE), audio(500.0, 7)))
    }

    @Test fun `going back is a move of hers, and takes a finish back`() {
        val asleep = page(1.0, 9, ReadStatus.FINISHED).copy(finishedAt = 5)
        val note = PageNote(Place("mine", 4, .3), null, ReadStatus.READING, .3, second = 400.0, tied = true)
        assertTrue(OnePlace.differs(note, asleep))
        val back = OnePlace.goBack(asleep, note)
        assertEquals("mine", back.locatorJson); assertEquals(ReadStatus.READING, back.status); assertNull(back.finishedAt); assertTrue(back.dirty); assertTrue(back.markPending); assertEquals(10, back.localRevision)
        assertFalse(OnePlace.differs(note, back)); assertFalse(OnePlace.goBack(page(.5, 2), note).markPending)
        val audio = OnePlace.goBack(audio(1000.0, 3, ReadStatus.FINISHED).copy(onlyFollowed = true), AudioNote(400.0, ReadStatus.READING))
        assertEquals(400.0, audio.seconds!!, 0.0); assertTrue(audio.markPending); assertFalse(audio.onlyFollowed)
        assertTrue(OnePlace.differs(AudioNote(400.0, ReadStatus.READING), audio(500.0, 1))); assertFalse(OnePlace.differs(AudioNote(400.0, ReadStatus.READING), audio(410.0, 1)))
    }

    @Test fun `her phone's place after one that had only followed`() {
        val sent = audio(500.0, 8).copy(onlyFollowed = true)
        assertTrue("she has listened on from there", OnePlace.keepsTie(sent, audio(700.0, 9))); assertTrue(OnePlace.keepsTie(sent, audio(1000.0, 9, ReadStatus.FINISHED)))
        assertFalse("it's older than the page", OnePlace.keepsTie(sent, audio(300.0, 9)))
        assertFalse("it never knew of the page", OnePlace.keepsTie(sent.copy(dirty = true), audio(700.0, 9)))
        assertTrue(OnePlace.keepsTie(audio(500.0, 8), audio(300.0, 9)))
    }

    @Test fun `notes are kept as text`() {
        val json = kotlinx.serialization.json.Json { encodeDefaults = false }
        val n = PageNote(Place("""{"a":"\"x"}""", 4, .3), ServerRecord("p", .3, null, null), ReadStatus.READING, .3, 5, 400.0, 1_200, true)
        assertEquals(n, json.decodeFromString<PageNote>(json.encodeToString(PageNote.serializer(), n)))
        assertNotNull(json.decodeFromString<AudioNote>("""{"seconds":4.0,"status":"READING"}"""))
    }
}
