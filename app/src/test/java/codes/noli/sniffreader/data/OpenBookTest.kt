package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Saving a position while a book is open. */
class OpenBookTest : OpenBookTesting() {
    // ---- opening and landing ----

    @Test fun `a new book opens at the start, and opening alone saves nothing`() = runBlocking {
        ready(); val b = open()
        assertEquals(OpenAt.Beginning, b.target.value!!.at)
        b.report(page(1)); b.land(1); b.report(page(1)); b.stop()
        assertNull(state().locatorJson); assertFalse(state().dirty); assertEquals(ReadStatus.NOT_STARTED, state().status)
        assertTrue(h.queue.pushes.isEmpty())
    }

    @Test fun `it opens where the server left off, and a tap before the page lands is ignored`() = runBlocking {
        ready(); other(0.61); val b = open()
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0)
        assertFalse(b.turn()); b.report(page(1)); b.stop() // The chapter's start, shown for a moment.
        assertNull(state().locatorJson); assertFalse(state().dirty)
        b.land(6); assertTrue(b.turnTo(7)); b.stop()
        assertEquals(0.7, state().totalProgression, 0.0); assertTrue(state().dirty)
    }

    @Test fun `adopting 61 percent then turning one page pushes about 61, never 0`() = runBlocking {
        ready(); other(0.61); val b = open(); b.land(6)
        b.turn(); b.report(Place("{}", 6, 0.615)); b.stop()
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(0.615, sent().getDouble("percentage"), 0.0); assertEquals("/body/DocFragment[6]", sent().getString("progress"))
    }

    @Test fun `her own place wins on opening, and offline too`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.close()
        cwa.override = { FakeCwa.noConnection() }
        assertEquals("""{"page":4}""", (open().target.value!!.at as OpenAt.Local).locatorJson)
    }

    @Test fun `landing on an older target doesn't open the gate`() = runBlocking {
        readyUnhydrated(); other(0.61)
        val slow = SlowServer(); val b = open(wait = 50); slow.await()
        val first = b.target.value!!
        slow.release(); b.waitFor(first.id + 1)
        b.landed(first, page(1)) // Readium's report for the old page comes in late.
        assertFalse(b.turn())
        b.land(6); assertTrue(b.turn())
    }

    // ---- a slow server ----

    @Test fun `a late answer moves the reader if she hasn't turned a page`() = runBlocking {
        readyUnhydrated(); other(0.61)
        val slow = SlowServer(); val b = open(wait = 50); slow.await()
        assertEquals(OpenAt.Beginning, b.target.value!!.at); b.land(1)
        slow.release()
        assertEquals(0.61, (b.waitFor(2).at as OpenAt.Server).record.percentage, 0.0)
        assertFalse(b.turn()); assertNull(b.question.value)
        b.stop(); assertFalse(state().dirty)
    }

    @Test fun `a late answer after her first turn asks instead of moving her`() = runBlocking {
        readyUnhydrated(); other(0.61)
        val slow = SlowServer(); val b = open(wait = 50); slow.await(); b.land(1)
        assertTrue(b.turnTo(2)); slow.release()
        val asked = withTimeout(5000) { b.question.first { it != null }!! }
        assertEquals(0.61, asked.percentage, 0.0); assertEquals(1, b.target.value!!.id)
        assertEquals(0.2, state().totalProgression, 0.0)
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1)); assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `an answer between her tap and Readium's report never moves her`() = runBlocking {
        readyUnhydrated(); other(0.61)
        val slow = SlowServer(); val b = open(wait = 50); slow.await(); b.land(1)
        assertTrue(b.turn()); slow.release() // Tapped, but no report yet.
        withTimeout(5000) { b.question.first { it != null } }
        assertEquals(1, b.target.value!!.id); assertEquals("""{"page":1}""", state().locatorJson)
        b.report(page(2)); b.stop()
        assertEquals("""{"page":2}""", state().locatorJson)
    }

    @Test fun `the same, never reported, and she says No - the page on screen is kept and pushed`() = runBlocking {
        readyUnhydrated(); other(0.61)
        val slow = SlowServer(); val b = open(wait = 50); slow.await(); b.land(1); b.turn(); slow.release()
        val asked = withTimeout(5000) { b.question.first { it != null }!! }
        b.answer(asked, yes = false); assertNull(b.question.value)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(0.1, sent().getDouble("percentage"), 0.0); assertEquals("""{"page":1}""", state().locatorJson)
    }

    @Test fun `a sync that hydrates the open book moves the reader, and nothing is overwritten`() = runBlocking {
        readyUnhydrated()
        cwa.override = { if (it.target.startsWith(dev)) FakeCwa.noConnection() else null }
        val b = open(); b.land(1); other(0.61); cwa.override = { null }
        h.library.sync()
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0); assertEquals(2, b.target.value!!.id)
        b.land(6); b.turnTo(7); b.stop(); h.progress.push(h.key, 1)
        assertEquals(0.7, sent().getDouble("percentage"), 0.0)
    }

    @Test fun `the server goes A, B, A before her first turn - she ends at A`() = runBlocking {
        ready(); other(0.30); val b = open(); val account = h.accounts.current()!!
        h.progress.hydrate(account, 1); assertEquals(1, b.target.value!!.id) // Same place: no move.
        other(0.61); h.progress.hydrate(account, 1); assertEquals(2, b.target.value!!.id)
        other(0.30); h.progress.hydrate(account, 1)
        assertEquals(3, b.target.value!!.id); assertEquals(0.30, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0)
    }

    @Test fun `a 0 percent record doesn't make a new book jump`() = runBlocking {
        readyUnhydrated(); val b = open(); b.land(1); other(0.0, "/body/DocFragment[1]")
        h.progress.hydrate(h.accounts.current()!!, 1)
        assertEquals(1, b.target.value!!.id); assertTrue(b.turn())
    }

    // ---- the question ----

    @Test fun `yes goes to the other device's place, even if the app dies before it lands`() = runBlocking {
        val b = conflicted(); b.land(4)
        b.answer(b.question.value!!, yes = true)
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0); assertFalse(b.turn())
        assertNull(state().locatorJson); assertFalse(state().dirty); assertNull(state().conflictServer)
        // The app dies here. Offline, so only the database can say where she was.
        cwa.override = { FakeCwa.noConnection() }
        assertEquals(0.61, (open().target.value!!.at as OpenAt.Server).record.percentage, 0.0)
    }

    @Test fun `a turn still waiting for its report when she says yes saves nothing`() = runBlocking {
        val b = conflicted(); b.land(4); b.turn()
        b.answer(b.question.value!!, yes = true)
        b.report(page(5)); delay(700); b.stop()
        assertNull(state().locatorJson); assertFalse(state().dirty)
        // Nor does it make the page she lands on look like a turn of hers.
        b.land(6); b.report(page(6)); b.stop()
        assertNull(state().locatorJson); assertFalse(state().dirty)
    }

    @Test fun `no keeps her place, sends it, and doesn't ask again`() = runBlocking {
        val b = conflicted(); b.land(4)
        b.answer(b.question.value!!, yes = false)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1)); assertEquals(0.4, sent().getDouble("percentage"), 0.0)
        b.close(); assertNull(open().question.value)
    }

    @Test fun `yes to a 0 percent record starts the book over`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.close(); h.progress.push(h.key, 1)
        other(0.0, "/body/DocFragment[1]"); val again = open()
        again.answer(again.question.value!!, yes = true)
        assertEquals(ReadStatus.NOT_STARTED, state().status); assertEquals(OpenAt.Beginning, again.target.value!!.at)
    }

    @Test fun `another device finished it and she says no - her status and percentage stay hers`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.close(); h.progress.push(h.key, 1)
        other(1.0); cwa.finished += 1L; h.library.sync()
        val again = open(); again.land(4); again.answer(again.question.value!!, yes = false)
        assertEquals(ReadStatus.READING, state().status); h.progress.push(h.key, 1)
        assertEquals(0.4, sent().getDouble("percentage"), 0.0)
    }

    @Test fun `a conflict found while she reads waits for the next opening`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.stop(); h.progress.push(h.key, 1)
        other(0.61); b.turnTo(5); b.stop()
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1))
        assertNull(b.question.value); assertNotNull(state().conflictServer)
        b.close(); assertEquals(0.61, open().question.value!!.percentage, 0.0)
        assertEquals(0.61, sent().getDouble("percentage"), 0.0)
    }

    @Test fun `reinstall - a page turned before the first answer, then her old record arrives`() = runBlocking {
        readyUnhydrated(); other(0.61, "/body/DocFragment[6]", device = "sniff-before-reinstall")
        val slow = SlowServer(); val b = open(wait = 50); slow.await(); b.land(1); b.turnTo(2); slow.release()
        assertEquals(0.61, withTimeout(5000) { b.question.first { it != null }!! }.percentage, 0.0)
        h.progress.push(h.key, 1); assertEquals(0, cwa.count("PUT"))
    }

    // ---- saving and sending ----

    @Test fun `a page is saved half a second after the turn, and only the last one of a quick run`() = runBlocking {
        ready(); val b = open(); b.land(1)
        for (n in 2..6) { b.turnTo(n); delay(50) }
        val revision = state().localRevision
        delay(900)
        assertEquals("""{"page":6}""", state().locatorJson); assertEquals(revision + 1, state().localRevision)
        assertEquals(ReadStatus.READING, state().status)
    }

    @Test fun `a page turned during a push is sent next`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.stop()
        val asked = CountDownLatch(1); val release = CountDownLatch(1)
        cwa.override = { if (it.method == "PUT") { asked.countDown(); release.await(5, TimeUnit.SECONDS) }; null }
        val push = async(Dispatchers.IO) { h.progress.push(h.key, 1) }
        assertTrue(asked.await(5, TimeUnit.SECONDS)); b.turnTo(5); b.stop(); release.countDown()
        assertEquals(PushResult.SENT, push.await()); assertTrue(state().dirty)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1)); assertEquals(0.5, sent().getDouble("percentage"), 0.0); assertFalse(state().dirty)
    }

    @Test fun `a first read offline is kept and sent once the server has nothing`() = runBlocking {
        readyUnhydrated(); cwa.override = { FakeCwa.noConnection() }
        val b = open(); b.land(1); b.turnTo(3); b.close()
        assertEquals(PushResult.RETRY, h.progress.push(h.key, 1)); assertFalse(state().hydrated)
        cwa.override = { null }
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1)); assertEquals(0.3, sent().getDouble("percentage"), 0.0)
    }

    @Test fun `the Finished screen sends 100 percent, and turning pages afterwards doesn't undo it`() = runBlocking {
        ready(); val b = open(); b.land(9); b.finish(now = 77)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(1.0, sent().getDouble("percentage"), 0.0); assertEquals("/body/DocFragment[3]", sent().getString("progress"))
        b.turnTo(8); b.close(); h.progress.push(h.key, 1)
        assertEquals(ReadStatus.FINISHED, state().status); assertEquals(1.0, sent().getDouble("percentage"), 0.0); assertEquals(77L, state().finishedAt)
    }

    @Test fun `marks on a book she never opened, with and without a server record`() = runBlocking {
        ready(); h.progress.markFinished(1, now = 5); h.progress.push(h.key, 1)
        assertEquals(1.0, sent().getDouble("percentage"), 0.0)
        other(0.61); h.progress.markUnread(1); h.progress.push(h.key, 1)
        assertEquals(0.0, sent().getDouble("percentage"), 0.0); assertEquals("/body/DocFragment[1]", sent().getString("progress"))
        assertNull(state().finishedAt); assertEquals(OpenAt.Beginning, open().target.value!!.at)
    }

    @Test fun `reopening the same book saves what the first screen still held`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4)
        assertEquals("""{"page":4}""", (open().target.value!!.at as OpenAt.Local).locatorJson)
    }

    @Test fun `unsent progress is queued again by the next sync, but not while a question is open`() = runBlocking {
        ready()
        h.dao.upsertState(ReadingStateEntity(h.key, 1, locatorJson = "{}", spineIndex = 2, totalProgression = 0.2, status = ReadStatus.READING, dirty = true, hydrated = true))
        h.library.sync(); assertEquals(listOf(h.key to 1L), h.queue.pushes)
        h.queue.pushes.clear()
        h.dao.upsertState(state().copy(conflictServer = codes.noli.sniffreader.data.local.ServerCopy("x", 0.6, 1, "KO")))
        h.library.sync(); assertTrue(h.queue.pushes.isEmpty())
    }

    @Test fun `what the reader opens at`() {
        val record = ServerRecord("/body/DocFragment[2]", 0.4, 1, "KO")
        fun at(s: codes.noli.sniffreader.domain.ProgressState) = OpenBook.whereItOpens(s)
        val new = codes.noli.sniffreader.domain.ProgressState()
        assertEquals(OpenAt.Beginning, at(new)); assertEquals(OpenAt.Beginning, at(new.copy(baseline = record)))
        assertEquals(OpenAt.Server(record), at(new.copy(status = ReadStatus.READING, baseline = record)))
        assertEquals(OpenAt.Local("{}"), at(new.copy(status = ReadStatus.READING, baseline = record, locatorJson = "{}")))
        assertEquals(OpenAt.Beginning, at(new.copy(status = ReadStatus.FINISHED)))
    }
}
