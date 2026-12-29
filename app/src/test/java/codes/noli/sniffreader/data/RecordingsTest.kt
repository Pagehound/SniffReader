package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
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

/** One library out of two servers. */
@RunWith(AndroidJUnit4::class)
class RecordingsTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0), FakeCwa.Book(2, "Second", index = 2.0), FakeCwa.Book(4, "The Loner"))
        series[7] = "The Salt" to listOf(1, 2)
    }
    private val h = Harness(cwa)
    private val abs = h.abs.apply {
        add(FakeAbs.Item("one", "First: A Novel", series = "Salt Trilogy", number = "1"), FakeAbs.Item("three", "Third", series = "Salt Trilogy", number = "3", genres = listOf("Fantasy")), FakeAbs.Item("solo", "Alone", author = "Bo Other", narrator = "Zed Reader"))
    }

    @After fun close() = h.close()

    private suspend fun library() = h.library.library.first { it.books != null }
    private suspend fun books() = library().books!!.associateBy { it.title }
    private suspend fun both() { h.signInAndSync(); assertEquals(SyncResult.OK, h.addAudiobooks()) }
    private fun LibraryBook?.id() = this!!.bookId

    @Test fun `an ebook and its recording are one book, and the others join the library`() = runBlocking {
        both()
        val b = books()
        assertEquals(setOf("First", "Second", "The Loner", "Third", "Alone"), b.keys)
        assertEquals("one", b["First"]!!.audio!!.itemId); assertTrue(b["First"]!!.hasText)
        val third = b["Third"]!!
        assertFalse(third.hasText); assertTrue(third.bookId < 0); assertTrue(third.away); assertEquals(3.0, third.seriesIndex!!, 0.0)
        // The other server calls the series something else. It's the same shelf.
        assertEquals("The Salt", third.seriesName); assertEquals(b["First"]!!.seriesId, third.seriesId)
        assertEquals(listOf("Fantasy"), third.genres.filter { it == "Fantasy" })
        val shelf = SeriesRules.shelves(b.values.toList(), emptyMap()).single()
        assertEquals(listOf("First", "Second", "Third"), shelf.books.map { it.title })
        assertEquals(listOf("Zed Reader"), b["Alone"]!!.audio!!.narrators)
    }

    @Test fun `an ebook without a series or genres takes them from its audiobook`() = runBlocking {
        abs.items.clear(); abs.add(FakeAbs.Item("l", "The Loner", series = "Alone Trilogy", number = "2", genres = listOf("Fantasy")), FakeAbs.Item("m", "More", series = "Alone Trilogy", number = "3"))
        both(); val b = books()["The Loner"]!!
        assertTrue(b.hasText); assertEquals("Alone Trilogy", b.seriesName); assertEquals(2.0, b.seriesIndex!!, 0.0); assertEquals(listOf("Fantasy"), b.genres)
        assertEquals(books()["More"]!!.seriesId, b.seriesId)
        assertEquals(b.seriesId, h.db.library().downloadFacts(h.key, h.db.library().books(h.key)).single { it.bookId == 4L }.seriesId)
        assertFalse(library().unsent); assertTrue(cwa.edits.none { it.startsWith("4 ") }) // It's only shown. The server isn't told.
        // Out of it, and the genre off: that stays so, and doesn't wait to be sent.
        h.details.setSeries(4, null); h.details.setGenre(4, "Fantasy", on = false); h.library.sync(); h.library.sync()
        books()["The Loner"]!!.let { assertNull(it.seriesName); assertEquals(emptyList<String>(), it.genres) }
        assertFalse(library().unsent); assertTrue(cwa.edits.none { it.startsWith("4 ") })
    }

    @Test fun `another sync changes nothing, and asks for no details`() = runBlocking {
        both(); val before = h.db.library().books(h.key); val asked = abs.count("POST /api/items/batch")
        assertEquals(SyncResult.OK, h.recordings.sync()); h.library.sync(); h.recordings.sync()
        assertEquals(before.map { it.bookId to it.seriesId }, h.db.library().books(h.key).map { it.bookId to it.seriesId })
        assertEquals(asked, abs.count("POST /api/items/batch"))
    }

    @Test fun `audiobooks first, then the library`() = runBlocking {
        cwa.books.remove(1L)
        both(); val alone = books()["First: A Novel"].id()
        h.collections.create("Beach").let { h.collections.setBook(it!!, alone, true) }
        h.details.setGenre(alone, "Horror", true)
        cwa.add(FakeCwa.Book(1, "First", index = 1.0))
        h.library.sync()
        val b = books()["First"]!!
        assertEquals("one", b.audio!!.itemId); assertEquals(1L, b.bookId); assertNull(books()["First: A Novel"])
        // What she had done with it came along, and the server hears of it.
        assertEquals(listOf("Beach"), b.collections); assertTrue("Horror" in b.genres)
        h.library.sync()
        assertEquals(listOf(1L), cwa.shelf("Beach").single().books)
        assertEquals(listOf("Beach"), books()["First"]!!.collections)
    }

    @Test fun `an ebook that goes leaves its recording behind, with everything of hers`() = runBlocking {
        both()
        h.collections.create("Beach").let { h.collections.setBook(it!!, 1, true) }; h.library.sendChanges(h.accounts.current()!!)
        h.details.setGenre(1, "Horror", true)
        cwa.books.remove(1L); cwa.series[7] = "The Salt" to listOf(2)
        h.library.sync()
        val b = books()["First: A Novel"]!!
        assertFalse(b.hasText); assertTrue(b.bookId < 0); assertEquals(listOf("Beach"), b.collections); assertTrue("Horror" in b.genres); assertEquals("The Salt", b.seriesName)
        h.library.sync(); h.library.sendChanges(h.accounts.current()!!)
        assertEquals(listOf("Beach"), books()["First: A Novel"]!!.collections)
        assertFalse(library().unsent)
        // And back again, under a new number of its own.
        cwa.add(FakeCwa.Book(9, "First", index = 1.0)); h.library.sync()
        assertEquals(9L, books()["First"].id()); assertEquals("one", books()["First"]!!.audio!!.itemId)
    }

    @Test fun `heard to the end, and its ebook turns up later`() = runBlocking {
        for (finishes in listOf(false, true)) {
            h.settings.update { it.copy(listening = it.listening.copy(finishes = finishes)) }
            if (!finishes) both()
            val title = if (finishes) "Third" else "Alone"; val item = if (finishes) "three" else "solo"
            h.listening.heard(item, 995.0, h.begin(item)); assertEquals(ReadStatus.FINISHED, books()[title]!!.status)
            cwa.add(FakeCwa.Book(if (finishes) 21 else 20, title, author = if (finishes) "Ann Author" else "Bo Other")); h.library.sync()
            val b = books()[title]!!; assertTrue(b.hasText); assertEquals(item, b.audio!!.itemId)
            assertEquals(if (finishes) ReadStatus.FINISHED else ReadStatus.NOT_STARTED, h.db.library().state(h.key, b.bookId)?.status ?: ReadStatus.NOT_STARTED)
        }
    }

    @Test fun `one she has just started isn't moved to its ebook`() = runBlocking {
        both(); val id = books()["Alone"].id(); cwa.add(FakeCwa.Book(20, "Alone", author = "Bo Other"))
        // Looked at before, it was silent. By the time it would be moved, it plays.
        h.dao.afterBooks = null; var looks = 0; h.voice.asked = { if (Thread.currentThread().stackTrace.any { "join" in it.methodName }) { looks++; h.voice.on = "solo" } }
        h.library.sync(); assertTrue(looks > 0); assertEquals(id, h.recording("solo").bookId)
        h.voice.asked = {}; h.voice.on = null; h.library.sync(); assertEquals(20L, h.recording("solo").bookId)
    }

    @Test fun `a cover that never comes doesn't keep her places away`() = runBlocking {
        both(); abs.elsewhere("solo", 300.0); abs.items.replaceAll { _, i -> i.copy(updatedAt = 2) }
        abs.lose = { it.target.contains("/cover") }
        abs.requests.clear(); assertEquals(SyncResult.OK, h.recordings.sync()); assertEquals(300.0, h.heard("solo").seconds!!, 0.0)
        assertEquals(1, abs.requests.filter { "/cover" in it }.distinct().size) // After the first one the others wait.
    }

    @Test fun `separated by two quick taps, it's one book`() = runBlocking {
        both(); kotlinx.coroutines.coroutineScope { repeat(3) { launch(Dispatchers.IO) { h.recordings.separate(1) } } }
        assertEquals(1, h.db.library().books(h.key).count { it.title == "First: A Novel" })
    }

    @Test fun `finished on her phone while its ebook is being found`() = runBlocking {
        both(); cwa.add(FakeCwa.Book(20, "Alone", author = "Bo Other")); abs.elsewhere("solo", 1000.0, finished = true)
        // The server is asked about a recording that's still a book of its own. By the time it answers, it isn't.
        abs.override = { r -> if (r.method == "GET" && r.target.endsWith("/progress/solo")) { abs.override = { null }; runBlocking { h.library.sync() } }; null }
        h.listening.ask("solo"); assertEquals(20L, h.recording("solo").bookId)
        assertEquals(ReadStatus.FINISHED, h.heard("solo").status); assertEquals(ReadStatus.FINISHED, h.db.library().state(h.key, 20)!!.status)
    }

    @Test fun `gone from the server at the moment she starts it`() = runBlocking {
        both(); abs.items.remove("solo"); h.voice.asked = { if (Thread.currentThread().stackTrace.any { "Recordings\$remove" in it.className || it.className.endsWith("Recordings") && "remove" in it.methodName }) h.voice.looks++; if (h.voice.looks == 2) h.voice.on = "solo" }
        h.recordings.sync(); assertEquals("solo", h.recording("solo").itemId); assertNotNull(books()["Alone"])
        h.voice.asked = {}; h.voice.on = null; h.recordings.sync(); assertNull(books()["Alone"])
    }

    @Test fun `ids of its own are never used again`() = runBlocking {
        both(); val old = books()["Alone"].id()
        abs.items.remove("solo"); h.recordings.sync(); assertNull(books()["Alone"])
        abs.add(FakeAbs.Item("solo2", "Alone", author = "Bo Other")); h.recordings.sync()
        assertTrue(books()["Alone"].id() < old)
    }

    @Test fun `the Calibre server never hears of a book that's only audio`() = runBlocking {
        both(); val id = books()["Alone"].id()
        h.collections.create("Beach").let { h.collections.setBook(it!!, id, true) }
        h.details.setGenre(id, "Horror", true); h.details.setSeries(id, "The Salt", 9.0)
        val edits = cwa.edits.size
        h.library.sync(); h.library.sendChanges(h.accounts.current()!!); h.library.sync()
        assertEquals(edits, cwa.edits.size); assertTrue(cwa.requests.none { "/$id" in it })
        val b = books()["Alone"]!!
        assertEquals(listOf("Beach"), b.collections); assertTrue("Horror" in b.genres); assertEquals("The Salt", b.seriesName); assertEquals(9.0, b.seriesIndex!!, 0.0)
        assertFalse(library().unsent)
    }

    @Test fun `a server without its disk takes nothing away`() = runBlocking {
        both()
        for (i in abs.items.values.toList()) abs.add(i.copy(missing = true))
        assertEquals(SyncResult.FAILED, h.recordings.sync()); assertEquals(5, books().size)
        // One that's missing alone stays too: it's still listed.
        abs.add(FakeAbs.Item("one", "First: A Novel"), FakeAbs.Item("three", "Third")); assertEquals(SyncResult.OK, h.recordings.sync())
        assertNotNull(books()["Alone"])
        abs.items.clear(); assertEquals(SyncResult.FAILED, h.recordings.sync()); assertEquals(5, books().size)
    }

    @Test fun `one that's gone is gone, unless the voice is on it`() = runBlocking {
        both(); h.voice.on = "solo"; abs.items.remove("solo"); abs.items.remove("one")
        h.recordings.sync()
        assertNotNull(books()["Alone"]); assertNull(books()["First"]!!.audio)
        h.voice.on = null; h.recordings.sync(); assertNull(books()["Alone"])
    }

    @Test fun `trouble on either server is its own`() = runBlocking {
        both()
        abs.override = { MockResponse(500) }
        assertEquals(SyncResult.FAILED, h.recordings.sync()); assertEquals(SyncResult.OK, h.library.sync())
        assertTrue(library().line is SyncLine.UpToDate || library().line is SyncLine.Downloading)
        assertEquals("FAILED", library().audio.lastResult)
        abs.override = { null }; cwa.override = { MockResponse(500) }
        assertEquals(SyncResult.OK, h.recordings.sync()); assertEquals("OK", library().audio.lastResult)
    }

    @Test fun `separated it stays separate, until it's a new sign-in`() = runBlocking {
        both(); h.voice.on = "one"
        h.recordings.separate(1)
        assertEquals(listOf<String?>("one"), h.voice.silenced)
        assertNull(books()["First"]!!.audio); assertFalse(books()["First: A Novel"]!!.hasText)
        h.library.sync(); h.recordings.sync(); assertNull(books()["First"]!!.audio)
        h.library.removeAudiobooks(); h.addAudiobooks(); assertEquals("one", books()["First"]!!.audio!!.itemId)
    }

    @Test fun `an open book is left alone until it's closed`() = runBlocking {
        h.signInAndSync(); h.runDownloads()
        val open = h.progress.open(1, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))!!
        h.addAudiobooks(); assertNull(books()["First"]!!.audio)
        open.close(); h.recordings.sync(); assertEquals("one", books()["First"]!!.audio!!.itemId)
    }

    @Test fun `heard to the end before its ebook came, it's a book she has finished`() = runBlocking {
        cwa.books.remove(1L); abs.elsewhere("one", 1000.0, finished = true)
        both(); assertEquals(ReadStatus.FINISHED, books()["First: A Novel"]!!.status)
        cwa.add(FakeCwa.Book(1, "First", index = 1.0)); h.library.sync()
        assertEquals(ReadStatus.FINISHED, books()["First"]!!.status)
        // No place of her own, so whatever the Calibre server says still counts.
        assertNull(h.dao.state(h.key, 1)!!.locatorJson)
    }

    @Test fun `an ebook she has read stays read as an audiobook`() = runBlocking {
        both(); h.dao.saveState(ReadingStateEntity(h.key, 1, status = ReadStatus.FINISHED, totalProgression = 1.0))
        cwa.books.remove(1L); h.library.sync()
        assertEquals(ReadStatus.FINISHED, books()["First: A Novel"]!!.status)
    }

    @Test fun `signing out takes the audiobooks and leaves the ebooks`() = runBlocking {
        both(); h.collections.create("Beach").let { h.collections.setBook(it!!, books()["Alone"].id(), true) }
        val wiped = h.sounds.wiped
        h.library.removeAudiobooks()
        assertEquals(setOf("First", "Second", "The Loner"), books().keys); assertNull(books()["First"]!!.audio)
        assertEquals(listOf("Beach"), library().collections.map { it.name }); assertEquals(0, library().collections.single().books.size)
        assertEquals(wiped + 1, h.sounds.wiped); assertNull(h.absAccounts.current()); assertTrue(h.db.library().series(h.key).none { it.seriesId < 0 })
        assertEquals(SyncResult.SIGNED_OUT, h.recordings.sync())
    }

    @Test fun `someone else's audiobooks replace hers`() = runBlocking {
        both(); abs.elsewhere("solo", 500.0); h.recordings.sync(); assertEquals(500.0, h.heard("solo").seconds!!, 0.0)
        abs.users["her"] = "pw2"; h.addAudiobooks("her", "pw2")
        assertNull(h.heard("solo").seconds); assertEquals(5, books().size)
        // The same account again keeps everything.
        val id = books()["Alone"].id(); h.addAudiobooks("her", "pw2"); assertEquals(id, books()["Alone"].id())
    }

    @Test fun `with a folder instead of a server`() = runBlocking {
        for (t in listOf("First", "Second")) h.folder.put("$t.epub", epub(t))
        assertTrue(h.library.useFolder("tree:Books")); h.library.sync()
        assertEquals(SyncResult.OK, h.addAudiobooks())
        assertEquals(setOf("First", "Second", "Third", "Alone"), books().keys)
        h.library.syncNow(); assertEquals(setOf("First", "Second", "Third", "Alone"), books().keys)
        // Its file goes, and comes back.
        val id = books()["First"].id(); h.folder.file("First.epub").delete(); h.library.syncNow()
        assertTrue(books()["First: A Novel"].id() < 0); assertNull(books()["First"])
        h.folder.put("First.epub", epub("First")); h.library.syncNow()
        assertEquals(id, books()["First"].id()); assertEquals("one", books()["First"]!!.audio!!.itemId)
        // A new file gets an id above zero, whatever the others have.
        h.folder.put("New.epub", epub("New")); h.library.syncNow(); assertTrue(books()["New"].id() > 0)
        assertEquals(DownloadState.ABSENT, h.db.library().books(h.accounts.current()!!.key).first { it.title == "Alone" }.downloadState)
    }

    // ---- signing in ----

    @Test fun `a server that only knows web sign-in is told apart before a password is sent`() = runBlocking {
        h.signInAndSync(); abs.ways = listOf("openid")
        assertTrue(runCatching { h.addAudiobooks() }.exceptionOrNull() is ServerException.NoPasswordLogin); assertEquals(0, abs.logins)
    }

    @Test fun `a wrong password changes nothing`() = runBlocking {
        both()
        assertTrue(runCatching { h.addAudiobooks(password = "no") }.exceptionOrNull() is ServerException.Unauthorized)
        assertEquals(5, books().size); assertEquals(SyncResult.OK, h.recordings.sync())
    }

    @Test fun `after an hour the token is renewed once, however many ask`() = runBlocking {
        both(); abs.expire(); val logins = abs.logins
        assertEquals(SyncResult.OK, h.recordings.sync()); assertEquals(1, abs.refreshes); assertEquals(logins, abs.logins)
        abs.expire()
        coroutineScope { repeat(3) { launch(Dispatchers.IO) { h.absClient.places(h.absAccounts.current()!!) } } }
        assertEquals(2, abs.refreshes)
    }

    @Test fun `after a month the password helps, and a refused one is tried once and never again`() = runBlocking {
        both(); abs.expire(); abs.expireRefresh(); val logins = abs.logins
        assertEquals(SyncResult.OK, h.recordings.sync()); assertEquals(logins + 1, abs.logins)
        abs.users["dev"] = "new"; abs.expire(); abs.expireRefresh()
        repeat(3) { assertEquals(SyncResult.SIGN_IN_AGAIN, h.recordings.sync()) }
        assertEquals(1, abs.refused); assertTrue(h.absAccounts.session.first()!!.refused); assertEquals(5, books().size)
        assertEquals(SyncResult.OK, h.addAudiobooks(password = "new")); assertFalse(h.absAccounts.session.first()!!.refused)
    }

    @Test fun `trouble while renewing isn't a refusal`() = runBlocking {
        both(); abs.expire(); abs.override = { if (it.target == "/auth/refresh") MockResponse(502) else null }
        assertEquals(SyncResult.FAILED, h.recordings.sync()); assertFalse(h.absAccounts.session.first()!!.refused)
        abs.override = { null }; assertEquals(SyncResult.OK, h.recordings.sync())
    }
}
