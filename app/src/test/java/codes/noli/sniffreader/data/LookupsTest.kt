package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.remote.ServerException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** What Open Library is asked, and what becomes of the answers. */
@RunWith(AndroidJUnit4::class)
class LookupsTest {
    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "Tagged", "Mary Shaw", tags = listOf("Fantasy")), FakeCwa.Book(2, "Bare Book", "Mary Shaw", tags = listOf("sort4")), FakeCwa.Book(3, "The Iliad", "Homer")) }
    private val h = Harness(cwa)
    @org.junit.Before fun optIn() { runBlocking { h.settings.update { it.copy(openLibrary = true) } } }
    private val ol = h.openLibrary.apply {
        works += listOf(FakeOpenLibrary.Work("Bare Book", "OL1A", "Shaw, Mary", listOf("Fiction, romance, general", "Fantasy fiction"), 9), FakeOpenLibrary.Work("Bare Book", "OL9A", "Marian Shaw", listOf("Horror"), 99), FakeOpenLibrary.Work("Bare Book Boxed Set", "OL1A", "Mary Shaw", listOf("Horror"), 99),
            FakeOpenLibrary.Work("Tagged", "OL1A", "Mary Shaw", listOf("Horror")), FakeOpenLibrary.Work("The Iliad", "OL2A", "\u1f4d\u03bc\u03b7\u03c1\u03bf\u03c2", listOf("Epic poetry, Greek -- Translations into English")), FakeOpenLibrary.Work("The Iliad", "OL3A", "\u0418\u0432\u0430\u043d", listOf("Cooking"), 50))
        people["OL1A"] = listOf("M. Shaw") to 77L; people["OL2A"] = listOf("Homero", "Homer") to -1L
    }
    @After fun close() = h.close()
    private suspend fun library() = h.library.library.first { it.books != null }
    private suspend fun genres(id: Long) = library().books!!.first { it.bookId == id }.genres
    private suspend fun run() = h.lookups.run(h.accounts.current()!!)

    @Test fun `asked once, about what's missing, and with nothing but title and author`() = runBlocking {
        h.signInAndSync(); assertEquals(1, h.queue.lookups); run(); assertEquals(setOf("Romance", "Fantasy"), genres(2).toSet()); assertEquals(setOf("Classics", "Poetry"), genres(3).toSet()); assertEquals(listOf("Fantasy"), genres(1))
        val photos = library().photos; assertEquals(setOf("Mary Shaw"), photos.keys); assertTrue(File(photos.getValue("Mary Shaw")).length() > 100)
        assertEquals(1, ol.asked.count { it == "/search.json Bare Book" }); assertEquals(1, ol.asked.count { it == "/search.json The Iliad" })
        for (r in ol.requests) { assertEquals("ereader/1.0", r.headers["User-Agent"]); assertEquals(null, r.headers["Authorization"]); assertEquals(null, r.headers["Cookie"]); assertFalse(listOf("dev", "sniff", cwa.url).any { it in r.target.lowercase() }) }
        val n = ol.requests.size; h.now += 90L * 24 * 60 * 60_000; h.library.sync(); assertEquals(1, h.queue.lookups); run(); assertEquals(n, ol.requests.size)
    }

    @Test fun `a book whose genres she or the server has set is never asked about, except for its author's photo`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(2, "Poetry", true); h.details.setGenre(2, "Poetry", false); run(); assertEquals(emptyList<String>(), genres(2)); assertEquals(setOf(3L), h.dao.bookLookups(h.key).map { it.bookId }.toSet())
    }

    @Test fun `she or the server gives a book genres while others are asked about`() = runBlocking {
        cwa.add(FakeCwa.Book(4, "Zeta", "Zed"), FakeCwa.Book(5, "Yota", "Yan")); h.signInAndSync(); var once = true
        ol.override = { if (once) { once = false; runBlocking { for (i in 2L..5L) h.details.setGenre(i, "Poetry", true) } }; null }; run(); assertTrue(h.dao.bookLookups(h.key).size <= 1); for (i in 2L..5L) assertEquals(listOf("Poetry"), genres(i))
    }

    @Test fun `what the server says about a new book isn't known yet, so nobody else is asked`() = runBlocking {
        cwa.override = { r -> if (r.target.startsWith("/ajax/book/")) MockResponse(500) else null }; h.signInAndSync(); run(); assertTrue(h.dao.bookLookups(h.key).isEmpty())
        cwa.override = { null }; h.now += 61_000; h.library.sync(); run(); assertEquals(setOf(2L, 3L), h.dao.bookLookups(h.key).map { it.bookId }.toSet())
    }

    @Test fun `the pictures are down, and the other authors still get their turn`() = runBlocking {
        h.signInAndSync(); ol.override = { r -> if (r.target.startsWith("/a/id/")) FakeCwa.noConnection() else null }; run(); assertTrue(library().photos.isEmpty()); assertEquals(2, h.dao.authorLookups(h.key).size)
        ol.override = { null }; h.now += 8L * 24 * 60 * 60_000; run(); assertEquals(1, library().photos.size)
    }

    @Test fun `no connection - later, and what was found stays`() = runBlocking {
        h.signInAndSync(); ol.override = { r -> if ("Iliad" in r.url.queryParameter("title").orEmpty()) FakeCwa.noConnection() else null }
        assertTrue(runCatching { run() }.exceptionOrNull() is ServerException.Unreachable); assertEquals(setOf(2L), h.dao.bookLookups(h.key).map { it.bookId }.toSet()); assertTrue(h.lookups.wanted(h.accounts.current()!!))
        ol.override = { null }; run(); assertEquals(setOf("Classics", "Poetry"), genres(3).toSet()); assertFalse(h.lookups.wanted(h.accounts.current()!!))
    }

    @Test fun `an answer that makes no sense is asked for again after a week`() = runBlocking {
        h.signInAndSync(); ol.override = { MockResponse(body = "<html>busy</html>") }; run(); assertFalse(h.lookups.wanted(h.accounts.current()!!)); assertTrue(library().photos.isEmpty())
        ol.override = { MockResponse(503) }; h.now += 8L * 24 * 60 * 60_000; run(); ol.override = { null }; h.now += 6L * 24 * 60 * 60_000; assertFalse(h.lookups.wanted(h.accounts.current()!!)); h.now += 2L * 24 * 60 * 60_000; run(); assertEquals(setOf("Romance", "Fantasy"), genres(2).toSet()); assertEquals(1, library().photos.size)
    }

    @Test fun `signing out takes the photos along`() = runBlocking {
        h.signInAndSync(); run(); val f = File(library().photos.values.single()); h.library.signOut(); assertFalse(f.exists()); assertTrue(h.dao.authorLookups(h.key).isEmpty()); assertTrue(h.dao.bookLookups(h.key).isEmpty())
    }
}
