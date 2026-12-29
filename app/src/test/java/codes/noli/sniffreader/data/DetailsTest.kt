package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.AutoDownload
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.SeriesRules
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Genres, series and numbers she changes herself. */
@RunWith(AndroidJUnit4::class)
class DetailsTest {
    private val cwa = FakeCwa().apply {
        add(FakeCwa.Book(1, "First", index = 1.0, tags = listOf("Fantasy", "sort4")), FakeCwa.Book(2, "Second", index = 2.0), FakeCwa.Book(3, "Single", tags = listOf("Romance")), FakeCwa.Book(4, "Other"))
        series[7] = "The Saga" to listOf(1, 2)
        editors = emptySet() // Nothing gets to the server here. DetailsSendTest is for that.
    }
    private val h = Harness(cwa)
    @After fun close() = h.close()

    private suspend fun books() = h.library.library.first { it.books != null }.books!!
    private suspend fun book(id: Long): LibraryBook = books().first { it.bookId == id }
    private suspend fun row(id: Long) = h.dao.book(h.key, id)!!
    private suspend fun genres() = books().sortedBy { it.bookId }.map { it.genres }
    private suspend fun shelves() = SeriesRules.shelves(books(), emptyMap()).associate { s -> s.name to s.books.map { it.bookId to it.seriesIndex } }
    /** The daily look at every book. */
    private suspend fun nextDay() { h.now += 25 * 60 * 60_000L; assertEquals(SyncResult.OK, h.library.sync()) }

    @Test fun `a genre on and off, and it stays that way`() = runBlocking {
        h.signInAndSync(); assertEquals(listOf(listOf("Fantasy"), listOf("Fantasy"), listOf("Romance"), emptyList()), genres())
        h.details.setGenre(1, "Horror", true); h.details.setGenre(1, "Fantasy", false); h.details.setGenre(3, "Romance", false)
        val then = listOf(listOf("Horror"), listOf("Horror"), emptyList(), emptyList()); assertEquals(then, genres()) // The second book still borrows from the first.
        nextDay(); cwa.books[1] = cwa.books[1]!!.copy(tags = listOf("Fantasy", "Mystery")); nextDay(); assertEquals(then, genres())
        assertEquals("Fantasy\nHorror", row(1).genresBefore); assertEquals("Romance", row(3).genresBefore); assertNull(row(2).genresBefore) // Whatever the server may have had from us, the refused try included.
    }

    @Test fun `a borrowed genre becomes hers with the first change`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(2, " cozy,  mystery ", true); assertEquals(listOf("Fantasy", "cozy mystery"), book(2).genres)
        h.details.setGenre(3, "COZY MYSTERY", true); h.details.setGenre(4, "genre:fantasy", true); h.details.setGenre(4, " , ", true)
        assertEquals(listOf("Romance", "cozy mystery"), book(3).genres); assertEquals(listOf("Fantasy"), book(4).genres) // In the spelling it has already.
    }

    @Test fun bulkGenreEditsOnlyTouchConfirmedCopies() = runBlocking {
        h.signInAndSync()
        h.details.setGenre(2, "Own", true)
        h.details.renameGenre("Fantasy", "Dragons", setOf(2))
        assertEquals(listOf("Fantasy"), book(1).genres)
        assertEquals(listOf("Dragons", "Own"), book(2).genres)
        h.details.setGenre(2, "Fantasy", true)
        h.details.deleteGenre("Fantasy", setOf(2))
        assertEquals(listOf("Fantasy"), book(1).genres)
        assertEquals(listOf("Dragons", "Own"), book(2).genres)
    }

    @Test fun `renaming a genre, into a new one and into one that exists, and deleting one`() = runBlocking {
        h.signInAndSync(); h.details.setGenre(1, "Romance", true)
        h.details.renameGenre("Fantasy", "Dragons!"); assertEquals(listOf(listOf("Dragons!", "Romance"), listOf("Dragons!", "Romance"), listOf("Romance"), emptyList()), genres())
        h.details.renameGenre("Dragons!", "romance"); assertEquals(listOf(listOf("Romance"), listOf("Romance"), listOf("Romance"), emptyList()), genres())
        h.details.renameGenre("Romance", "  "); h.details.deleteGenre("Romance"); assertTrue(genres().all { it.isEmpty() }); nextDay(); assertTrue(genres().all { it.isEmpty() })
    }

    @Test fun `a new series, with the next number each time`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, " My  Shelf "); h.details.setSeries(4, "my shelf")
        assertEquals(mapOf("The Saga" to listOf(1L to 1.0, 2L to 2.0), "My Shelf" to listOf(3L to 1.0, 4L to 2.0)), shelves())
        h.details.setSeries(3, "My Shelf", 2.5); assertEquals(listOf(4L to 2.0, 3L to 2.5), shelves()["My Shelf"]); h.details.setSeries(3, "MY SHELF"); assertEquals(2.5, book(3).seriesIndex!!, 0.0)
        nextDay(); assertEquals(listOf(4L to 2.0, 3L to 2.5), shelves()["My Shelf"])
    }

    @Test fun `into a series the server has, out of one, and a new number`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "the saga"); assertEquals(listOf(1L to 1.0, 2L to 2.0, 3L to 3.0), shelves()["The Saga"])
        h.details.setSeries(1, null); h.details.setSeries(2, "The Saga", 0.5); assertEquals(mapOf("The Saga" to listOf(2L to 0.5, 3L to 3.0)), shelves()); assertNull(book(1).seriesId)
        assertEquals(2L, SeriesRules.next(books().filter { it.seriesName != null })!!.bookId); nextDay(); assertEquals(mapOf("The Saga" to listOf(2L to 0.5, 3L to 3.0)), shelves())
    }

    @Test fun `once the server says the same, the server counts again`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "New One", 4.0); h.details.setSeries(1, null)
        cwa.series[8] = "New One" to listOf(3); h.library.sync(); assertEquals("New One", row(3).ownSeries) // The number isn't the same yet.
        cwa.books[3] = cwa.books[3]!!.copy(index = 4.0); cwa.series[7] = "The Saga" to listOf(2); h.library.sync(); assertNull(row(3).ownSeries); assertNull(row(3).ownNumber); assertNull(row(1).ownSeries)
        assertEquals(mapOf("The Saga" to listOf(2L to 2.0), "New One" to listOf(3L to 4.0)), shelves())
        cwa.series[8] = "Newer" to listOf(3); h.library.sync(); assertEquals(listOf(3L to 4.0), shelves()["Newer"])
    }

    @Test fun `what we last read may be old, so it settles nothing`() = runBlocking {
        h.signInAndSync(); h.now += 60_000; h.details.setSeries(1, "The Saga", 5.0); h.details.setSeries(1, "The Saga", 1.0); cwa.override = { r -> if (r.target.startsWith("/ajax/book/")) mockwebserver3.MockResponse(500) else null }
        h.library.sync(); assertEquals("The Saga", row(1).ownSeries); cwa.override = { r -> if (r.target.startsWith("/opds/series")) mockwebserver3.MockResponse(500) else null }
        h.library.sync(); assertEquals("The Saga", row(1).ownSeries); cwa.override = { null }; h.now += 60_000; h.library.sync(); assertNull(row(1).ownSeries)
    }

    @Test fun `my series follows the series she made`() = runBlocking {
        h.library.signIn(cwa.url, "dev", "pw"); h.settings.save(Settings(autoDownload = AutoDownload.MY_SERIES)); h.library.sync(); assertTrue(h.runDownloads().isEmpty())
        h.details.setSeries(3, "Mine"); h.details.setSeries(4, "Mine"); h.library.getBook(3); h.runDownloads(); h.library.sync(); h.runDownloads()
        assertEquals(setOf(3L, 4L), books().filter { it.downloaded }.map { it.bookId }.toSet())
    }

    @Test fun `different names are different series, always`() = runBlocking {
        h.signInAndSync(); h.details.setSeries(3, "An"); h.details.setSeries(4, "C0") // The same number as a Java hash.
        assertEquals("an".hashCode(), "c0".hashCode()); assertEquals(mapOf("The Saga" to listOf(1L to 1.0, 2L to 2.0), "An" to listOf(3L to 1.0), "C0" to listOf(4L to 1.0)), shelves())
    }

    @Test fun `saving a name as it was changes nothing`() = runBlocking {
        h.signInAndSync(); h.details.renameGenre("Fantasy", " fantasy "); h.details.setGenre(1, "Fantasy", true); h.details.setGenre(3, "Horror", false)
        h.details.setSeries(1, "The Saga", 1.0); h.details.setSeries(2, "the saga"); h.details.setSeries(3, null)
        for (id in 1L..4L) { assertNull(row(id).ownSeries); assertNull(row(id).ownGenres); assertNull(row(id).genresBefore) }; assertFalse(h.library.library.first { it.books != null }.unsent)
    }

    @Test fun `a new number keeps a series name we couldn't have made`() = runBlocking {
        cwa.series[7] = "100% Wolf_Tales" to listOf(1, 2); h.signInAndSync(); h.details.setSeries(1, "100% Wolf_Tales", 7.0); assertEquals(listOf(2L to 2.0, 1L to 7.0), shelves()["100% Wolf_Tales"])
        h.details.setSeries(3, "100% Wolf_Tales"); assertEquals(listOf(2L to 2.0, 1L to 7.0, 3L to 8.0), shelves()["100% Wolf_Tales"])
    }

    @Test fun `a genre is renamed everywhere or nowhere`() = runBlocking {
        h.signInAndSync(); val before = genres(); h.dao.beforeOwnGenres = { if (it == 2) throw java.io.IOException("killed") }
        runCatching { h.details.renameGenre("Fantasy", "Dragons") }.let { assertTrue(it.isFailure) }; h.dao.hooksOff(); assertEquals(before, genres()); assertNull(row(1).ownGenres)
    }

    @Test fun `signed out, nothing happens`() = runBlocking {
        h.signInAndSync(); h.library.signOut(); h.details.setGenre(1, "Horror", true); h.details.setSeries(1, "X"); h.signInAndSync(); assertEquals(listOf("Fantasy"), book(1).genres); assertEquals("The Saga", book(1).seriesName)
    }
}
