package codes.noli.sniffreader.data

import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What goes wrong around an open book: quick taps, late reports, full disks, and readers that are gone. */
class OpenBookEdgeTest : OpenBookTesting() {
    // ---- several taps, marks, and reports in the wrong order ----

    @Test fun `two quick taps, both reported late - the second page counts`() = runBlocking {
        ready(); val b = open(); b.land(1)
        b.turn(); b.turn(); b.report(page(5)); b.report(page(6)); b.stop()
        assertEquals("""{"page":6}""", state().locatorJson)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1)); assertEquals(0.6, sent().getDouble("percentage"), 0.0)
        b.report(page(6)); b.stop() // Readium says the same again, after a change of font for example.
        assertFalse(state().dirty)
    }

    @Test fun `an answer between her tap and the report, with nothing new on the server`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.stop(); h.progress.push(h.key, 1)
        b.turn(); h.progress.hydrate(h.accounts.current()!!, 1)
        assertNull(b.question.value); assertEquals(1, b.target.value!!.id)
        b.report(page(5)); b.stop()
        assertEquals("""{"page":5}""", state().locatorJson); assertTrue(state().dirty)
    }

    @Test fun `mark unread right after a tap - the late report doesn't undo it`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.stop()
        b.turn(); h.progress.markUnread(1); b.report(page(5)); b.stop()
        assertNull(state().locatorJson); assertEquals(ReadStatus.NOT_STARTED, state().status)
        h.progress.push(h.key, 1); assertEquals(0.0, sent().getDouble("percentage"), 0.0)
        assertTrue(b.turnTo(5)); b.stop(); assertEquals(ReadStatus.READING, state().status) // A new turn counts again.
    }

    @Test fun `mark finished right after a tap stays finished at 100 percent`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turn()
        h.progress.markFinished(1, now = 5); b.report(page(5)); b.stop()
        assertEquals(1.0, state().totalProgression, 0.0); assertEquals(ReadStatus.FINISHED, state().status)
    }

    @Test fun `finishing a book opened on its last page isn't undone by the server's older record`() = runBlocking {
        ready(); other(0.98); val b = open(); b.land(9)
        assertTrue(b.turn()); b.finish(now = 77)
        assertEquals("""{"page":9}""", state().locatorJson)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(1.0, sent().getDouble("percentage"), 0.0); assertEquals(ReadStatus.FINISHED, state().status)
    }

    @Test fun `the same without a tap before it`() = runBlocking {
        ready(); other(0.98); val b = open(); b.land(9); b.finish(now = 77)
        h.progress.hydrate(h.accounts.current()!!, 1)
        assertEquals(ReadStatus.FINISHED, state().status); assertTrue(state().dirty); assertEquals(1, b.target.value!!.id)
    }

    @Test fun `a second tap on the answer does nothing`() = runBlocking {
        val b = conflicted(); b.land(4); val asked = b.question.value!!
        b.answer(asked, yes = true); b.answer(asked, yes = false)
        assertNull(state().locatorJson); assertFalse(state().dirty); assertEquals(2, b.target.value!!.id)
        b.answer(asked, yes = true); assertEquals(2, b.target.value!!.id)
    }

    @Test fun `a second tap on the answer doesn't answer a newer question`() = runBlocking {
        val b = conflicted(); b.land(4); val asked = b.question.value!!
        b.answer(asked, yes = false); other(0.75)
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1)) // Finds the newer one, and keeps it for later.
        b.answer(asked, yes = true)
        assertEquals("""{"page":4}""", state().locatorJson); assertEquals(0.75, state().conflictServer!!.percentage, 0.0); assertEquals(1, b.target.value!!.id)
        b.close(); assertEquals(0.75, open().question.value!!.percentage, 0.0)
    }

    @Test fun `a question that's still on screen is about the place it shows`() = runBlocking {
        val b = conflicted(); b.land(4); val asked = b.question.value!!
        other(0.75); h.progress.hydrate(h.accounts.current()!!, 1); assertEquals(asked, b.question.value)
        b.answer(asked, yes = true)
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0)
    }

    @Test fun `books the server calls finished don't touch a page she just turned`() = runBlocking {
        ready(); cwa.finished += 1L; val b = open(); b.land(1)
        b.turnTo(2); h.library.sync() // Her first page isn't in the database yet.
        assertEquals(ReadStatus.READING, state().status); assertEquals("""{"page":2}""", state().locatorJson)
    }

    @Test fun `she says yes while a sync still reads the finished books - her yes counts`() = runBlocking {
        val b = conflicted(); b.land(4); cwa.finished += 1L
        cwa.override = { if (it.target.startsWith("/opds/readbooks")) runBlocking { b.answer(b.question.value!!, yes = true) }; null }
        h.library.sync()
        assertEquals(ReadStatus.READING, state().status); assertEquals(0.61, state().totalProgression, 0.0)
    }

    @Test fun `another spot at the same percentage, while a sync still reads the finished books`() = runBlocking {
        ready(); other(0.61, "/body/DocFragment[3]/body/p[1]/text().0"); val b = open(); b.land(6); cwa.finished += 1L
        cwa.override = {
            if (it.target.startsWith("/opds/readbooks")) runBlocking { other(0.61, "/body/DocFragment[3]/body/p[9]/text().0"); h.progress.hydrate(h.accounts.current()!!, 1) }
            null
        }
        h.library.sync()
        assertEquals(2, b.target.value!!.id); assertEquals(ReadStatus.READING, state().status)
    }

    @Test fun `mark unread is sent while a sync still reads the finished books - it stays unread`() = runBlocking {
        ready(); cwa.finished += 1L; h.progress.markUnread(1)
        cwa.override = { if (it.target.startsWith("/opds/readbooks")) runBlocking { assertEquals(PushResult.SENT, h.progress.push(h.key, 1)) }; null }
        h.library.sync()
        assertEquals(ReadStatus.NOT_STARTED, state().status); assertEquals(0.0, sent().getDouble("percentage"), 0.0)
    }

    @Test fun `a server that lost its records doesn't send her back to the start`() = runBlocking {
        ready(); other(0.61); open().close()
        cwa.progress.clear(); h.library.sync(); val b = open()
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0)
        b.land(6); b.turnTo(7); b.close(); assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(0.7, sent().getDouble("percentage"), 0.0)
    }

    // ---- a full disk ----

    private val diskFull: suspend () -> Unit = { throw android.database.sqlite.SQLiteFullException("full") }

    @Test fun `a full disk while opening - no crash, and nothing is lost once there's room`() = runBlocking {
        readyUnhydrated(); other(0.61); h.dao.beforeSave = diskFull
        val crash = kotlinx.coroutines.CompletableDeferred<Throwable>()
        val screen = CoroutineScope(Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> crash.complete(e) })
        val b = h.progress.open(1, screen)!!
        assertEquals(OpenAt.Beginning, b.target.value!!.at); b.land(1); assertTrue(b.turnTo(2)); b.stop()
        assertFalse(crash.isCompleted); assertNull(h.dao.state(h.key, 1)?.locatorJson)
        h.dao.beforeSave = {}; b.stop() // The page is still there.
        assertEquals("""{"page":2}""", state().locatorJson)
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1)) // And 61 percent isn't overwritten.
        assertEquals(0.61, sent().getDouble("percentage"), 0.0); screen.cancel()
    }

    @Test fun `a full disk when she says yes - she stays where she is and can say it again`() = runBlocking {
        val b = conflicted(); b.land(4); val asked = b.question.value!!
        h.dao.beforeSave = diskFull; b.answer(asked, yes = true)
        assertEquals(1, b.target.value!!.id); assertEquals(asked, b.question.value); assertEquals("""{"page":4}""", state().locatorJson)
        assertTrue(b.turnTo(5)); b.finish(now = 7); h.dao.beforeSave = {}
        b.stop(); assertEquals("""{"page":5}""", state().locatorJson)
        b.answer(asked, yes = true); assertEquals(2, b.target.value!!.id); assertNull(b.question.value)
    }

    @Test fun `a full disk when she finishes - no Finished screen until it's saved`() = runBlocking {
        ready(); val b = open(); b.land(8); b.turnTo(9); b.stop(); h.queue.pushes.clear()
        h.dao.beforeSave = diskFull; assertFalse(b.finish(now = 7)); assertTrue(h.queue.pushes.isEmpty())
        h.dao.beforeSave = {}; assertTrue(b.finish(now = 8))
        assertEquals(ReadStatus.FINISHED, state().status); assertEquals(8L, state().finishedAt); assertEquals(listOf(h.key to 1L), h.queue.pushes)
    }

    @Test fun `no page can be turned while a new place is being saved`() = runBlocking {
        val b = conflicted(); b.land(4)
        val saving = CountDownLatch(1); val release = CountDownLatch(1)
        h.dao.beforeSave = { saving.countDown(); release.await(5, TimeUnit.SECONDS) }
        val answer = async(Dispatchers.IO) { b.answer(b.question.value!!, yes = true) }
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        assertFalse(b.turn()); assertEquals(1, b.target.value!!.id) // Not told yet: it isn't saved.
        release.countDown(); answer.await(); assertEquals(2, b.target.value!!.id)
    }

    @Test fun `a tap can't slip in between the look at her page and the move away from it`() = runBlocking {
        ready(); other(0.61); val b = open(); b.land(6)
        var accepted: Boolean? = null; lateinit var tap: Thread
        h.progress.change(h.accounts.current()!!, 1, follow = { _, _ -> true }) { state ->
            tap = kotlin.concurrent.thread { accepted = b.turn() }
            Thread.sleep(200); assertNull(accepted) // It has to wait until this is decided.
            state
        }
        tap.join(); assertEquals(false, accepted); assertNull(state().locatorJson)
    }

    @Test fun `closed on a full disk, then opened again - her last page is still there`() = runBlocking {
        ready(); val a = open(); a.land(1); a.turnTo(5); h.dao.beforeSave = diskFull; a.close()
        val b = open()
        assertEquals("""{"page":5}""", (b.target.value!!.at as OpenAt.Local).locatorJson); assertNull(state().locatorJson)
        b.land(5); h.dao.beforeSave = {}; b.stop()
        assertEquals("""{"page":5}""", state().locatorJson)
        h.dao.beforeSave = diskFull; b.turnTo(6); b.stop(); h.dao.beforeSave = {}; b.turnTo(7); b.stop(); b.stop() // The newest page wins.
        assertEquals("""{"page":7}""", state().locatorJson)
    }

    @Test fun `a page that couldn't be saved is saved and sent by the next sync, once there's room`() = runBlocking {
        ready(); val a = open(); a.land(1); a.turnTo(5); h.dao.beforeSave = diskFull; a.close()
        h.dao.beforeSave = {}; h.queue.pushes.clear(); cwa.override = { FakeCwa.noConnection() }; h.library.sync()
        assertEquals("""{"page":5}""", state().locatorJson) // Saving needs no connection.
        cwa.override = { null }; h.library.sync(); assertEquals(listOf(h.key to 1L), h.queue.pushes)
    }

    @Test fun `the new screen is closed while it saves the old one's page - the page is saved`() = runBlocking {
        ready(); val a = open(); a.land(1); a.turnTo(5)
        val saving = CountDownLatch(1); val release = CountDownLatch(1)
        h.dao.beforeSave = { saving.countDown(); release.await(5, TimeUnit.SECONDS) }
        val opening = async(Dispatchers.IO) { h.progress.open(1, scope) }
        assertTrue(saving.await(5, TimeUnit.SECONDS)); opening.cancel(); release.countDown(); opening.join()
        assertEquals("""{"page":5}""", state().locatorJson)
    }

    @Test fun `a sync stopped the moment it saved her place - the reader still goes there`() = runBlocking {
        readyUnhydrated()
        cwa.override = { if (it.target.startsWith(dev)) FakeCwa.noConnection() else null }
        val b = open(); b.land(1); other(0.61); cwa.override = { null }
        val account = h.accounts.current()!!
        val sync = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { h.progress.hydrate(account, 1) }
        h.dao.afterSave = { sync.cancel(); currentCoroutineContext().ensureActive() } // What Room does then: it saves, and throws.
        sync.join()
        assertEquals(0.61, state().totalProgression, 0.0); assertFalse(b.turn())
        assertEquals(0.61, (b.target.value!!.at as OpenAt.Server).record.percentage, 0.0)
    }

    @Test fun `a late Finished screen doesn't undo her yes to the other device's place`() = runBlocking {
        val b = conflicted(); b.land(9); val old = b.target.value!!
        b.answer(b.question.value!!, yes = true); h.queue.pushes.clear()
        assertFalse(b.finished(old, now = 7)); assertFalse(b.finish(now = 7)) // The first is too late. The second isn't on screen yet.
        assertEquals(0.61, state().totalProgression, 0.0); assertEquals(ReadStatus.READING, state().status); assertTrue(h.queue.pushes.isEmpty())
        b.land(6); assertFalse(b.finished(old, now = 7)); assertTrue(b.finish(now = 7)); assertEquals(ReadStatus.FINISHED, state().status)
    }

    // ---- readers that are gone ----

    @Test fun `a second screen takes the book over, and the first can't change it any more`() = runBlocking {
        val a = conflicted(); a.land(4); a.turnTo(5); val asked = a.question.value!!
        val b = open()
        assertTrue(a.isRetired); assertFalse(b.isRetired); assertFalse(a.turn())
        assertEquals("""{"page":5}""", (b.target.value!!.at as OpenAt.Local).locatorJson) // Its last page was saved.
        a.finish(now = 7); a.answer(asked, yes = true); a.report(page(9)); a.close()
        assertEquals(ReadStatus.READING, state().status); assertEquals("""{"page":5}""", state().locatorJson); assertNotNull(state().conflictServer)
        b.land(5); b.turnTo(6); b.close(); assertEquals("""{"page":6}""", state().locatorJson)
    }

    @Test fun `a landing from the old page view doesn't open the gate of the new one`() = runBlocking {
        ready(); val old = open().target.value!!; val b = open()
        assertEquals(old.id, b.target.value!!.id); assertNotEquals(old, b.target.value) // Both start at 1, but nothing mistakes one for the other.
        b.landed(old, page(1)); assertFalse(b.turn())
        b.land(1); assertTrue(b.turn())
    }

    @Test fun `the first screen's page is saved before the server's answer counts`() = runBlocking {
        readyUnhydrated(); other(0.61); cwa.override = { if (it.target.startsWith(dev)) MockResponse(503) else null }
        val a = open(); a.land(1); a.turnTo(2); cwa.override = { null }
        val b = open()
        assertEquals("""{"page":2}""", (b.target.value!!.at as OpenAt.Local).locatorJson); assertEquals(0.61, b.question.value!!.percentage, 0.0)
    }

    @Test fun `the first screen's page is saved without waiting for the server`() = runBlocking {
        ready(); val a = open(); a.land(1); a.turnTo(5); val slow = SlowServer()
        val opening = async(Dispatchers.IO) { h.progress.open(1, scope, 5000) }
        slow.await(); assertEquals("""{"page":5}""", state().locatorJson)
        opening.cancel(); slow.release()
    }

    @Test fun `opened twice at the same moment, one of the two gets the book`() = runBlocking {
        ready(); val slow = SlowServer()
        val both = List(2) { async(Dispatchers.IO) { h.progress.open(1, scope, 300) } }.map { it.await() }
        slow.release(); val b = both.single { it != null }!!
        b.land(1); assertTrue(b.turnTo(3)); b.close(); assertEquals("""{"page":3}""", state().locatorJson)
        assertTrue(h.progress.unlessOpen(h.accounts.current()!!, 1) { true }) // Nobody has it open.
    }

    @Test fun `leaving while a book still opens leaves nothing behind`() = runBlocking {
        ready(); val slow = SlowServer()
        val opening = async(Dispatchers.IO) { h.progress.open(1, scope, 5000) }
        slow.await(); opening.cancel(); opening.join(); slow.release()
        assertTrue(h.progress.unlessOpen(h.accounts.current()!!, 1) { true }) // Nobody has it open.
    }

    @Test fun `a reader from before a sign-out can't touch the same account signed in again`() = runBlocking {
        ready(); val old = open(); old.land(1); old.turnTo(4)
        h.library.signOut(); ready()
        assertTrue(old.isRetired); assertFalse(old.turn())
        old.report(page(5)); old.finish(now = 7); old.close()
        assertNull(state().locatorJson); assertEquals(ReadStatus.NOT_STARTED, state().status); assertFalse(state().dirty)
        assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `she opens a book the moment a sync deletes it - it's gone, and not half there`() = runBlocking {
        ready(); val account = h.accounts.current()!!
        lateinit var opening: kotlinx.coroutines.Deferred<OpenBook?>
        assertTrue(h.progress.unlessOpen(account, 1) {
            opening = scope.async { h.progress.open(1, scope) }
            delay(200); h.dao.deleteBook(h.key, 1); h.dao.deleteState(h.key, 1); true
        })
        assertNull(opening.await()); assertTrue(h.progress.unlessOpen(account, 1) { true })
    }

    // ---- sending later ----

    @Test fun `a mark on a book that was never here is sent once she gets it`() = runBlocking {
        h.signInAndSync(); h.progress.markFinished(1, now = 5)
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1)); h.queue.pushes.clear()
        h.runDownloads()
        assertEquals(listOf(h.key to 1L), h.queue.pushes); assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertEquals(1.0, sent().getDouble("percentage"), 0.0)
    }
}
