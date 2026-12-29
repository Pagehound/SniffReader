package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.epub.Opf
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Recency
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Library sync against a simulated Calibre-Web server. */
@RunWith(AndroidJUnit4::class)
class LibrarySyncTest {
    private val cwa = FakeCwa(pageSize = 2).apply {
        add(FakeCwa.Book(1, "First", index = 1.0), FakeCwa.Book(2, "Second", index = 2.0), FakeCwa.Book(3, "Side Story", index = 1.5),
            FakeCwa.Book(4, "The Loner"), FakeCwa.Book(5, "Other"))
        series[7] = "The Saga" to listOf(1, 3, 2)
    }
    private val h = Harness(cwa)

    @After fun close() = h.close()

    private suspend fun books() = h.library.library.first { it.books != null }.books!!.associateBy { it.bookId }

    private fun koreader(bookId: Long, percentage: Double, user: String = "dev") {
        val md5 = runBlocking { h.dao.books("${cwa.url.replaceFirst("http://", "https://")}|$user").first { it.bookId == bookId }.partialMd5!! }
        cwa.progress["$user/$md5"] = JSONObject().put("document", md5).put("progress", "/body/DocFragment[3]/body/p[1]/text().0")
            .put("percentage", percentage).put("device", "go7").put("device_id", "KO").put("timestamp", 1_797_018_000)
    }

    @Test fun `first sync reads every page, the series and the numbers, then downloads everything`() = runBlocking {
        h.signInAndSync()
        val b = books()
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L), b.keys)
        assertEquals(3, cwa.count("GET /opds/new"))
        assertEquals("The Saga", b.getValue(3).seriesName); assertEquals(1.5, b.getValue(3).seriesIndex!!, 0.0)
        assertNull(b.getValue(4).seriesName); assertNull(b.getValue(4).seriesIndex)
        assertEquals("loner", b.getValue(4).sortTitle)
        assertEquals(SyncLine.Downloading(1, 5), h.library.library.first().line)
        assertEquals(List(5) { DownloadResult.READY }, h.runDownloads())
        assertTrue(books().values.all { it.downloaded })
        assertEquals(SyncLine.UpToDate(h.now), h.library.library.first().line)
        assertEquals(5, h.dao.states(h.key).count { it.hydrated })
        assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `tags come with the details and become genres`() = runBlocking {
        cwa.books[1L] = cwa.books.getValue(1L).copy(tags = listOf("sort4", "Fantasy Romance", "Not \"Book\" Four")); h.signInAndSync()
        assertEquals(listOf("Fantasy", "Romance"), books().getValue(1).genres); assertEquals("sort4\nFantasy Romance\nNot \"Book\" Four", h.dao.book(h.key, 1)!!.tags)
    }

    @Test fun `a second sync downloads nothing again and keeps local state`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(locatorJson = "{}", totalProgression = 0.3, status = ReadStatus.READING))
        val downloads = cwa.count("GET /opds/download"); val details = cwa.count("GET /ajax/book")
        h.now += 120_000
        assertEquals(SyncResult.OK, h.library.sync())
        assertTrue(h.runDownloads().isEmpty())
        assertEquals(downloads, cwa.count("GET /opds/download")); assertEquals(details, cwa.count("GET /ajax/book"))
        assertEquals(0.3, books().getValue(1).progress, 0.0)
        h.now += 25 * 3600_000L // Once a day every book's details are read again.
        h.library.sync()
        assertEquals(details + 5, cwa.count("GET /ajax/book"))
    }

    @Test fun `a wrong password is refused and nothing is saved`() = runBlocking {
        try { h.library.signIn(cwa.url, "dev", "nope"); fail() } catch (_: ServerException.Unauthorized) {}
        assertEquals(Session.SignedOut, h.accounts.session.first())
    }

    @Test fun `a later 401 asks her to sign in again, keeps her books, and keeps the device id`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val device = h.accounts.current()!!.deviceId
        cwa.users["dev"] = "changed"
        assertEquals(SyncResult.SIGN_IN_AGAIN, h.library.sync())
        assertEquals(SyncLine.SignInAgain, h.library.library.first().line)
        assertEquals(5, books().size)
        h.signInAndSync("dev", "changed")
        assertEquals(device, h.accounts.current()!!.deviceId)
        assertTrue(books().values.all { it.downloaded })
        assertTrue(h.library.library.first().line is SyncLine.UpToDate)
    }

    @Test fun `offline shows the downloaded books`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        cwa.override = { FakeCwa.noConnection() }
        assertEquals(SyncResult.OFFLINE, h.library.sync())
        assertEquals(SyncLine.Offline, h.library.library.first().line)
        assertEquals(5, books().values.count { it.downloaded })
        // The network is back: one retry, and nothing more once we're online.
        cwa.override = { null }
        h.library.retryIfOffline()
        assertEquals(SyncLine.UpToDate(h.now), h.library.library.first().line)
        val requests = cwa.requests.size
        h.library.retryIfOffline()
        assertEquals(requests, cwa.requests.size)
    }

    @Test fun `a failed page stops the sync before anything is deleted`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        cwa.books.remove(1L)
        cwa.override = { if (it.target.contains("offset=2")) MockResponse(502) else null }
        assertEquals(SyncResult.FAILED, h.library.sync())
        assertEquals(5, books().size)
        assertTrue(h.files.epub(h.accounts.current()!!, 1).exists())
    }

    @Test fun `an empty catalog never empties the library`() = runBlocking {
        h.signInAndSync()
        cwa.books.clear()
        assertEquals(SyncResult.FAILED, h.library.sync())
        assertEquals(5, books().size)
    }

    @Test fun `a failed series page keeps the old series`() = runBlocking {
        h.signInAndSync()
        cwa.series[8] = "New" to listOf(4L)
        cwa.override = { if (it.target == "/opds/series/8") MockResponse(500) else null }
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals("The Saga", books().getValue(1).seriesName); assertEquals(1.0, books().getValue(1).seriesIndex!!, 0.0)
        assertNull(books().getValue(4).seriesName)
    }

    @Test fun `a book deleted on the server is removed here, unless it is open`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val account = h.accounts.current()!!
        cwa.books.remove(1L); cwa.books.remove(2L)
        val reader = h.progress.open(2, this)!!
        val before = cwa.requests.size
        h.library.sync()
        assertTrue(cwa.requests.drop(before).none { it.contains("uuid-2") || it.contains("/2/") })
        assertEquals(setOf(2L, 3L, 4L, 5L), books().keys)
        assertFalse(h.files.epub(account, 1).exists()); assertTrue(h.files.epub(account, 2).exists())
        reader.close()
        h.library.sync()
        assertEquals(setOf(3L, 4L, 5L), books().keys)
    }

    @Test fun `an interrupted download leaves nothing behind and works the next time`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/opds/download/1/")) FakeCwa.dropPartway() else null }
        assertEquals(1, h.runDownloads().count { it == DownloadResult.RETRY })
        val account = h.accounts.current()!!
        assertFalse(h.files.epub(account, 1).exists()); assertFalse(h.files.part(account, 1).exists())
        cwa.override = { null }
        assertEquals(DownloadResult.READY, h.downloader.download(h.key, 1))
        assertTrue(books().getValue(1).downloaded)
    }

    @Test fun `a download that isn't an EPUB is reported, and tried again by the next sync`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/opds/download/1/")) MockResponse(body = "<html>login</html>") else null }
        h.runDownloads()
        assertEquals(DownloadState.FAILED, h.dao.book(h.key, 1)!!.downloadState)
        assertEquals(SyncLine.SomeFailed(1), h.library.library.first().line)
        cwa.override = { null }
        h.library.sync(); h.runDownloads()
        assertTrue(books().getValue(1).downloaded)
    }

    @Test fun `killed after the rename - the file is kept, hydrated by the next sync, and nothing is pushed first`() = runBlocking {
        h.signInAndSync()
        val account = h.accounts.current()!!
        // What the disk looks like when the app dies between the rename and everything after it.
        h.files.epub(account, 1).writeBytes(FakeCwa.epub(cwa.books.getValue(1)))
        h.dao.upsertState(ReadingStateEntity(h.key, 1, locatorJson = "{}", totalProgression = 0.01, status = ReadStatus.READING, dirty = true, localRevision = 1))
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1))
        h.library.sync(); h.runDownloads()
        assertEquals(0, cwa.count("GET /opds/download/1/"))
        assertTrue(h.dao.state(h.key, 1)!!.hydrated)
        assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `a failed hydration is retried by the next sync`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/kosync")) MockResponse(503) else null }
        assertTrue(h.runDownloads().all { it == DownloadResult.READY })
        assertTrue(h.dao.states(h.key).none { it.hydrated })
        cwa.override = { null }
        koreader(2, 0.3633)
        h.library.sync()
        assertEquals(5, h.dao.states(h.key).count { it.hydrated })
        val hero = Recency.hero(books().values.toList())!!
        assertEquals(2L, hero.bookId); assertEquals(0.3633, hero.progress, 0.0)
        assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `switching accounts drops a waiting offline write and wipes everything`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val dev = h.accounts.current()!!
        val oldFile = h.files.epub(dev, 1)
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(locatorJson = """{"href":"OEBPS/ch3.xhtml"}""", spineIndex = 3, totalProgression = 0.5,
            status = ReadStatus.READING, dirty = true, localRevision = 1))
        h.queue.push(h.key, 1)
        val cancelled = h.queue.cancelled
        h.signInAndSync("her", "pw2")
        assertEquals(cancelled + 1, h.queue.cancelled)
        // Even if WorkManager runs the old job anyway:
        assertEquals(PushResult.DROPPED, h.progress.push(h.queue.pushes.single().first, 1))
        assertEquals(0, cwa.count("PUT"))
        assertTrue(h.dao.books(dev.key).isEmpty()); assertTrue(h.dao.states(dev.key).isEmpty()); assertFalse(oldFile.exists())
        assertNotEquals(dev.deviceId, h.accounts.current()!!.deviceId)
        assertEquals(5, books().size)
    }

    @Test fun `signing out in the middle of a sync stops it and leaves nothing behind`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val asked = CountDownLatch(1)
        cwa.override = { if (it.target.startsWith("/ajax/book")) { asked.countDown(); Thread.sleep(300) }; null }
        h.now += 25 * 3600_000L
        val key = h.key
        val sync = async(kotlinx.coroutines.Dispatchers.IO) { h.library.sync() }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        h.library.signOut()
        assertEquals(SyncResult.SIGNED_OUT, sync.await())
        assertEquals(Session.SignedOut, h.accounts.session.first())
        assertTrue(h.dao.books(key).isEmpty()); assertNull(h.dao.meta(key))
    }

    @Test fun `her account's progress goes to the server like any other`() = runBlocking {
        h.signInAndSync("her", "pw2")
        h.queue.takeDownloads().forEach { (k, id) -> h.downloader.download(k, id) }
        val key = h.accounts.current()!!.key
        h.dao.upsertState(h.dao.state(key, 1)!!.copy(locatorJson = "{}", dirty = true, status = ReadStatus.FINISHED, localRevision = 1))
        assertEquals(PushResult.SENT, h.progress.push(key, 1))
        assertEquals(1, cwa.count("PUT"))
    }

    @Test fun `a push reads first, sends the raw spine index, and asks instead of overwriting another device`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val reading = h.dao.state(h.key, 1)!!.copy(locatorJson = """{"href":"OEBPS/ch3.xhtml"}""", spineIndex = 3, totalProgression = 0.5,
            status = ReadStatus.READING, dirty = true, localRevision = 1)
        h.dao.upsertState(reading)
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        val sent = cwa.progress.values.single()
        assertEquals("/body/DocFragment[3]", sent.getString("progress")); assertEquals(0.5, sent.getDouble("percentage"), 0.0)
        assertFalse(h.dao.state(h.key, 1)!!.dirty)
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1))

        koreader(1, 0.61)
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(totalProgression = 0.52, dirty = true, localRevision = 2))
        val puts = cwa.count("PUT")
        assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(h.key, 1))
        assertEquals(puts, cwa.count("PUT"))
        assertEquals(0.61, h.dao.state(h.key, 1)!!.conflictServer!!.percentage, 0.0)
    }

    @Test fun `a mark made while an answer is on its way wins, and the push waits its turn`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        koreader(1, 0.61)
        val asked = CountDownLatch(1); val release = CountDownLatch(1)
        cwa.override = { if (it.method == "GET" && it.target.startsWith("/kosync") && asked.count > 0) { asked.countDown(); release.await(5, TimeUnit.SECONDS) }; null }
        val slow = async(kotlinx.coroutines.Dispatchers.IO) { h.progress.hydrate(h.accounts.current()!!, 1) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        h.progress.markUnread(1)
        val push = async(kotlinx.coroutines.Dispatchers.IO) { h.progress.push(h.key, 1) }
        Thread.sleep(200); assertEquals(0, cwa.count("PUT")) // Not while the other answer is still coming.
        release.countDown(); slow.await()
        assertEquals(PushResult.SENT, push.await())
        val s = h.dao.state(h.key, 1)!!
        assertEquals(ReadStatus.NOT_STARTED, s.status); assertEquals(0.0, s.totalProgression, 0.0); assertFalse(s.dirty)
        assertEquals(0.0, cwa.progress.values.single().getDouble("percentage"), 0.0)
    }

    @Test fun `finished books come in from the server, but not over a local position`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(locatorJson = "{}", totalProgression = 0.4, status = ReadStatus.READING))
        cwa.finished += listOf(1L, 2L)
        h.library.sync()
        assertEquals(ReadStatus.READING, books().getValue(1).status); assertEquals(ReadStatus.FINISHED, books().getValue(2).status)
        assertNull(books().getValue(2).finishedAt)
    }

    @Test fun `with little space left nothing is queued and she is told`() = runBlocking {
        h.freeBytes = 100L * 1024 * 1024
        h.signInAndSync()
        assertTrue(h.runDownloads().isEmpty())
        assertEquals(SyncLine.NoSpace, h.library.library.first().line)
    }

    @Test fun `when details fail the number comes from the file`() = runBlocking {
        cwa.override = { if (it.target.startsWith("/ajax")) MockResponse(500) else null }
        h.signInAndSync(); h.runDownloads()
        assertEquals(1.5, books().getValue(3).seriesIndex!!, 0.0)
    }

    @Test fun `the raw spine counts linear=no and skips what isn't in the manifest`() {
        val f = java.io.File(h.root, "x.epub").apply { writeBytes(FakeCwa.epub(FakeCwa.Book(1, "First", index = 2.5))) }
        val opf = Opf.read(f)
        assertEquals(listOf("OEBPS/ch 1.xhtml", "OEBPS/notes.xhtml", "OEBPS/ch3.xhtml"), opf.spine)
        assertEquals(3, opf.spineIndex("OEBPS/ch3.xhtml")); assertNull(opf.spineIndex("nope")); assertEquals(2.5, opf.seriesIndex!!, 0.0)
        assertNotNull(partialMd5(f))
    }
}
