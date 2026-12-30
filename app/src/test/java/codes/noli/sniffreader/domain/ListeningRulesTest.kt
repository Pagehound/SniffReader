package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Server listening positions. */
class ListeningRulesTest {
    private val length = 1000.0
    private fun at(seconds: Double, dirty: Boolean = true, server: ServerListening? = null) =
        ListeningState(seconds, ReadStatus.READING, dirty = dirty, localRevision = 7, hydrated = true, lastServer = server)
    private fun server(seconds: Double, finished: Boolean = false, at: Long? = 5) = ServerListening(seconds, finished, at)

    @Test fun `row 1, a mark is sent whatever the server has`() {
        val r = ListeningRules.applyGet(ListeningRules.finish(at(100.0), length, 9, explicit = true), server(400.0))
        assertEquals(1, r.row); assertTrue(r.push); assertNull(r.state.conflict); assertEquals(server(400.0), r.state.lastServer)
    }

    @Test fun `row 1, a mark and then listening on sends the place`() {
        val s = ListeningRules.heard(ListeningRules.markUnread(at(500.0)), 20.0, length, 9)
        val r = ListeningRules.applyGet(s, server(500.0))
        assertEquals(1, r.row)
        assertEquals(listOf(ListeningPatch(20.0, null)), ListeningRules.patches(r.state, r.state.lastServer, 1))
    }

    @Test fun `row 2, no record keeps ours`() {
        val r = ListeningRules.applyGet(at(100.0, server = server(50.0)), null)
        assertEquals(2, r.row); assertTrue(r.push); assertEquals(100.0, r.state.seconds!!, 0.0); assertNull(r.state.lastServer)
        assertFalse(ListeningRules.applyGet(ListeningState(), null).push)
    }

    @Test fun `row 3, without a place of ours the server's is taken`() {
        val r = ListeningRules.applyGet(ListeningState(), server(300.0))
        assertEquals(3, r.row); assertFalse(r.push); assertEquals(300.0, r.state.seconds!!, 0.0); assertEquals(ReadStatus.READING, r.state.status); assertEquals(1, r.state.localRevision)
        val none = ListeningRules.applyGet(ListeningState(), server(0.0))
        assertEquals(ReadStatus.NOT_STARTED, none.state.status); assertEquals(0, none.state.localRevision)
    }

    @Test fun `row 4, the same as before sends what's new here`() {
        assertEquals(4, ListeningRules.applyGet(at(200.0, server = server(100.0)), server(100.9)).row)
        assertTrue(ListeningRules.applyGet(at(200.0, server = server(100.0)), server(100.9)).push)
        assertFalse(ListeningRules.applyGet(at(100.0, dirty = false, server = server(100.0)), server(100.0, at = 99)).push)
    }

    @Test fun `row 5, nothing unsent here takes the other device's place`() {
        val r = ListeningRules.applyGet(at(100.0, dirty = false, server = server(100.0)), server(400.0))
        assertEquals(5, r.row); assertEquals(400.0, r.state.seconds!!, 0.0); assertEquals(8, r.state.localRevision); assertFalse(r.state.dirty)
    }

    @Test fun `row 5, a place that only followed gives way`() {
        val s = at(100.0, server = server(50.0)).copy(onlyFollowed = true)
        val r = ListeningRules.applyGet(s, server(400.0))
        assertEquals(5, r.row); assertFalse(r.state.onlyFollowed)
    }

    @Test fun `row 6, both have moved, so she's asked`() {
        val r = ListeningRules.applyGet(at(100.0, server = server(50.0)), server(400.0))
        assertEquals(6, r.row); assertFalse(r.push); assertEquals(server(400.0), r.state.conflict); assertEquals(100.0, r.state.seconds!!, 0.0)
        val there = ListeningRules.goThere(r.state, server(400.0))
        assertEquals(400.0, there.seconds!!, 0.0); assertFalse(there.dirty); assertNull(there.conflict); assertTrue(there.localRevision > r.state.localRevision)
        val here = ListeningRules.stayHere(r.state, server(400.0))
        assertEquals(100.0, here.seconds!!, 0.0); assertTrue(here.dirty); assertNull(here.conflict); assertEquals(server(400.0), here.lastServer)
        assertEquals(4, ListeningRules.applyGet(here, server(400.0)).row)
    }

    @Test fun `while the voice is on no place is just taken`() {
        val r = ListeningRules.applyGet(at(100.0, dirty = false, server = server(50.0)), server(400.0), playing = true)
        assertEquals(6, r.row); assertEquals(100.0, r.state.seconds!!, 0.0)
    }

    @Test fun `finished is the same whatever the time`() {
        val done = at(length, dirty = false).copy(status = ReadStatus.FINISHED, lastServer = server(700.0, true))
        assertEquals(4, ListeningRules.applyGet(done, server(1000.0, true)).row)
        assertEquals(5, ListeningRules.applyGet(done, server(700.0)).row)
    }

    @Test fun `a lost answer is recognised as ours`() {
        val s = at(200.0, server = server(100.0)).copy(sending = SentListening(200.0, false, 7))
        val r = ListeningRules.applyGet(s, server(200.0))
        assertEquals(4, r.row); assertFalse(r.push); assertFalse(r.state.dirty); assertNull(r.state.sending)
        // She has gone on since: only that is left to send.
        val on = ListeningRules.applyGet(ListeningRules.heard(s, 210.0, length, 9), server(200.0))
        assertEquals(4, on.row); assertTrue(on.push)
        // The same for a finish, and for a mark.
        val finished = ListeningRules.finish(at(990.0), length, 9, explicit = true).copy(sending = SentListening(100.0, true, 8))
        val after = ListeningRules.applyGet(finished, server(100.0, true))
        assertFalse(after.push); assertFalse(after.state.markPending)
    }

    @Test fun `the last ten seconds are the end, and a pause in them changes nothing`() {
        val s = ListeningRules.heard(at(900.0), 990.5, length, 9)
        assertEquals(ReadStatus.FINISHED, s.status); assertEquals(9L, s.finishedAt)
        assertEquals(s, ListeningRules.heard(s, 995.0, length, 10))
        assertEquals(ReadStatus.READING, ListeningRules.heard(at(900.0), 989.999, length, 9).status)
        assertEquals(ReadStatus.FINISHED, ListeningRules.heard(at(900.0), 990.0, length, 9).status)
    }

    @Test fun `heard again it stays a book she has finished, until it's marked unread`() {
        val again = ListeningRules.heard(ListeningRules.finish(at(990.0), length, 9, explicit = false), 5.0, length, 10)
        assertEquals(ReadStatus.READING, again.status); assertTrue(again.isDone)
        assertTrue(ListeningRules.heard(again, 15.0, length, 11).isDone)
        assertFalse(ListeningRules.markUnread(again).isDone)
        // Started again on the phone, and set back there to the start.
        assertTrue(ListeningRules.take(again.copy(status = ReadStatus.FINISHED, wasFinished = false), server(30.0)).isDone)
        assertFalse(ListeningRules.take(again, server(0.0)).isDone)
    }

    @Test fun `what's sent, by what the server has`() {
        val done = ListeningRules.finish(at(900.0), length, 9, explicit = false)
        assertEquals(listOf(ListeningPatch(null, true)), ListeningRules.patches(done, server(900.0), 1))
        assertEquals(emptyList<ListeningPatch>(), ListeningRules.patches(done, server(900.0, true), 1))
        val unread = ListeningRules.markUnread(done)
        assertEquals(listOf(ListeningPatch(null, false)), ListeningRules.patches(unread, server(900.0, true), 1))
        assertEquals(listOf(ListeningPatch(0.0, null)), ListeningRules.patches(unread, server(900.0), 1))
        assertEquals(emptyList<ListeningPatch>(), ListeningRules.patches(unread, null, 1))
        assertEquals(emptyList<ListeningPatch>(), ListeningRules.patches(unread, server(0.0), 1))
        // Taking a finish back at the very same second: the server would ignore that.
        assertEquals(listOf(ListeningPatch(300.01, null)), ListeningRules.patches(at(300.0), server(300.0, true), 1))
        assertEquals(listOf(ListeningPatch(300.0, null)), ListeningRules.patches(at(300.0), server(299.0, true), 1))
    }

    @Test fun `a place that only followed is sent with an old time`() {
        val s = at(300.0).copy(onlyFollowed = true)
        assertEquals(listOf(ListeningPatch(300.0, null, 6)), ListeningRules.patches(s, server(200.0, at = 5), 500))
        assertEquals(listOf(ListeningPatch(300.0, null), ListeningPatch(300.0, null, 500)), ListeningRules.patches(s, null, 500))
        assertEquals(listOf(ListeningPatch(300.0, null), ListeningPatch(300.0, null, 1)), ListeningRules.patches(s, null, 0))
        // Only the second one is missing.
        val r = ListeningRules.applyGet(s.copy(dirty = false, backdate = true, lastServer = server(300.0, at = 9000)), server(300.0, at = 9000), addedAt = 500)
        assertTrue(r.push); assertEquals(listOf(ListeningPatch(300.0, null, 500)), ListeningRules.patches(r.state, r.state.lastServer, 500))
        assertFalse(ListeningRules.applyGet(r.state, server(300.0, at = 500), addedAt = 500).push)
    }

    @Test fun `started by her, a place that only followed is hers`() {
        val s = ListeningRules.started(at(300.0).copy(onlyFollowed = true, backdate = true), 300.0, 7)
        assertFalse(s.onlyFollowed); assertFalse(s.backdate); assertEquals(300.0, s.startedAt!!, 0.0); assertEquals(at(300.0).localRevision, s.localRevision)
        assertEquals(6, ListeningRules.applyGet(s.copy(dirty = true), server(900.0)).row)
        // The same when she goes to the very second it had followed to.
        ListeningRules.heard(at(300.0).copy(onlyFollowed = true, backdate = true), 300.0, 1000.0, 7).let { assertFalse(it.onlyFollowed); assertFalse(it.backdate) }
        // Nothing known here, and it plays: a place that comes now waits. One at the start doesn't matter.
        assertEquals(6, ListeningRules.applyGet(ListeningState(), server(900.0), playing = true).row); ListeningRules.applyGet(ListeningState(), server(.5), playing = true).let { assertEquals(3, it.row); assertEquals(0, it.state.localRevision); assertEquals(null, it.state.seconds); assertEquals(server(.5), it.state.lastServer) };  assertEquals(3, ListeningRules.applyGet(ListeningState(), server(900.0)).row)
        assertEquals(0.0, ListeningRules.begin(at(1000.0).copy(status = ReadStatus.FINISHED), 1000.0), 0.0)
        assertEquals(0.0, ListeningRules.begin(at(5000.0), 1000.0), 0.0)
        assertEquals(0.0, ListeningRules.begin(ListeningState(), 0.0), 0.0)
    }

    @Test fun manualCompletionRetainsExactSecondsAndNaturalEndReplaysAfterUnfinish() {
        val marked = at(713.625).copy(status = ReadStatus.FINISHED)
        assertEquals(713.625, ListeningRules.begin(marked, length), 0.0)
        assertEquals(marked, ListeningRules.heard(marked, 713.625, length, 9))
        assertEquals(length, ListeningRules.heard(marked, 997.0, length, 9).seconds!!, 0.0)
        assertEquals(0.0, ListeningRules.begin(at(990.1), length), 0.0)
        assertEquals(0.0, ListeningRules.begin(at(990.0), length), 0.0)
        assertEquals(989.999, ListeningRules.begin(at(989.999), length), 0.0)
        assertEquals(0.0, ListeningRules.begin(at(1000.0), length), 0.0)
    }

    @Test fun shortRecordingEndsAtItsDurationAndNeverEarlier() {
        for (duration in listOf(5.0, 10.0, 12.5, 15.0)) {
            assertFalse(ListeningRules.isEnd(duration - .001, duration))
            assertTrue(ListeningRules.isEnd(duration, duration))
            assertEquals(duration - .001, ListeningRules.begin(at(duration - .001), duration), 0.0)
            assertEquals(0.0, ListeningRules.begin(at(duration), duration), 0.0)
            assertFalse(ListeningRules.isEnd(ListeningRules.lastJump(duration), duration))
        }
        assertTrue(ListeningRules.isEnd(5.125, 15.125))
    }

    @Test fun `chapters and times in words`() {
        val c = listOf(AudioChapter(0.0, "Opening"), AudioChapter(100.0, "002"), AudioChapter(400.0, "Book Two"))
        assertEquals(1, AudioRules.chapterAt(c, 100.0)); assertEquals("Chapter 2", AudioRules.name(c, 1)); assertEquals("Book Two", AudioRules.name(c, 2))
        assertEquals(300.0, AudioRules.left(c, 100.0, 1000.0), 0.0); assertEquals(600.0, AudioRules.left(c, 400.0, 1000.0), 0.0); assertEquals(900.0, AudioRules.left(emptyList(), 100.0, 1000.0), 0.0)
        assertEquals(100.0, AudioRules.beside(c, 200.0, -1)!!, 0.0); assertEquals(0.0, AudioRules.beside(c, 103.0, -1)!!, 0.0); assertEquals(400.0, AudioRules.beside(c, 200.0, 1)!!, 0.0); assertNull(AudioRules.beside(c, 500.0, 1))
        assertEquals("13 h 32 min", AudioRules.duration(48720.0)); assertEquals("1 min", AudioRules.duration(5.0)); assertEquals("2 h", AudioRules.duration(7200.0))
        assertEquals("737 MB", AudioRules.size(737_000_000)); assertEquals("2.9 GB", AudioRules.size(2_900_000_000))
        assertEquals(c, AudioText.chapters(AudioText.chapters(c)))
        val files = AudioText.files("11\t600.5\t70\n12\t399.5\t30"); assertEquals(600.5, files[1].start, 0.0); assertEquals("11\t600.5\t70\n12\t399.5\t30", AudioText.files(files))
    }
}
