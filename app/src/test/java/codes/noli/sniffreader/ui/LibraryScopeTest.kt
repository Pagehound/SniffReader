package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.pagehound.Destination
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.jsonObject
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.data.pagehound.str
import codes.noli.sniffreader.data.pagehound.UploadOptions
import codes.noli.sniffreader.domain.*
import org.junit.Assert.*
import org.junit.Test

class LibraryScopeTest {
    private val id = PAGEHOUND_IDS + 1
    private val text = LibraryBook(id, "Private text", "text", listOf("Writer"), seriesName = "Novels",
        seriesId = 7, coverPath = "book", downloaded = true, genres = listOf("Mystery"))
    private val spoken = LibraryBook(id, "Shared reading", "reading", listOf("Narrator"),
        audio = Audio("ph:-4", emptyList(), 360.0), hasText = false, coverPath = "audio", genres = listOf("Radio"))
    private val both = text.copy(audio = spoken.audio)
    private val local = LibraryBook(3, "Card", "card", listOf("Local"))
    private val library = Library(listOf(both, local), emptyMap(), SyncLine.NotYet, null, null,
        listOf(BookCollection(-1, "Included", false, listOf(both)), BookCollection(-2, "Shared", true, listOf(both))))
    private fun ui(scope: LibraryScope, reverse: Boolean = false) = ShelfUi(scope = scope, onScope = {},
        filterEdition = { if (it == id) EditionUi(
            ebook = HostedFormat("ebook", "Books", !reverse, 1, setOf(-1)),
            recording = HostedFormat("audio", "Voices", reverse, 2, setOf(-2)),
            textOnly = text, audioOnly = spoken, ebookSource = "Pagehound", audioSource = "Pagehound")
            else EditionUi(ebookSource = "Folder") })

    @Test fun scopePrecedesGroupingSearchCollectionsAndFormatAndRetainsLocalBooks() {
        assertEquals(listOf(both, local), library.scoped(ui(LibraryScope.ALL)).titles)
        for (reverse in listOf(false, true)) {
            val audio = ui(if (reverse) LibraryScope.PRIVATE else LibraryScope.SHARED, reverse)
            val ebook = ui(if (reverse) LibraryScope.SHARED else LibraryScope.PRIVATE, reverse)
            val heard = library.scoped(audio)
            assertEquals(listOf(spoken, local), heard.titles)
            assertEquals(listOf(text, local), library.scoped(ebook).titles)
            assertTrue(heard.collections.first().books.isEmpty())
            assertEquals(listOf(spoken), heard.collections.last().books)
            assertTrue(library.scoped(ebook).collections.last().books.isEmpty())
            assertTrue(SeriesRules.shelves(heard.titles, emptyMap()).isEmpty())
            assertEquals("Radio", Shelves.genres(heard.titles).single().name)
            val search = SearchIndex(heard.titles, emptyList(), Shelves.authors(heard.titles, emptyList()))
            assertTrue(search.find("Private").books.isEmpty())
            assertEquals(listOf(spoken), search.find("Narrator").books)
            assertTrue(library.browse(ebook, null, null, Where.AUDIO, Shelf.ALL).isEmpty())
            assertEquals(listOf(spoken), library.browse(audio, "Pagehound", null, Where.AUDIO, Shelf.ALL))
        }
        assertEquals(listOf(spoken), library.browse(ui(LibraryScope.ALL), null, "Voices", Where.ANYWHERE, Shelf.ALL))
    }

    @Test fun shareSeriesIncludesFinishedVolumesAndChecksEachFormatsOwnSeries() {
        val finished = text.copy(bookId = id + 1, seriesIndex = 1.0, status = ReadStatus.FINISHED)
        val unread = both.copy(seriesIndex = 2.0)
        val unavailable = text.copy(bookId = id + 2, seriesIndex = 3.0)
        val otherSeries = spoken.copy(seriesName = "Readings", seriesId = 9L)
        val all = library.copy(books = listOf(unread, unavailable, local, finished))
        fun volume(item: String) = HostedFormat(item, "Private", true, 1, actions = listOf("share"))
        val filters = ShelfUi(scope = LibraryScope.PRIVATE, onScope = {}, filterEdition = { key ->
            when (key) {
                id -> EditionUi(ebook = volume("second"), recording = volume("different"),
                    textOnly = unread.copy(audio = null), audioOnly = otherSeries)
                finished.bookId -> EditionUi(ebook = volume("first"))
                unavailable.bookId -> EditionUi(ebook = volume("denied").copy(actions = emptyList()))
                else -> EditionUi()
            }
        })
        val visible = all.browse(filters, null, null, Where.ANYWHERE, Shelf.UNREAD)
        assertFalse(finished in visible)
        assertEquals(listOf("first", "second"), all.shareableSeries("Novels", filters).map { it.item })
        assertEquals(listOf("different"), all.shareableSeries("Readings", filters).map { it.item })
    }

    @Test fun identicalReferencesGroupOnlyForAllBooksAndCanBeOpenedSeparately() {
        val other = text.copy(bookId = id + 1, title = "Shared file")
        val ui = ShelfUi(onScope = {}, filterEdition = { book ->
            EditionUi(ebook = HostedFormat("file$book", if (book == id) "Private" else "Home", book == id, 1,
                generation = "same-bytes"))
        })
        val files = library.copy(books = listOf(text, other))
        val all = files.scoped(ui)
        assertEquals(1, all.titles.size)
        assertEquals(id, all.copies.parent[other.bookId])
        assertEquals(listOf(text), files.scoped(ui.copy(scope = LibraryScope.PRIVATE)).titles)
        assertEquals(listOf(other), files.scoped(ui.copy(scope = LibraryScope.SHARED)).titles)
        assertEquals(2, all.books!!.size)
    }

    @Test fun anIdenticalStandaloneRecordingIsListedUnderThePairInAllBooks() {
        val other = spoken.copy(bookId = -id - 1, audio = spoken.audio!!.copy(itemId = "ph:-5"))
        val ui = ShelfUi(onScope = {}, filterEdition = { book ->
            EditionUi(recording = HostedFormat("recording$book", if (book != id) "Private" else "Home",
                book != id, 1, generation = "same-audio"))
        })
        val files = library.copy(books = listOf(both, other)).scoped(ui)
        assertEquals(listOf(both), files.titles)
        assertEquals(id, files.copies.parent[other.bookId])
    }

    @Test fun eitherPrivateFormatCanReplaceAnExistingMatchOnlyForThisReader() {
        fun edition(id: String, kind: String, private: Boolean, pair: String) =
            jsonObject("""{"id":"$id","kind":"$kind","generation":"g","pair":"$pair","pairRevision":4,
                "visibility":"${if (private) "private" else "shared"}","audienceRevision":${if (private) 5 else 0}}""")
        val ebook = edition("e", "epub", false, "a")
        val audio = edition("a", "audio", false, "e")
        val mine = edition("mine", "epub", true, "")
        val voice = edition("voice", "audio", true, "")
        val changeText = personalReplacement(mine, audio)!!
        assertEquals("a", changeText.str("other"))
        assertEquals(4L, changeText.long("otherBase"))
        assertEquals(5L, changeText.long("audienceRevision"))
        assertEquals(0L, changeText.long("otherAudienceRevision"))
        assertEquals(5L, personalReplacement(ebook, voice)!!.long("otherAudienceRevision"))
        assertNull(personalReplacement(ebook, audio))
        assertNull(personalReplacement(ebook, edition("other", "audio", false, "")))
        assertNull(personalReplacement(mine, voice))
        assertTrue(remoteAnalysis(mine, false, true, true, true, true, false, null, personal = true) {}.actions.isEmpty())
        assertTrue(remoteAnalysis(ebook, false, true, true, true, true, false, null, personal = true) {}.actions.isEmpty())
        assertEquals("Request analysis", remoteAnalysis(ebook, false, true, true, true, true, false, null) {}.actions.single().label)
    }

    @Test fun defaultsNeverSelectAnArbitraryOrFallbackSharedDestination() {
        val home = Destination("house", "Home", false)
        val work = Destination("work", "Work", false)
        val own = Destination("me", "Private", true)
        val choices = UploadOptions(listOf(home, own, work))
        assertNull(choices.initial(false, null))
        assertEquals(work, choices.initial(false, "Work"))
        assertEquals(own, choices.initial(true, "Work"))
        assertEquals(own, choices.copy(defaultPrivate = true).initial(false, null))
        assertNull(UploadOptions(listOf(home)).initial(true, null))
        assertNull(UploadOptions(listOf(home)).initial(false, "Work"))
        val paused = UploadOptions(listOf(home), defaultPrivate = true)
        assertNull(paused.initial(false, null))
        assertNull(paused.initial(false, "Home"))
    }
}
