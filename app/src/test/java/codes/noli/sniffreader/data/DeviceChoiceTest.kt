package codes.noli.sniffreader.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.domain.AutoDownload
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Removing books, getting them back, and the Automatic downloads setting. */
@RunWith(AndroidJUnit4::class)
class DeviceChoiceTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0), FakeCwa.Book(2, "Second", index = 2.0), FakeCwa.Book(3, "The Loner"))
        series[7] = "The Saga" to listOf(1, 2)
    }
    private val h = Harness(cwa)

    @After fun close() = h.close()

    private suspend fun book(id: Long) = h.dao.book(h.key, id)!!
    private suspend fun line() = h.library.library.first { it.books != null }.line
    private suspend fun epub(id: Long) = h.files.epub(h.accounts.current()!!, id)
    private suspend fun setting(s: AutoDownload) { h.settings.save(h.settings.settings.first().copy(autoDownload = s)); h.library.applyDownloadSetting() }

    @Test fun `a removed book stays away, and comes back where she left it`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertState(h.dao.state(h.key, 1)!!.copy(locatorJson = "{}", spineIndex = 3, totalProgression = 0.4, status = ReadStatus.READING))
        h.library.removeFromDevice(1)
        assertFalse(epub(1).exists()); assertEquals(DownloadState.ABSENT, book(1).downloadState)
        assertTrue(line() is SyncLine.UpToDate)
        h.library.sync(); setting(AutoDownload.OFF); setting(AutoDownload.ALL); h.now += 25 * 3600_000L; h.library.sync()
        assertTrue(h.runDownloads().isEmpty()); assertFalse(epub(1).exists())
        val shown = h.library.library.first { it.books != null }.books!!.first { it.bookId == 1L }
        assertTrue(shown.removed && shown.absent && !shown.downloaded); assertEquals("The Saga", shown.seriesName)

        h.library.getBook(1)
        assertEquals(SyncLine.Downloading(1, 1), line())
        assertEquals(listOf(DownloadResult.READY), h.runDownloads())
        assertTrue(epub(1).exists()); assertEquals(0.4, h.dao.state(h.key, 1)!!.totalProgression, 0.0); assertNotNull(h.dao.state(h.key, 1)!!.locatorJson)
    }

    @Test fun `removing a book while it downloads - it never arrives`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        val asked = CountDownLatch(1); val release = CountDownLatch(1)
        cwa.override = { if (it.target.startsWith("/opds/download/1/")) { asked.countDown(); release.await(5, TimeUnit.SECONDS) }; null }
        val download = async(Dispatchers.IO) { h.downloader.download(h.key, 1) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        val remove = launch(Dispatchers.IO) { h.library.removeFromDevice(1) }
        while (book(1).choice != Choice.REMOVED) Thread.sleep(5) // It counts at once, while the download still runs.
        assertEquals(DownloadState.ABSENT, book(1).downloadState)
        release.countDown()
        assertEquals(DownloadResult.DROPPED, download.await()); remove.join()
        assertFalse(epub(1).exists()); assertEquals(DownloadState.ABSENT, book(1).downloadState)
    }

    @Test fun `removed and wanted again before the delete ran - the file stays`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.setChoice(h.key, 1, Choice.REMOVED, DownloadState.ABSENT)
        h.library.getBook(1)
        h.downloader.deleteAbsent(h.accounts.current()!!, 1) // The late delete.
        assertTrue(epub(1).exists())
        val downloads = cwa.count("GET /opds/download/1/")
        assertEquals(listOf(DownloadResult.READY), h.runDownloads())
        assertEquals(downloads, cwa.count("GET /opds/download/1/"))
    }

    @Test fun `off means off, also for books already waiting`() = runBlocking {
        h.signInAndSync()
        val waiting = h.queue.takeDownloads()
        assertEquals(3, waiting.size)
        setting(AutoDownload.OFF)
        assertTrue(h.dao.books(h.key).all { it.downloadState == DownloadState.ABSENT })
        assertTrue(line() is SyncLine.UpToDate)
        // Even if WorkManager had already started them:
        assertTrue(waiting.map { (k, id) -> h.downloader.download(k, id) }.all { it == DownloadResult.DROPPED })
        assertEquals(0, cwa.count("GET /opds/download"))
        h.library.sync(); assertTrue(h.runDownloads().isEmpty())
        h.library.getBook(3)
        assertEquals(listOf(DownloadResult.READY), h.runDownloads())
        setting(AutoDownload.ALL)
        assertEquals(2, h.runDownloads().size)
    }

    @Test fun `she taps Get book while the setting is being applied - she gets it`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        h.settings.save(h.settings.settings.first().copy(autoDownload = AutoDownload.OFF))
        h.dao.afterBooks = { h.dao.afterBooks = { h.library.getBook(1) } } // Right after the look at the books that counts.
        h.library.applyDownloadSetting()
        assertEquals(DownloadState.WAITING, book(1).downloadState); assertEquals(DownloadState.ABSENT, book(2).downloadState)
        assertEquals(listOf(DownloadResult.READY), h.runDownloads())
    }

    @Test fun `she removes a book while the setting is being applied - it stays away`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads(); setting(AutoDownload.OFF)
        h.settings.save(h.settings.settings.first().copy(autoDownload = AutoDownload.ALL))
        h.dao.afterBooks = { h.dao.afterBooks = { h.library.removeFromDevice(1) } }
        h.library.applyDownloadSetting()
        assertEquals(DownloadState.ABSENT, book(1).downloadState); assertEquals(setOf(2L, 3L), h.queue.takeDownloads().map { it.second }.toSet())
    }

    @Test fun `her tap wins at every moment of applying the setting`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        for (moment in 1..3) { // After the first look at the books, after the second, and after the rules' look at what she finished.
            for ((set, tap) in listOf<Pair<AutoDownload, suspend () -> Unit>>(AutoDownload.OFF to { h.library.getBook(1) }, AutoDownload.ALL to { h.library.removeFromDevice(1) })) {
                h.dao.setChoice(h.key, 1, Choice.NONE, if (set == AutoDownload.OFF) DownloadState.WAITING else DownloadState.ABSENT)
                h.settings.save(h.settings.settings.first().copy(autoDownload = set)); h.queue.takeDownloads()
                when (moment) { 1 -> h.dao.afterBooks = tap; 2 -> h.dao.afterBooks = { h.dao.afterBooks = tap }; 3 -> h.dao.afterFacts = tap }
                h.library.applyDownloadSetting()
                val wanted = set == AutoDownload.OFF
                assertEquals("$set, moment $moment", if (wanted) DownloadState.WAITING else DownloadState.ABSENT, book(1).downloadState)
                assertEquals("$set, moment $moment", wanted, 1L in h.queue.takeDownloads().map { it.second })
            }
        }
    }

    @Test fun `she taps Get book just as a download gives up - it goes on`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        h.settings.save(h.settings.settings.first().copy(autoDownload = AutoDownload.OFF))
        h.dao.beforeLeaveOut = { h.library.getBook(1) }
        assertEquals(DownloadResult.READY, h.downloader.download(h.key, 1))
        assertTrue(epub(1).exists()); assertEquals(DownloadState.READY, book(1).downloadState)
    }

    @Test fun `she removes a book in a download's very last moment - it doesn't arrive`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        h.dao.beforeEnd = { h.dao.setChoice(h.key, 1, Choice.REMOVED, DownloadState.ABSENT) }
        assertEquals(DownloadResult.DROPPED, h.downloader.download(h.key, 1))
        assertFalse(epub(1).exists()); assertEquals(DownloadState.ABSENT, book(1).downloadState)
    }

    @Test fun `she turns automatic downloads off while a book downloads - it's left out, whether it arrives or fails`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        for (answer in listOf(null, MockResponse(404))) {
            val asked = CountDownLatch(1); val release = CountDownLatch(1)
            cwa.override = { if (it.target.startsWith("/opds/download/1/")) { asked.countDown(); release.await(5, TimeUnit.SECONDS); answer } else null }
            val download = async(Dispatchers.IO) { h.downloader.download(h.key, 1, attempt = 3) }
            assertTrue(asked.await(5, TimeUnit.SECONDS)); setting(AutoDownload.OFF); release.countDown(); download.await()
            assertEquals(DownloadState.ABSENT, book(1).downloadState); assertFalse(epub(1).exists()); assertTrue(line() is SyncLine.UpToDate)
            setting(AutoDownload.ALL); h.queue.takeDownloads()
        }
    }

    @Test fun `the app closed before a removed book's file was deleted - the next sync does it`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.setChoice(h.key, 1, Choice.REMOVED, DownloadState.ABSENT)
        h.library.sync()
        assertFalse(epub(1).exists()); assertTrue(epub(2).exists())
    }

    @Test fun `the setting never removes a book that's here`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        setting(AutoDownload.OFF); h.library.sync()
        assertTrue(h.dao.books(h.key).all { it.downloadState == DownloadState.READY }); assertTrue(epub(1).exists())
    }

    @Test fun `my series brings the next book of a series she has, and nothing else`() = runBlocking {
        h.library.signIn(cwa.url, "dev", "pw") // Signing in starts on All.
        h.settings.save(Settings(autoDownload = AutoDownload.MY_SERIES))
        h.library.sync()
        assertTrue(h.runDownloads().isEmpty())
        h.library.getBook(1); h.runDownloads()
        cwa.add(FakeCwa.Book(4, "Third", index = 3.0), FakeCwa.Book(5, "Other"))
        cwa.series[7] = "The Saga" to listOf(1, 2, 4)
        h.library.sync(); h.runDownloads()
        assertEquals(setOf(1L, 2L, 4L), h.dao.books(h.key).filter { it.downloadState == DownloadState.READY }.map { it.bookId }.toSet())
    }

    @Test fun `what she read before removing a book still reaches the server`() = runBlocking {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith("/kosync")) MockResponse(503) else null }
        h.runDownloads() // Downloaded, but never hydrated.
        h.dao.upsertState((h.dao.state(h.key, 1) ?: codes.noli.sniffreader.data.local.ReadingStateEntity(h.key, 1))
            .copy(locatorJson = "{}", spineIndex = 2, totalProgression = 0.5, status = ReadStatus.READING, dirty = true, localRevision = 1))
        h.dao.upsertState(codes.noli.sniffreader.data.local.ReadingStateEntity(h.key, 2, status = ReadStatus.FINISHED, totalProgression = 1.0, dirty = true, markPending = true, localRevision = 1))
        h.library.removeFromDevice(1); h.library.removeFromDevice(2)
        cwa.override = { null }
        h.library.sync()
        assertTrue(h.dao.state(h.key, 1)!!.hydrated && h.dao.state(h.key, 2)!!.hydrated) // Removed books are asked about too.
        assertEquals(PushResult.SENT, h.progress.push(h.key, 1)); assertEquals(PushResult.SENT, h.progress.push(h.key, 2))
        assertEquals(setOf("/body/DocFragment[2]", "/body/DocFragment[3]"), cwa.progress.values.map { it.getString("progress") }.toSet())
    }

    @Test fun `signing out forgets the choices and the setting`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.library.removeFromDevice(1); setting(AutoDownload.OFF)
        h.library.signOut()
        assertEquals(AutoDownload.ALL, h.settings.autoDownload())
        h.signInAndSync()
        assertEquals(3, h.runDownloads().count { it == DownloadResult.READY })
    }

    @Test fun `a cancelled sync leaves the line as it was and may start again at once`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val asked = CompletableDeferred<Unit>()
        cwa.override = { asked.complete(Unit); Thread.sleep(500); null }
        val before = line()
        val sync = launch(Dispatchers.IO) { h.library.sync() }
        asked.await(); sync.cancelAndJoin()
        assertEquals(before, line())
        cwa.override = { null }
        val requests = cwa.requests.size
        h.library.syncIfStale()
        assertTrue(cwa.requests.size > requests)
    }

    @Test fun `a refusal of the old password doesn't fail a book after she signed in again`() = runBlocking {
        h.signInAndSync(); h.queue.takeDownloads()
        val asked = CountDownLatch(1); val release = CountDownLatch(1)
        cwa.override = { if (it.target.startsWith("/opds/download/1/") && asked.count > 0) { asked.countDown(); release.await(5, TimeUnit.SECONDS); MockResponse(401) } else null }
        val old = async(Dispatchers.IO) { h.downloader.download(h.key, 1) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        cwa.users["dev"] = "changed"; h.library.signIn(cwa.url, "dev", "changed")
        release.countDown()
        assertEquals(DownloadResult.RETRY, old.await())
        assertEquals(DownloadState.WAITING, book(1).downloadState); assertFalse(line() == SyncLine.SignInAgain)
    }

    @Test fun `the databases of earlier versions upgrade and keep her place`() {
        val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SniffDb::class.java)
        helper.createDatabase("upgrade", 1).use { db ->
            db.execSQL("INSERT INTO books (accountKey, bookId, uuid, title, sortTitle, authors, addedAt, detailsAt, partialMd5, epubFile, downloadState) VALUES ('a', 1, 'u', 'T', 't', 'A', 5, 99, 'md5', '/x', 'READY')")
            db.execSQL("INSERT INTO reading_state (accountKey, bookId, locatorJson, totalProgression, status, dirty, markPending, localRevision, hydrated) VALUES ('a', 1, '{}', 0.4, 'READING', 1, 0, 7, 1)")
        }
        helper.runMigrationsAndValidate("upgrade", 2, true).close()
        helper.runMigrationsAndValidate("upgrade", 3, true).close()
        helper.runMigrationsAndValidate("upgrade", 4, true).close()
        helper.runMigrationsAndValidate("upgrade", 5, true).close()
        helper.runMigrationsAndValidate("upgrade", 6, true).close()
        helper.runMigrationsAndValidate("upgrade", 7, true).close()
        helper.runMigrationsAndValidate("upgrade", 8, true).close()
        helper.runMigrationsAndValidate("upgrade", 9, true).use { db ->
            db.query("SELECT fileSize, partialMd5, textMd5 FROM books").use { c -> c.moveToFirst(); assertTrue(c.isNull(0)); assertEquals("md5", c.getString(1)); assertTrue(c.isNull(2)) }
            db.query("SELECT choice, lastSpineIndex, downloadState, tags, ownGenres, detailsAt FROM books").use { c ->
                c.moveToFirst(); assertEquals("NONE", c.getString(0)); assertTrue(c.isNull(1)); assertEquals("READY", c.getString(2)); assertEquals("", c.getString(3)); assertTrue(c.isNull(4))
                assertTrue(c.isNull(5)) // So the next sync gets the tags.
            }
            db.query("SELECT locatorJson, totalProgression, dirty, localRevision, spineIndex FROM reading_state").use { c ->
                c.moveToFirst(); assertEquals("{}", c.getString(0)); assertEquals(0.4, c.getDouble(1), 0.0); assertEquals(1, c.getInt(2)); assertEquals(7, c.getInt(3)); assertTrue(c.isNull(4))
            }
        }
        helper.runMigrationsAndValidate("upgrade", 10, true).use { db ->
            db.execSQL("INSERT INTO heard VALUES ('a', 'r', 'text', 2, 1, X'')")
            db.execSQL("""INSERT INTO recordings (accountKey, itemId, bookId, title, authors, narrators, genres, seconds, chapters, files, addedAt, updatedAt, readAt, separated, audio, choice, proof, proofOf)
                VALUES ('a', 'r', 1, 'T', 'A', 'N', '', 90, '', '', 5, 5, 5, 0, 'READY', 'WANTED', 'PROVEN', 'text')""")
        }
        helper.runMigrationsAndValidate("upgrade", 11, true).use { db ->
            db.query("SELECT analysisMode, analysisRevision, piece, totalProgression, choice FROM recordings JOIN heard USING(accountKey, itemId) JOIN reading_state USING(accountKey, bookId)").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("AUTO", c.getString(0)); assertEquals(0L, c.getLong(1))
                assertEquals(2, c.getInt(2)); assertEquals(.4, c.getDouble(3), 0.0); assertEquals("WANTED", c.getString(4))
            }
        }
    }

    @Test fun `older files get their spine count at the next sync`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        h.dao.upsertBooks(listOf(book(1).copy(lastSpineIndex = null)))
        h.library.sync()
        assertEquals(3, book(1).lastSpineIndex); assertNull(book(1).seriesId?.takeIf { it != 7L })
    }
}
