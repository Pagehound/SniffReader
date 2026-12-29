package codes.noli.sniffreader.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.account.normalizeServer
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.ui.SignInFlow
import codes.noli.sniffreader.ui.SignInStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Error handling and recovery. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FailureTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0), FakeCwa.Book(2, "Second", index = 2.0), FakeCwa.Book(3, "The Loner", index = 1.0))
        series[7] = "The Saga" to listOf(1, 2)
    }
    private val h = Harness(cwa)

    @After fun close() = h.close()

    private suspend fun line() = h.library.library.first { it.books != null }.line
    private suspend fun ids() = h.dao.books(h.key).map { it.bookId }.toSet()

    // ---- signing in and out ----

    @Test fun `an address with a typo is refused, not a crash`() = runBlocking {
        for (typo in listOf("https://ebook. example.com", "htps://ebook.example.com", "ftp://x", "", "https://")) {
            try { h.library.signIn(typo, "dev", "pw"); fail(typo) } catch (_: ServerException) {}
        }
        assertEquals(Session.SignedOut, h.accounts.session.first())
        assertEquals("https://ebook.example.com", normalizeServer(" Ebook.example.com/ "))
        // A password inside the address would be stored and shown as plain text.
        assertEquals("https://ebook.example.com", normalizeServer("https://her:secret@ebook.example.com/"))
    }

    @Test fun `a sign-out cut short is finished by the next sign-in`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val file = h.files.epub(h.accounts.current()!!, 1)
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(locatorJson = "{}", totalProgression = 0.9, dirty = true, localRevision = 4))
        h.accounts.clear() // The app died right here, before the rows and files went.
        assertTrue(file.exists())
        h.library.signIn(cwa.url, "dev", "pw")
        assertTrue(h.dao.books(h.key).isEmpty()); assertTrue(h.dao.states(h.key).isEmpty()); assertFalse(file.exists())
    }

    @Test fun `a push that started before a sign-out never reaches the server afterwards`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(status = ReadStatus.FINISHED, dirty = true, localRevision = 1))
        val asked = CountDownLatch(1); val release = CountDownLatch(1)
        cwa.override = {
            if (it.target.startsWith("/kosync") && asked.count > 0) { asked.countDown(); release.await(5, TimeUnit.SECONDS) }
            null
        }
        val push = async(Dispatchers.IO) { h.progress.push(h.key, 1) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        h.library.signOut()
        h.library.signIn(cwa.url, "dev", "pw") // The same account, but a new device id.
        release.countDown(); push.await()
        assertEquals(0, cwa.count("PUT"))
    }

    @Test fun `the username's case doesn't make a new account`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val device = h.accounts.current()!!.deviceId
        h.library.signIn(cwa.url, "DEV", "pw")
        assertEquals(device, h.accounts.current()!!.deviceId)
        assertTrue(h.dao.books(h.key).all { it.downloadState == DownloadState.READY })
    }

    @Test fun `a wrong password on sign in again keeps the form and says why`() = runBlocking {
        h.signInAndSync()
        cwa.users["dev"] = "changed"
        h.library.sync()
        val flow = SignInFlow(h.library)
        flow.startAgain(cwa.url, "dev")
        flow.connect(cwa.url, "dev", "still wrong")
        assertTrue(flow.state.value.again); assertEquals(SignInStage.IDLE, flow.state.value.stage)
        assertEquals("The server didn't accept that username and password.", flow.state.value.error)
        assertEquals(3, ids().size)
        flow.connect(cwa.url, "dev", "changed")
        assertFalse(flow.state.value.again); assertNull(flow.state.value.error)
        assertEquals(false, (h.accounts.session.first() as Session.SignedIn).expired)
    }

    @Test fun `sign in again goes away by itself once the server accepts the password`() = runBlocking {
        h.signInAndSync()
        cwa.users["dev"] = "changed"; h.library.sync()
        assertEquals(SyncLine.SignInAgain, line())
        cwa.users["dev"] = "pw"; h.library.sync(); h.runDownloads()
        assertTrue(line() is SyncLine.UpToDate)
    }

    @Test fun `a late refusal of the old password doesn't expire the new one`() = runBlocking {
        h.signInAndSync()
        val old = h.accounts.current()!!
        cwa.users["dev"] = "changed"
        h.library.signIn(cwa.url, "dev", "changed")
        h.accounts.setExpired(old)
        assertEquals(false, (h.accounts.session.first() as Session.SignedIn).expired)
    }

    // ---- the connection and the server ----

    @Test fun `losing the connection halfway is offline, not up to date`() = runBlocking {
        cwa.override = { if (it.target.startsWith("/ajax") || it.target.startsWith("/opds/cover")) FakeCwa.noConnection() else null }
        h.library.signIn(cwa.url, "dev", "pw")
        assertEquals(SyncResult.OFFLINE, h.library.sync())
        assertEquals(SyncLine.Offline, line())
        assertEquals(0, cwa.count("GET /opds/cover")) // Nothing more was asked after the connection went.
        assertEquals(3, h.queue.takeDownloads().size) // WorkManager waits for the network.
        cwa.override = { null }
        h.library.retryIfOffline(); h.runDownloads()
        assertTrue(line() is SyncLine.UpToDate)
        assertEquals(2.0, h.dao.book(h.key, 2)!!.seriesIndex!!, 0.0)
    }

    @Test fun `waiting downloads don't claim to be downloading without a network`() = runBlocking {
        h.signInAndSync()
        assertEquals(SyncLine.Downloading(1, 3), line())
        h.online.value = false
        assertEquals(SyncLine.Offline, line())
    }

    @Test fun `books without an EPUB are skipped, and never count as deleted`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        fun entry(id: Long, links: String) = "<entry><title>Book $id</title><id>urn:uuid:uuid-$id</id><updated>2026-12-20T03:13:00+00:00</updated>$links</entry>"
        val cover2 = """<link type="image/jpeg" href="/opds/cover/2" rel="http://opds-spec.org/image"/>"""
        cwa.books.remove(1L); cwa.books.remove(2L)
        // Book 1 is a PDF for now, and book 2 has only a cover.
        cwa.extraEntries = entry(1, """<link rel="http://opds-spec.org/acquisition" href="/opds/download/1/pdf/" type="application/pdf"/>""") + entry(2, cover2)
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals(setOf(1L, 2L, 3L), ids())
        // An entry with no links at all can't be told apart from another book, so nothing is deleted.
        cwa.extraEntries = entry(1, "")
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals(setOf(1L, 2L, 3L), ids())
        // Nor can a book without a file whose only link isn't one we know.
        cwa.extraEntries = entry(1, """<link type="image/jpeg" href="/static/generic_cover.jpg" rel="http://opds-spec.org/image"/>""")
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals(setOf(1L, 2L, 3L), ids())
        // Really gone.
        cwa.extraEntries = ""
        h.library.sync()
        assertEquals(setOf(3L), ids())
        assertEquals(3, cwa.count("GET /opds/download/")) // The skipped ones were never requested again.
    }

    @Test fun `a book the server can't deliver is given up after three tries, and tried again by the next sync`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/opds/download/1/")) MockResponse(500) else null }
        h.runDownloads()
        assertEquals(DownloadResult.RETRY, h.downloader.download(h.key, 1, attempt = 2))
        assertEquals(SyncLine.Downloading(3, 3), line().let { if (it is SyncLine.Downloading) it.copy(3, 3) else it })
        assertEquals(DownloadResult.FAILED, h.downloader.download(h.key, 1, attempt = 3))
        assertEquals(SyncLine.SomeFailed(1), line())
        cwa.override = { null }
        h.library.sync(); h.runDownloads()
        assertTrue(line() is SyncLine.UpToDate)
    }

    @Test fun `a password refused right after a download doesn't fail the book`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/kosync")) MockResponse(401) else null }
        assertTrue(h.runDownloads().all { it == DownloadResult.READY })
        assertTrue(h.dao.books(h.key).all { it.downloadState == DownloadState.READY })
        assertTrue(h.dao.states(h.key).none { it.hydrated })
        assertEquals(SyncLine.SignInAgain, line())
    }

    @Test fun `the line says downloading until the last book's place is known`() = runBlocking {
        h.signInAndSync()
        val asked = CountDownLatch(3); val release = CountDownLatch(1)
        cwa.override = {
            if (it.target.startsWith("/kosync")) { asked.countDown(); if (asked.count == 0L) release.await(5, TimeUnit.SECONDS) }
            null
        }
        val downloads = async(Dispatchers.IO) { h.runDownloads() }
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        assertTrue("${line()}", line() is SyncLine.Downloading)
        release.countDown(); downloads.await()
        assertTrue(line() is SyncLine.UpToDate)
    }

    @Test fun `one bad cover doesn't stop the rest of the sync`() = runBlocking {
        cwa.finished += 2L
        cwa.override = { if (it.target.startsWith("/opds/cover")) FakeCwa.noConnection() else null }
        h.library.signIn(cwa.url, "dev", "pw")
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 2)!!.status)
    }

    @Test fun `two reasons to sync at the same moment make one sync`() = runBlocking {
        h.signInAndSync()
        cwa.override = { FakeCwa.noConnection() }
        h.library.sync()
        cwa.override = { Thread.sleep(50); null }
        h.now += 120_000
        val before = cwa.count("GET /opds/new")
        listOf(async(Dispatchers.IO) { h.library.syncIfStale() }, async(Dispatchers.IO) { h.library.retryIfOffline() }).forEach { it.await() }
        assertEquals(before + 1, cwa.count("GET /opds/new"))
    }

    @Test fun `a garbled progress answer changes nothing and is asked for again`() = runBlocking {
        h.signInAndSync()
        val garbled = listOf("""{"error":"unavailable"}""", """{"percentage":0.61}""", """{"progress":"/body/DocFragment[3]"}""",
            """{"progress":"/body/DocFragment[3]","percentage":61}""", "<html>", """{"calibre_book_id":1}""")
        cwa.override = { r -> if (r.target.startsWith("/kosync")) MockResponse(body = garbled.first()) else null }
        h.runDownloads()
        for (body in garbled) {
            cwa.override = { r -> if (r.target.startsWith("/kosync")) MockResponse(body = body) else null }
            assertEquals(SyncResult.OK, h.library.sync())
            assertTrue(body, h.dao.states(h.key).none { it.hydrated })
            assertEquals(body, SyncLine.PlacesMissing, line())
        }
        cwa.override = { null }
        h.library.sync()
        assertTrue(line() is SyncLine.UpToDate); assertEquals(3, h.dao.states(h.key).count { it.hydrated })
    }

    @Test fun `the file's number is used when the server has none, but only for books in a series`() = runBlocking {
        cwa.override = { if (it.target.startsWith("/ajax")) MockResponse(body = """{"series_index":null,"last_modified":"x"}""") else null }
        h.signInAndSync(); h.runDownloads()
        assertEquals(2.0, h.dao.book(h.key, 2)!!.seriesIndex!!, 0.0)
        assertNull(h.dao.book(h.key, 3)!!.seriesIndex)
        h.now += 25 * 3600_000L; h.library.sync() // The daily refresh doesn't wipe it.
        assertEquals(2.0, h.dao.book(h.key, 2)!!.seriesIndex!!, 0.0)
    }

    // ---- storage ----

    @Test fun `an unexpected error ends the sync without closing the app`() = runBlocking {
        h.library.signIn(cwa.url, "dev", "pw")
        h.queue.failure = IllegalStateException("database or disk is full")
        assertEquals(SyncResult.FAILED, h.library.sync())
        assertEquals(SyncLine.Offline, line())
        h.queue.failure = null
        assertEquals(SyncResult.OK, h.library.sync())
    }

    @Test fun `running out of space isn't a failed download`() = runBlocking {
        h.signInAndSync()
        h.freeBytes = 1
        assertEquals(DownloadResult.RETRY, h.downloader.download(h.key, 1, attempt = 3))
        assertEquals(DownloadState.WAITING, h.dao.book(h.key, 1)!!.downloadState)
        assertEquals(SyncLine.NoSpace, line())
    }

    @Test fun `covers that can't be saved don't stop the books`() = runBlocking {
        cwa.coverBytes = picture()
        h.library.signIn(cwa.url, "dev", "pw")
        val covers = h.files.cover(h.accounts.current()!!, 1, null).parentFile!!
        covers.deleteRecursively(); covers.writeText("in the way") // Nothing can be written below a file.
        assertEquals(SyncResult.OK, h.library.sync())
        assertEquals(3, h.runDownloads().count { it == DownloadResult.READY })
        assertNull(h.dao.book(h.key, 1)!!.coverFile)
        covers.delete(); h.library.sync()
        assertNotNull(h.dao.book(h.key, 1)!!.coverFile)
    }

    @Test fun `covers are saved gray, at display size, and refreshed when the book changes`() = runBlocking {
        cwa.coverBytes = picture()
        h.signInAndSync()
        val file = File(h.dao.book(h.key, 1)!!.coverFile!!)
        val cover = BitmapFactory.decodeFile(file.path)
        assertEquals(480, cover.width); assertEquals(720, cover.height)
        val p = cover.getPixel(240, 360)
        assertTrue("gray, not ${Integer.toHexString(p)}", maxOf(Color.red(p), Color.green(p), Color.blue(p)) - minOf(Color.red(p), Color.green(p), Color.blue(p)) < 12)
        cwa.books[1] = cwa.books.getValue(1).copy(modified = "2027-01-01 00:00:00+00:00")
        h.now += 25 * 3600_000L; h.library.sync()
        assertFalse(file.exists()); assertTrue(File(h.dao.book(h.key, 1)!!.coverFile!!).exists())
        assertEquals(3, file.parentFile!!.listFiles()!!.size)
    }

    /** CWA renews its small copies at night. A cover changed at 10 PM came as the old one, and stayed that way. */
    @Test fun `the server gives out the old cover until the next morning`() = runBlocking {
        cwa.coverBytes = picture(); h.signInAndSync()
        fun cover() = File(runBlocking { h.dao.book(h.key, 1) }!!.coverFile!!)
        fun asked() = cwa.requests.count { "/opds/cover/1" in it }
        h.now += 25 * 3600_000L; cwa.books[1] = cwa.books.getValue(1).copy(modified = java.time.Instant.ofEpochMilli(h.now - 60_000).toString().replace("Z", "+00:00"))
        h.library.sync(); val old = cover(); val before = asked()
        h.now += 3600_000L; h.library.sync(); assertEquals("not every hour", before, asked()); assertEquals(old, cover())
        h.now += 6 * 3600_000L; h.library.sync(); assertEquals(before + 1, asked()); assertEquals("still the old one", old, cover())
        cwa.coverBytes = picture(Color.WHITE); h.now += 7 * 3600_000L; h.library.sync(); assertFalse("the new one", old == cover()); assertTrue(cover().exists()); assertFalse(old.exists())
        repeat(6) { h.now += 7 * 3600_000L; h.library.sync() }; val settled = asked(); repeat(4) { h.now += 25 * 3600_000L; h.library.sync() }; assertEquals("a day later it counts for good", settled, asked())
    }

    private fun picture(paint: Int? = null): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(1000, 1500, Bitmap.Config.ARGB_8888).apply { eraseColor(paint ?: Color.rgb(180, 60, 40)) }.compress(Bitmap.CompressFormat.JPEG, 90, it)
    }.toByteArray()

    /** Expected values use the Calibre-Web checksum format. */
    @Test fun `the partial MD5 samples where KOReader does`() {
        val bytes = ByteArray(3 * 1024 * 1024 + 123) { i -> (i * 31 + (i shr 8) * 17).toByte() }
        val big = File(h.root, "big").apply { writeBytes(bytes) }
        val small = File(h.root, "small").apply { writeBytes(bytes.copyOf(700)) }
        assertEquals("3f0be7cf65268da9322b7c8cd7d7304c", partialMd5(big))
        assertEquals("4cade87d3f5f773cb06cbc751fc73c2a", partialMd5(small))
    }

    @Test fun `a dirty state survives a failed push`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertState(ReadingStateEntity(h.key, 1, status = ReadStatus.FINISHED, dirty = true, localRevision = 1))
        cwa.override = { if (it.method == "PUT") MockResponse(503) else null }
        assertEquals(PushResult.RETRY, h.progress.push(h.key, 1))
        assertTrue(h.dao.state(h.key, 1)!!.dirty)
        cwa.override = { null }
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1))
        assertFalse(h.dao.state(h.key, 1)!!.dirty)
    }
}
