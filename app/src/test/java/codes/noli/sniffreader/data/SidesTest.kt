package codes.noli.sniffreader.data

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch

/** Books, audiobooks, or both: each comes and goes on its own, and nothing of the other gets lost. */
@RunWith(AndroidJUnit4::class)
class SidesTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0), FakeCwa.Book(2, "Second", index = 2.0))
        series[7] = "The Salt" to listOf(1, 2)
    }
    private val h = Harness(cwa)
    private val abs = h.abs.apply { add(FakeAbs.Item("one", "First", series = "Salt", number = "1", genres = listOf("Horror")), FakeAbs.Item("solo", "Alone", series = "Lone", number = "4")) }

    @After fun close() = h.close()

    private suspend fun library() = h.library.library.first { it.books != null }
    private suspend fun book(title: String) = library().books!!.firstOrNull { it.title == title }
    private suspend fun titles() = library().books!!.map { it.title }.toSet()
    private suspend fun key() = h.accounts.current()!!.key
    private suspend fun hear(id: String, at: Double) { h.listening.heard(id, at, h.begin(id)) }
    /** Everything she can do with books that are only audio. */
    private suspend fun live() {
        hear("one", 120.0); hear("solo", 300.0)
        val first = book("First")!!.bookId; val alone = book("Alone")!!.bookId
        val beach = h.collections.create("Beach")!!; h.collections.setBook(beach, first, true); h.collections.setBook(beach, alone, true); h.collections.create("Empty")
        h.details.setGenre(first, "Poetry", true); h.details.setSeries(first, "Mine", 9.0)
        h.audio.setAudio(key(), "one", DownloadState.READY)
    }
    /** [series]: also the one she chose. Once the Calibre server has taken it over, it's that server's, and goes with it. */
    private suspend fun assertHers(series: Boolean = true) {
        val title = "First"
        val b = book(title)!!
        assertEquals(120.0, h.heard("one").seconds!!, 0.0); assertEquals(300.0, h.heard("solo").seconds!!, 0.0)
        assertEquals(listOf("Beach"), b.collections); assertEquals(listOf("Beach"), book("Alone")!!.collections)
        assertTrue("Poetry" in b.genres); if (series) { assertEquals("Mine", b.seriesName); assertEquals(9.0, b.seriesIndex!!, 0.0) }
        assertEquals(DownloadState.READY, h.audio.recording(key(), "one")!!.audio)
    }

    @Test fun `only audiobooks is a whole library`() = runBlocking {
        h.settings.update { it.copy(openLibrary = true) }
        assertEquals(SyncResult.OK, h.addAudiobooks())
        val l = library(); assertTrue(l.audioOnly); assertEquals(setOf("First", "Alone"), titles()); assertTrue(l.line is SyncLine.UpToDate); assertFalse(l.unsent)
        assertTrue(key().startsWith("audio|")); assertFalse(h.accounts.current()!!.hasServer)
        live(); assertHers(); assertFalse(library().unsent); assertTrue(h.queue.changes.isEmpty()) // There's no Calibre server to tell.
        assertEquals(0, cwa.requests.size)
        assertTrue(h.queue.lookups > 0)
        // What the line says, and what a tap on it does.
        abs.override = { MockResponse(503) }; h.library.syncNow(); assertEquals(SyncLine.Offline, library().line); abs.override = { null }; h.library.retryIfOffline(); assertTrue(library().line is SyncLine.UpToDate)
        abs.users["dev"] = "new"; abs.expire(); abs.expireRefresh(); h.library.syncNow(); assertEquals(SyncLine.SignInAgain, library().line)
    }

    @Test fun `books from a server are added, and everything stays`() = runBlocking {
        h.addAudiobooks(); live(); val key = key()
        h.signInAndSync(); h.recordings.sync()
        assertEquals(key, key()); assertEquals(setOf("First", "Second", "Alone"), titles())
        assertHers(); assertEquals(1L, book("First")!!.bookId); assertEquals("one", book("First")!!.audio!!.itemId); assertFalse(library().audioOnly)
        h.library.sync(); h.library.sendChanges(h.accounts.current()!!); assertHers()
        assertEquals(listOf(1L), cwa.shelf("Beach").single().books)
    }

    @Test fun `books from a folder are added, and everything stays`() = runBlocking {
        h.addAudiobooks(); live(); val key = key()
        for (t in listOf("First", "Second")) h.folder.put("$t.epub", epub(t))
        assertTrue(h.library.useFolder("tree:Books")); h.library.sync()
        assertEquals(key, key()); assertEquals(setOf("First", "Second", "Alone"), titles()); assertHers(); assertTrue(book("First")!!.hasText)
    }

    private suspend fun bothAndHers() { h.addAudiobooks(); live(); h.signInAndSync(); h.runDownloads(); h.library.sync(); assertHers() }

    @Test fun `signing out of the books leaves the audiobooks with everything of hers`() = runBlocking {
        bothAndHers(); val key = key()
        val only = h.collections.create("Just books")!!; h.collections.setBook(only, 2, true); h.library.sync()
        cwa.addShelf(FakeCwa.Shelf("someone", "Family", public = true, books = mutableListOf(1L))); h.library.sync()
        h.library.signOut()
        assertEquals(key, key()); assertTrue(library().audioOnly); assertEquals(setOf("First", "Alone"), titles()); assertHers(series = false)
        assertFalse(book("First")!!.hasText); assertEquals(listOf("Beach"), library().collections.map { it.name })
        assertEquals("Lone", book("Alone")!!.seriesName); assertTrue(h.db.library().series(key).all { it.seriesId < 0 })
        assertEquals(1, h.queue.cancelledBooks); assertFalse(h.accounts.isCleaning())
        assertTrue(h.root.walk().none { it.extension == "epub" }); assertFalse(library().unsent)
        // Another sync brings nothing back.
        h.library.sync(); assertEquals(setOf("First", "Alone"), titles())
    }

    @Test fun `a series the server hasn't taken over yet stays hers`() = runBlocking {
        cwa.editors = emptySet(); bothAndHers(); h.library.signOut(); assertHers()
    }

    @Test fun `another server with the same numbers later takes nothing away`() = runBlocking {
        bothAndHers(); h.library.signOut()
        // The new one uses the same numbers for other things.
        cwa.shelves.clear(); cwa.addShelf(FakeCwa.Shelf("her", "Something else", books = mutableListOf(2L))); cwa.series[7] = "Another series" to listOf(2)
        h.signInAndSync("her", "pw2")
        assertHers(series = false); assertEquals("Lone", book("Alone")!!.seriesName); assertEquals("Another series", book("Second")!!.seriesName)
        assertEquals(setOf("Beach", "Something else"), library().collections.map { it.name }.toSet()); h.library.sync(); assertHers(series = false)
    }

    @Test fun `the same server again, and then a folder`() = runBlocking {
        bothAndHers(); h.library.signOut(); h.signInAndSync(); h.library.sync(); assertHers(series = false); assertEquals(1L, book("First")!!.bookId); assertEquals(1, cwa.shelf("Beach").size)
        for (t in listOf("First", "Third")) h.folder.put("$t.epub", epub(t))
        h.library.useFolder("tree:Books"); h.library.sync()
        assertEquals(setOf("First", "Third", "Alone"), titles()); assertHers(series = false)
    }

    @Test fun `signing out of the books, cut short after each step`() = runBlocking {
        bothAndHers(); h.voice.on = "one"
        h.accounts.clearBooks() // And the app dies.
        assertEquals(setOf("First", "Second", "Alone"), titles()); h.library.sync()
        assertEquals(setOf("First", "Alone"), titles()); assertHers(series = false); assertEquals(listOf<String?>("one"), h.voice.silenced)
        // This time only the files were left.
        h.signInAndSync(); h.runDownloads(); h.accounts.clearBooks(); h.recordings.withoutBooks(key()) { h.collections.forgetServer(key()) }
        assertTrue(h.root.walk().any { it.extension == "epub" }); h.library.sync(); assertTrue(h.root.walk().none { it.extension == "epub" }); assertHers(series = false)
        // And this time she adds books again before anything was cleaned up.
        h.signInAndSync(); h.accounts.clearBooks(); h.signInAndSync("her", "pw2"); assertHers(series = false); assertFalse(h.accounts.isCleaning())
        assertNull(h.dao.state(key(), 2)?.locatorJson)
    }

    @Test fun `an empty collection she makes stays when nothing has to be cleaned up`() = runBlocking {
        h.addAudiobooks(); h.collections.create("For later"); h.library.sync(); h.library.syncNow(); assertEquals(listOf("For later"), library().collections.map { it.name })
    }

    @Test fun `signing out of the audiobooks, cut short, and then someone else signs in`() = runBlocking {
        h.signInAndSync(); h.addAudiobooks(); hear("one", 120.0); hear("solo", 300.0); assertTrue(h.heard("one").dirty)
        h.absAccounts.clear() // And the app dies.
        h.addAudiobooks("her", "pw2")
        assertNull(h.heard("one").seconds); assertNull(h.heard("solo").seconds); assertTrue(abs.places.isEmpty()); assertFalse(h.absAccounts.isCleaning())
        // Without anyone else, the next start does it.
        hear("solo", 50.0); h.absAccounts.clear(); h.library.sync(); assertEquals(setOf("First", "Second"), titles())
    }

    @Test fun `a sign-out of everything, cut short, and then someone else listens`() = runBlocking {
        h.addAudiobooks(); live(); h.accounts.clear() // And the app dies.
        assertTrue(h.accounts.session.first() is Session.SignedOut)
        h.addAudiobooks("her", "pw2"); assertNull(h.heard("one").seconds); assertTrue(library().collections.isEmpty()); assertEquals(setOf("First", "Alone"), titles())
    }

    @Test fun `another account's audiobooks don't come by themselves`() = runBlocking {
        bothAndHers(); val all = codes.noli.sniffreader.domain.AutoAudio.ALL; h.settings.update { it.copy(listening = it.listening.copy(auto = all)) }
        h.addAudiobooks(); assertEquals(all, h.settings.listening().auto) // The same one again.
        h.addAudiobooks("her", "pw2"); assertEquals(codes.noli.sniffreader.domain.AutoAudio.OFF, h.settings.listening().auto)
        // Cut short in the middle of it, the next start finishes it.
        h.settings.update { it.copy(listening = it.listening.copy(auto = all)) }; h.absAccounts.clear(); h.library.sync(); assertEquals(codes.noli.sniffreader.domain.AutoAudio.OFF, h.settings.listening().auto)
    }

    @Test fun `the last side that goes ends the library`() = runBlocking {
        bothAndHers(); h.library.signOut(); h.library.removeAudiobooks()
        assertTrue(h.accounts.session.first() is Session.SignedOut); assertTrue(h.db.library().collections("audio|").isEmpty()); assertTrue(h.accountData.data.first().asMap().isEmpty())
        val before = h.addAudiobooks().let { key() }; h.library.removeAudiobooks(); h.addAudiobooks(); assertNotEquals(before, key())
    }

    @Test fun `another account typed into Sign in again changes only its side`() = runBlocking {
        bothAndHers(); h.signInAndSync("her", "pw2"); assertHers(series = false); assertEquals("her", h.accounts.current()!!.username)
        h.library.signOut(); h.addAudiobooks("her", "pw2") // Only audiobooks: then all of it is someone else's.
        assertNull(h.heard("one").seconds); assertTrue(library().collections.isEmpty())
    }

    @Test fun `a wrong password changes nothing, on either side`() = runBlocking {
        h.addAudiobooks(); live()
        assertTrue(runCatching { h.library.signIn(cwa.url, "dev", "no") }.exceptionOrNull() is ServerException.Unauthorized); assertHers(); assertTrue(library().audioOnly)
        assertTrue(runCatching { h.addAudiobooks("her", "no") }.exceptionOrNull() is ServerException.Unauthorized); assertHers()
    }

    @Test fun `adding books cuts off no sync of the audiobooks, and leaving them loses no place`() = runBlocking {
        h.addAudiobooks(); hear("one", 120.0)
        val asked = CountDownLatch(1); val go = CountDownLatch(1)
        abs.override = { if (it.target == "/api/libraries") { asked.countDown(); go.await() }; null }
        val running = CoroutineScope(Dispatchers.IO).async { h.recordings.sync() }; asked.await()
        h.library.signIn(cwa.url, "dev", "pw"); go.countDown(); assertEquals(SyncResult.OK, running.await())
        h.library.signOut(); assertEquals(PushResult.SENT, h.listening.push(key(), "one")); assertEquals(120.0, abs.place("one")!!.seconds, 0.0)
    }

    @Test fun `an open book is let go when she signs out of the books`() = runBlocking {
        h.signInAndSync(); h.runDownloads(); h.addAudiobooks()
        val open = h.progress.open(2, CoroutineScope(Dispatchers.Default))!!
        h.library.signOut(); assertTrue(open.isRetired); open.close(); assertNull(h.dao.book(key(), 2))
    }

    /** 1.0 saved no key. */
    private suspend fun likeBefore() = h.accountData.edit { it.remove(LibraryPrefs.KEY); it.remove(LibraryPrefs.ID) }

    @Test fun `an update from 1_0 keeps its key, also when its server is gone later`() = runBlocking {
        h.signInAndSync(); h.runDownloads(); h.progress.markFinished(2, 5); val key = key(); val files = h.root.walk().filter { it.extension == "epub" }.map { it.path }.toSet()
        likeBefore(); assertEquals(key, key()); assertEquals(h.key, key)
        h.library.sync(); assertEquals(files, h.root.walk().filter { it.extension == "epub" }.map { it.path }.toSet()); assertEquals(ReadStatus.FINISHED, book("Second")!!.status)
        h.addAudiobooks(); assertEquals(key, key()); hear("one", 120.0); hear("solo", 300.0)
        h.library.signOut(); assertEquals(key, key()); assertEquals(120.0, h.heard("one").seconds!!, 0.0); assertEquals(setOf("First", "Alone"), titles())
        h.signInAndSync("her", "pw2"); assertEquals(key, key()); assertNotNull(book("Second")); assertEquals(ReadStatus.NOT_STARTED, book("Second")!!.status)
    }

    @Test fun `an update from 1_0 with a folder`() = runBlocking {
        for (t in listOf("First", "Second")) h.folder.put("$t.epub", epub(t))
        h.library.useFolder("tree:Books"); h.library.sync(); h.progress.markFinished(book("Second")!!.bookId, 5); val key = key(); likeBefore()
        assertEquals(key, key()); h.addAudiobooks(); h.library.useFolder("tree:Books"); h.library.sync(); assertEquals(key, key()); assertEquals(ReadStatus.FINISHED, book("Second")!!.status)
        h.library.signOut(); assertEquals(setOf("First", "Alone"), titles())
    }
}
