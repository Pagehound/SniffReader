package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.SeriesRules
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Genres, series and numbers on their way to the server. Each request makes it rewrite a file, so none may be for nothing. */
@RunWith(AndroidJUnit4::class)
class DetailsSendTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0, tags = listOf("Fantasy Romance", "sort4", "50%_off")), FakeCwa.Book(2, "Second", index = 2.0, tags = listOf("fantasy")), FakeCwa.Book(3, "Single", tags = listOf("Romance")), FakeCwa.Book(4, "Other", tags = listOf("genre:Cozy")))
        series[7] = "The Saga" to listOf(1, 2)
    }
    private val h = Harness(cwa)
    @org.junit.Before fun optIn() { runBlocking { h.settings.update { it.copy(openLibrary = true) } } }
    @After fun close() = h.close()

    private suspend fun library() = h.library.library.first { it.books != null }
    private suspend fun row(id: Long) = h.dao.book(h.key, id)!!
    private suspend fun genres(id: Long) = library().books!!.first { it.bookId == id }.genres
    private fun tags(id: Long) = cwa.books[id]!!.tags
    private suspend fun sync() { h.now += 61_000; assertEquals(SyncResult.OK, h.library.sync()) }
    /** What the worker does, a few seconds after her tap. */
    private suspend fun send() { h.now += 61_000; h.library.sendChanges(h.accounts.current()!!) }
    private suspend fun shelves() = SeriesRules.shelves(library().books!!, emptyMap()).associate { s -> s.name to s.books.map { it.bookId to it.seriesIndex } }

    @Test fun `genres on and off, and every other tag stays`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(1, "Romance", false); h.details.setGenre(1, "Horror", true); h.details.setGenre(1, "cozy", true); assertEquals(4, h.queue.changes.size + 1); assertTrue(library().unsent); send()
        assertEquals(listOf("sort4", "50%_off", "fantasy", "Horror", "genre:Cozy"), tags(1)); assertEquals(1, cwa.edits.size); assertFalse(library().unsent); assertNull(row(1).genresBefore)
        send(); sync(); h.now += 25 * 60 * 60_000L; sync(); assertEquals(1, cwa.edits.size); assertEquals(setOf("Fantasy", "Horror", "Cozy"), genres(1).toSet())
        assertEquals(listOf("fantasy"), tags(2)); assertEquals(listOf("genre:Cozy"), tags(4)) // The others weren't renamed.
    }

    @Test fun `every book she changes, from whatever account has the permission`() = runBlocking {
        cwa.editors = setOf("her"); h.signInAndSync("her", "pw2"); h.details.renameGenre("Romance", "Love"); h.details.setSeries(4, "Mine"); send()
        assertEquals(listOf("sort4", "50%_off", "fantasy", "genre:Love"), tags(1)); assertEquals(listOf("genre:Love"), tags(3)); assertEquals("Mine", cwa.series.values.last().first); assertFalse(library().unsent)
    }

    @Test fun `a genre whose answer got lost, and that she takes off again`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(3, "Horror", true); cwa.lose = { it.target == "/ajax/editbooks/tags" }; runCatching { send() }; cwa.lose = { false }; assertEquals(listOf("Romance", "Horror"), tags(3))
        h.details.setGenre(3, "Horror", false); send(); assertEquals(listOf("Romance"), tags(3)); assertFalse(library().unsent)
    }

    @Test fun `the answer got lost, and nothing is sent twice`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(3, "Horror", true); cwa.lose = { it.target == "/ajax/editbooks/tags" }; runCatching { send() }; cwa.lose = { false }; val n = cwa.edits.size
        sync(); sync(); assertEquals(n, cwa.edits.size); assertFalse(library().unsent)
    }

    @Test fun `she changes her mind while it's being sent`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(3, "Horror", true); var once = true
        cwa.override = { r -> if (once && r.target == "/ajax/editbooks/tags") { once = false; runBlocking { h.details.setGenre(3, "Horror", false); h.details.setGenre(3, "Poetry", true) } }; null }
        send(); assertTrue(library().unsent); send(); assertEquals(setOf("Romance", "Poetry"), tags(3).toSet()); assertFalse(library().unsent); assertEquals(setOf("Romance", "Poetry"), genres(3).toSet())
    }

    @Test fun `a genre someone else added meanwhile stays, and hers counts as sent`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(3, "Horror", true); cwa.books[3] = cwa.books[3]!!.copy(tags = listOf("Romance", "Mystery")); send()
        assertEquals(listOf("Romance", "Mystery", "Horror"), tags(3)); assertFalse(library().unsent); assertEquals(listOf("Romance", "Horror"), genres(3)); sync(); assertEquals(1, cwa.edits.size)
    }

    @Test fun `a new series with a number, into one that exists, and out of one`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "Winter %_ Tales", 2.5); send(); assertEquals(listOf("3 series=Winter Tales", "3 series_index=2.5"), cwa.edits.toList()); assertNull(row(3).ownSeries); assertEquals(listOf(3L to 2.5), shelves()["Winter Tales"])
        cwa.edits.clear(); h.details.setSeries(4, "the saga"); send(); assertEquals(listOf("4 series=The Saga", "4 series_index=3"), cwa.edits.toList()); assertEquals(listOf(1L to 1.0, 2L to 2.0, 4L to 3.0), shelves()["The Saga"])
        cwa.edits.clear(); h.details.setSeries(1, null); h.details.setSeries(2, "The Saga", 0.5); send(); assertEquals(listOf("1 series=", "2 series_index=0.5"), cwa.edits.toList()); assertFalse(library().unsent); sync(); sync(); assertEquals(2, cwa.edits.size)
        assertEquals(mapOf("The Saga" to listOf(2L to 0.5, 4L to 3.0), "Winter Tales" to listOf(3L to 2.5)), shelves())
    }

    @Test fun `the answer about a series got lost, and nothing is sent twice`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "Winter", 1.0); cwa.lose = { it.target == "/ajax/editbooks/series" }; runCatching { send() }; cwa.lose = { false }; val n = cwa.edits.size
        send(); send(); assertEquals(n, cwa.edits.size); assertFalse(library().unsent); assertEquals(listOf(3L to 1.0), shelves()["Winter"]) // It had the number 1 already.
        h.details.setSeries(3, "Winter", 4.0); send(); assertEquals("3 series_index=4", cwa.edits.last()); assertEquals(n + 1, cwa.edits.size)
    }

    @Test fun `the number a book has already isn't sent`() = runBlocking { h.signInAndSync(); h.details.setSeries(3, "Winter", 1.0); send(); assertEquals(listOf("3 series=Winter"), cwa.edits.toList()); assertFalse(library().unsent) }

    @Test fun `the server says yes and does nothing`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(3, "Horror", true); cwa.override = { r -> if (r.target == "/ajax/editbooks/tags") MockResponse(body = """{"success": true}""") else null }
        send(); assertTrue(library().unsent); assertEquals("Romance", row(3).genresBefore!!.lines().first()); cwa.override = { null }; send(); assertFalse(library().unsent); assertEquals(listOf("Romance", "Horror"), tags(3))
    }

    @Test fun `a tag this device hasn't seen keeps its spelling`() = runBlocking {
        h.signInAndSync(); cwa.books[4] = cwa.books[4]!!.copy(tags = listOf("Science fiction")); h.details.setGenre(3, "Science Fiction", true)
        cwa.override = { r -> if (r.target.startsWith("/opds/category")) MockResponse(500) else null }; send(); assertTrue(cwa.edits.isEmpty()); assertTrue(library().unsent)
        cwa.override = { null }; send(); assertEquals(listOf("Romance", "Science fiction"), tags(3)); assertEquals(listOf("Science fiction"), tags(4)); assertEquals(listOf("Romance", "Science Fiction"), genres(3)); assertFalse(library().unsent)
    }

    @Test fun `the series lists can't be read, so no series is sent, but genres are`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "Winter", 4.0); cwa.lose = { it.target == "/ajax/editbooks/series" }; runCatching { send() }; cwa.lose = { false }; val n = cwa.edits.size
        h.details.setGenre(3, "Horror", true); cwa.override = { r -> if (r.target.startsWith("/opds/series")) MockResponse(500) else null }; send(); sync(); assertEquals(n + 1, cwa.edits.size); assertEquals(listOf("Romance", "Horror"), tags(3)); assertTrue(library().unsent)
        cwa.override = { null }; sync(); sync(); assertEquals(listOf("3 series_index=4"), cwa.edits.drop(n + 1)); assertFalse(library().unsent)
    }

    @Test fun `a book whose details can't be read, and collections that can't`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(1, "Horror", true); h.details.setGenre(3, "Horror", true); h.collections.create("X"); val uuid = row(1).uuid
        cwa.override = { r -> if (r.target == "/ajax/book/$uuid" || r.target == "/opds/shelfindex") MockResponse(500) else null }; send(); assertEquals(listOf("Romance", "Horror"), tags(3)); assertFalse("Horror" in tags(1)); cwa.override = { null }; sync(); assertTrue("Horror" in tags(1)); assertFalse(library().unsent)
    }

    @Test fun `strange answers hold up only what they're about`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "Winter", 1.0); h.details.setSeries(4, "Winter", 2.0); val uuid = row(3).uuid; cwa.override = { r -> if (r.target == "/ajax/book/$uuid") MockResponse(body = "<html>") else null }
        send(); assertEquals(listOf("4 series=Winter", "4 series_index=2"), cwa.edits.toList()); cwa.edits.clear(); h.details.setGenre(3, "Horror", true)
        cwa.override = { r -> if (r.target.startsWith("/opds/category")) MockResponse(500) else null }; send(); assertEquals(listOf("3 series=Winter"), cwa.edits.toList()); assertTrue(library().unsent); cwa.override = { null }; send(); assertFalse(library().unsent); assertEquals(listOf("Romance", "Horror"), tags(3))
    }

    @Test fun `a typo corrected while a long pass runs goes out once`() = runBlocking {
        cwa.add(*(10L..15L).map { FakeCwa.Book(it, "Many $it", tags = listOf("Mystery")) }.toTypedArray()); h.signInAndSync(); h.details.renameGenre("Mystery", "Crmie"); var once = true
        cwa.override = { r -> if (once && r.target.startsWith("/ajax/editbooks")) { once = false; runBlocking { h.details.renameGenre("Crmie", "Whodunit") } }; null }; send(); send()
        assertEquals(1, cwa.edits.count { "Crmie" in it }); assertEquals(7, cwa.edits.size); for (i in 10L..15L) assertEquals(listOf("genre:Whodunit"), tags(i))
    }

    @Test fun `the connection goes halfway through a rename on many books`() = runBlocking {
        cwa.add(*(10L..20L).map { FakeCwa.Book(it, "Many $it", tags = listOf("Romance", "keep$it")) }.toTypedArray()); h.signInAndSync(); h.details.renameGenre("Romance", "Love"); var n = 0
        cwa.override = { r -> if (r.target.startsWith("/ajax/editbooks") && ++n > 5) FakeCwa.noConnection() else null }; runCatching { send() }; val done = cwa.edits.size; assertTrue(done in 4..5); assertTrue(library().unsent)
        cwa.override = { null }; sync(); assertFalse(library().unsent); assertEquals(13, cwa.edits.map { it.substringBefore(' ') }.toSet().size); assertEquals(13, cwa.edits.size); for (i in 10L..20L) assertEquals(listOf("keep$i", "genre:Love"), tags(i))
    }

    @Test fun `one book the server chokes on, and the others go through`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(1, "Horror", true); h.details.setGenre(3, "Horror", true); cwa.override = { r -> if (r.target == "/ajax/editbooks/tags" && "pk=1" in r.body!!.utf8()) MockResponse(500) else null }
        send(); assertEquals(listOf("Romance", "Horror"), tags(3)); assertTrue(library().unsent); cwa.override = { null }; sync(); assertTrue("Horror" in tags(1)); assertFalse(library().unsent)
    }

    @Test fun `without the permission they wait, and nothing else suffers`() = runBlocking {
        cwa.editors = emptySet(); h.signInAndSync(); h.runDownloads(); sync(); h.details.setGenre(3, "Horror", true); runCatching { send() }; sync(); assertTrue(library().line is SyncLine.UpToDate); assertTrue(library().unsent); assertEquals(listOf("Romance", "Horror"), genres(3))
        repeat(3) { sync() }; assertEquals(1, cwa.count("POST /ajax/editbooks/tags")) // Asked once a day, or it would use up the logins.
        cwa.editors = setOf("dev"); h.now += 25 * 60 * 60_000L; sync(); assertEquals(listOf("Romance", "Horror"), tags(3))
    }

    @Test fun `what was found online goes to the server once, and never over what's there`() = runBlocking {
        cwa.add(FakeCwa.Book(5, "Found", tags = listOf("sort1")), FakeCwa.Book(6, "Late")); h.openLibrary.works += listOf(FakeOpenLibrary.Work("Found", "A", "Ann Author", listOf("Horror")), FakeOpenLibrary.Work("Late", "A", "Ann Author", listOf("Horror")))
        h.signInAndSync(); h.lookups.run(h.accounts.current()!!); assertEquals(listOf("Horror"), genres(5)); assertFalse(library().unsent); cwa.books[6] = cwa.books[6]!!.copy(tags = listOf("Poetry"))
        send(); assertEquals(listOf("5 tags=sort1,Horror"), cwa.edits.toList()); assertEquals(listOf("Poetry"), genres(6)); sync(); send(); assertEquals(1, cwa.edits.size)
    }

    @Test fun `what was found online doesn't come back after someone took it off on the server`() = runBlocking {
        cwa.add(FakeCwa.Book(5, "Found"), FakeCwa.Book(6, "Given", tags = listOf())); h.openLibrary.works += listOf(FakeOpenLibrary.Work("Found", "A", "Ann Author", listOf("Horror")), FakeOpenLibrary.Work("Given", "A", "Ann Author", listOf("Horror")))
        h.signInAndSync(); h.lookups.run(h.accounts.current()!!); cwa.books[6] = cwa.books[6]!!.copy(tags = listOf("Poetry")); send(); assertEquals(listOf("5 tags=Horror"), cwa.edits.toList())
        for (id in listOf(5L, 6L)) cwa.books[id] = cwa.books[id]!!.copy(tags = emptyList()); h.now += 25 * 60 * 60_000L; sync(); send()
        assertEquals(1, cwa.edits.size); assertEquals(emptyList<String>(), genres(5)); assertEquals(emptyList<String>(), genres(6))
    }

    @Test fun `she takes a found genre off while it's on its way to the server`() = runBlocking {
        cwa.add(FakeCwa.Book(5, "Found")); h.openLibrary.works += FakeOpenLibrary.Work("Found", "A", "Ann Author", listOf("Horror")); h.signInAndSync(); h.lookups.run(h.accounts.current()!!); assertEquals(listOf("Horror"), genres(5))
        var asked = 0
        cwa.override = { r -> if (r.target == "/ajax/book/uuid-5" && ++asked == 1) runBlocking { h.details.setGenre(5, "Horror", false); h.details.setGenre(5, "Poetry", true) }; null }
        send(); assertTrue(asked > 0); assertTrue(cwa.edits.isEmpty()); send(); assertEquals(listOf("5 tags=Poetry"), cwa.edits.toList()); assertEquals(listOf("Poetry"), genres(5)); assertFalse(library().unsent)
    }
}
