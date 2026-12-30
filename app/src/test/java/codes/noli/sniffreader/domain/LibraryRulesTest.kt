package codes.noli.sniffreader.domain

import codes.noli.sniffreader.domain.ReadStatus.FINISHED
import codes.noli.sniffreader.domain.ReadStatus.READING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryRulesTest {
    private fun book(id: Long, index: Double? = null, status: ReadStatus = ReadStatus.NOT_STARTED, series: Long? = 1, title: String = "Book $id",
        opened: Long? = null, server: Long? = null, finished: Long? = null, added: Long = 0, here: Boolean = true) =
        LibraryBook(id, title, sortTitle(title), listOf("A B"), seriesId = series, seriesName = series?.let { "S$it" }, seriesIndex = index,
            status = status, lastOpenedAt = opened, serverTimestamp = server, finishedAt = finished, addedAt = added, downloaded = here)

    @Test fun `series order uses the number, fractions included, unnumbered last`() {
        val b = listOf(book(1, null), book(2, 10.0), book(3, 1.5), book(4, 2.0), book(5, 1.0))
        assertEquals(listOf(5L, 3L, 4L, 2L, 1L), b.sortedWith(SeriesRules.order).map { it.bookId })
        assertEquals(listOf("1", "1.5", "10"), listOf(1.0, 1.5, 10.0).map(SeriesRules::number))
    }

    @Test fun `next book follows the highest finished one`() {
        assertEquals(3L, SeriesRules.next(listOf(book(1, 1.0), book(2, 2.0, FINISHED), book(3, 3.0)))!!.bookId)
        assertEquals(1L, SeriesRules.next(listOf(book(1, 1.0), book(2, 2.0, FINISHED)))!!.bookId)
        assertEquals(1L, SeriesRules.next(listOf(book(2, 2.0), book(1, 1.0)))!!.bookId)
        assertEquals(2L, SeriesRules.next(listOf(book(1, 1.0, FINISHED), book(2, 2.0, READING)))!!.bookId)
        assertNull(SeriesRules.next(listOf(book(1, 1.0, FINISHED))))
    }

    @Test fun `books opened here come before anything the server dates, whatever its clock says`() {
        val b = listOf(book(1, server = 9_999_999), book(2, opened = 5), book(3, added = 7), book(4, server = 10_000_000), book(5, opened = 6), book(6, added = 9))
        assertEquals(listOf(5L, 2L, 4L, 1L, 6L, 3L), b.sortedWith(Recency.opened).map { it.bookId })
    }

    @Test fun `the hero is the book she is reading, the most recent one`() {
        assertEquals(2L, Recency.hero(listOf(book(1, status = READING, server = 1), book(2, status = READING, server = 2), book(3, opened = 99)))!!.bookId)
    }

    @Test fun `with nothing in progress the hero is next in the series she last finished`() {
        val b = listOf(book(1, 1.0, FINISHED, series = 1, server = 50), book(2, 2.0, series = 1),
            book(3, 1.0, FINISHED, series = 2, finished = 10), book(4, 2.0, series = 2), book(5, series = null, status = FINISHED, finished = 99))
        assertEquals(4L, Recency.hero(b)!!.bookId)
        assertNull(Recency.hero(listOf(book(1), book(5, series = null))))
    }

    @Test fun `the hero is always a book on the device, and never skips one the server has`() {
        val removedWhileReading = listOf(book(1, status = READING, opened = 9, here = false), book(2, status = READING, opened = 3))
        assertEquals(2L, Recency.hero(removedWhileReading)!!.bookId)
        // Series 1: book 2 isn't here, so book 3 must not be offered. Series 2 gets its turn.
        val b = listOf(book(1, 1.0, FINISHED, series = 1, finished = 20), book(2, 2.0, series = 1, here = false), book(3, 3.0, series = 1),
            book(4, 1.0, FINISHED, series = 2, finished = 10), book(5, 2.0, series = 2))
        assertEquals(5L, Recency.hero(b)!!.bookId)
        assertNull(Recency.hero(b.filter { it.seriesId == 1L }))
        // The server has no book 2 at all: book 3 is simply next.
        assertEquals(3L, Recency.hero(b.filter { it.bookId in listOf(1L, 3L) })!!.bookId)
    }

    @Test fun `which books belong on the device`() {
        fun facts(id: Long, choice: Choice = Choice.NONE, series: Long? = 1, here: Boolean = false, finished: Boolean = false) = DownloadFacts(id, series, choice, here, finished)
        val alone = facts(1)
        for (setting in AutoDownload.entries) {
            assertEquals(true, DownloadRules.belongs(facts(1, Choice.WANTED), listOf(alone), setting))
            assertEquals(false, DownloadRules.belongs(facts(1, Choice.REMOVED), listOf(alone, facts(2, here = true)), setting))
        }
        assertEquals(true, DownloadRules.belongs(alone, listOf(alone), AutoDownload.ALL))
        assertEquals(false, DownloadRules.belongs(alone, listOf(alone, facts(2, here = true)), AutoDownload.OFF))
        assertEquals(false, DownloadRules.belongs(alone, listOf(alone, facts(2), facts(3, series = 2, here = true)), AutoDownload.MY_SERIES))
        assertEquals(true, DownloadRules.belongs(alone, listOf(alone, facts(2, here = true)), AutoDownload.MY_SERIES))
        assertEquals(true, DownloadRules.belongs(alone, listOf(alone, facts(2, Choice.REMOVED, finished = true)), AutoDownload.MY_SERIES))
        // Having finished this book itself doesn't bring it back.
        assertEquals(false, DownloadRules.belongs(facts(1, finished = true), listOf(facts(1, finished = true)), AutoDownload.MY_SERIES))
        assertEquals(false, DownloadRules.belongs(facts(1, series = null), listOf(facts(2, series = null, here = true)), AutoDownload.MY_SERIES))
    }

    @Test fun `titles skip articles and authors sort by last name`() {
        assertEquals("iliad", sortTitle("The Iliad"))
        assertEquals("barron mira", sortAuthor("Mira Barron"))
        assertEquals("", sortAuthor(null))
    }

    @Test fun `progress and storage filters are independent`() {
        val b = listOf(book(1, title = "B"), book(2, title = "A", status = READING), book(3, title = "D", here = false), // 3 is still downloading.
            book(4, title = "C", here = false, added = 1).copy(absent = true), book(5, title = "E", here = false, added = 2, status = FINISHED).copy(absent = true), book(6, title = "F", status = FINISHED))
        fun ids(shelf: Shelf, where: Where) = BookSort.TITLE.sort(shelf.of(where.of(b))).map { it.bookId }
        assertEquals(listOf(2L), ids(Shelf.IN_PROGRESS, Where.ANYWHERE))
        assertEquals(listOf(2L, 1L, 4L, 3L, 5L, 6L), ids(Shelf.ALL, Where.ANYWHERE)); assertEquals(listOf(1L, 4L, 3L), ids(Shelf.NOT_STARTED, Where.ANYWHERE)); assertEquals(listOf(5L, 6L), ids(Shelf.FINISHED, Where.ANYWHERE))
        assertEquals(listOf(2L, 1L, 3L, 6L), ids(Shelf.ALL, Where.HERE)); assertEquals(listOf(1L, 3L), ids(Shelf.NOT_STARTED, Where.HERE)); assertEquals(listOf(6L), ids(Shelf.FINISHED, Where.HERE))
        assertEquals(listOf(4L, 5L), ids(Shelf.ALL, Where.ELSEWHERE)); assertEquals(listOf(4L), ids(Shelf.NOT_STARTED, Where.ELSEWHERE)); assertEquals(listOf(5L), ids(Shelf.FINISHED, Where.ELSEWHERE))
    }

    @Test fun `the big button says what happens next`() {
        val here = book(1)
        assertEquals(listOf(BookStep.READ, BookStep.CONTINUE, BookStep.READ), ReadStatus.entries.map { here.copy(status = it).step(online = false) })
        val away = here.copy(downloaded = false)
        assertEquals(BookStep.GET, away.copy(absent = true).step(true)); assertEquals(BookStep.TRY_AGAIN, away.copy(failed = true).step(true))
        assertEquals(BookStep.DOWNLOADING, away.step(true)); assertEquals(BookStep.WAITING_FOR_WIFI, away.step(false))
    }

    @Test fun `a gap in the numbers is named, but only after a whole number`() {
        val b = listOf(book(1, 1.0), book(2, 1.5), book(3, 3.0))
        assertEquals(2, SeriesRules.missingAfter(b[0], b)); assertNull(SeriesRules.missingAfter(b[1], b)); assertNull(SeriesRules.missingAfter(b[2], b))
        assertNull(SeriesRules.missingAfter(book(4, null), b)); assertNull(SeriesRules.missingAfter(book(5, 2.0), b))
    }
}
