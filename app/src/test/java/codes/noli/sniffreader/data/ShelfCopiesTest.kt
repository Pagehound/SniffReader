package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.BookWithState
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.RecordingWithState
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import codes.noli.sniffreader.domain.Recency
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShelfCopiesTest {
    private val id = PAGEHOUND_IDS + 77
    private val saga = SeriesEntity("dev", 7, "The Letters", "letters")
    private val voice = RecordingEntity("dev", "ph:-3", id, "Slack Water", "Mary Shaw", "John Green",
        null, "", saga.name, 6.0, null, 7200.0, "", "", 1, 1, 1)
    private fun row(book: Long, r: RecordingEntity? = null): BookWithState {
        val remote = book >= PAGEHOUND_IDS
        val title = if (remote) "Slack Water (The Letters Series Book 6)" else "Slack Water"
        return BookWithState(BookEntity("dev", book, "uuid-$book", title, title, "Mary Shaw", null, 1,
            seriesId = if (remote) null else saga.seriesId, seriesIndex = if (remote) null else 6.0,
            downloadState = DownloadState.READY), if (remote) null else saga.name, null, null, null,
            null, true, null, null, listOfNotNull(r?.let { RecordingWithState(it, emptyList()) }))
    }

    private val paired = row(id, voice)
    private val previous = row(1, voice.copy(bookId = 1, itemId = "old"))
    private val folder = row(2)
    private fun group(vararg rows: BookWithState) =
        shelfCopies(libraryBooks(rows.toList(), listOf(saga)), rows.toList())

    @Test fun importedCopiesFollowOneCatalogEditionAcrossRenamesWithoutChangingAnyPlace() {
        val generation = "a".repeat(64)
        val old = row(1).let { it.copy(book = it.book.copy(uuid = "00000000-1234-4ABC-9199-333333333333"),
            status = ReadStatus.FINISHED, locatorJson = "previous") }
        val sd = folder.copy(book = folder.book.copy(fileSize = 45000L, partialMd5 = "1".repeat(32)))
        fun remote(n: Long) = row(n).let { it.copy(book = it.book.copy(title = "Revised title", lastModified = generation)) }
        val source = remote(id)
        val other = remote(id + 1)
        fun entry(n: Long, version: String = generation) = PagehoundEntry("dev", "uuid-$n", n, """
            {"id":"uuid-$n","kind":"epub","generation":"$version","aliases":[
                {"source":"ebook-copy-v1","id":"$generation:6399f7be22df0d3a5159368197d7cbf95196c1ba7c6997887f2534ba386f02c8"},
                {"source":"ebook-copy-v1","id":"$generation:7c3c7e007e0ae3d908d9ac2c35a4a048366570c4f840e015b81fe4adf4ea3473"}]}
        """)
        val rows = listOf(old, sd, source, other)
        val books = libraryBooks(rows, listOf(saga))
        val links = EditionAliases.from(listOf(entry(id)))
        val copies = shelfCopies(books, rows, links)
        assertEquals(mapOf(1L to id, 2L to id), copies.parent)
        assertEquals(listOf(id, id + 1), copies.titles(books).map { it.bookId })
        assertEquals(ReadStatus.FINISHED, copies.titles(books).first().status)
        assertNull(copies.titles(books).first().locator)
        assertEquals("previous", copies.titles(books.take(2)).first().locator)
        assertEquals(2, copies.titles(books.take(2)).size)
        assertEquals(ReadStatus.NOT_STARTED, copies.titles(books.drop(2)).first().status)
        for (invalid in listOf(listOf(entry(id), entry(id + 1)), listOf(entry(id, "c".repeat(64))),
            listOf(entry(id).copy(active = false)), listOf(entry(id).copy(item = "wrong")))) {
            assertEquals(emptyMap<Long, Long>(), shelfCopies(books, rows, EditionAliases.from(invalid)).parent)
        }
        val changed = listOf(old, source.copy(book = source.book.copy(lastModified = "b".repeat(64))))
        assertEquals(emptyMap<Long, Long>(), shelfCopies(libraryBooks(changed, listOf(saga)), changed, links).parent)
        val independent = listOf(old.copy(recordings = previous.recordings), source)
        assertEquals(emptyMap<Long, Long>(), shelfCopies(libraryBooks(independent, listOf(saga)), independent, links).parent)

        // A title match must not override a reviewed import, including a stale one.
        val same = other.copy(book = other.book.copy(title = old.book.title))
        val competing = listOf(old, same, source)
        val titles = libraryBooks(competing, listOf(saga))
        assertEquals(mapOf(1L to id + 1), shelfCopies(titles, competing).parent)
        assertEquals(mapOf(1L to id), shelfCopies(titles, competing, links).parent)
        val expired = EditionAliases.from(listOf(entry(id, "b".repeat(64))))
        assertEquals(emptyMap<Long, Long>(), shelfCopies(titles, competing, expired).parent)

        // Volume 6 already accounts for this host, even when its original title changed.
        val seventh = row(7).let { it.copy(book = it.book.copy(title = source.book.title, seriesIndex = 7.0)) }
        for (named in listOf(old, old.copy(book = old.book.copy(title = source.book.title)))) {
            val volumes = listOf(named, seventh, source)
            for (order in listOf(volumes, volumes.reversed())) {
                val all = libraryBooks(order, listOf(saga))
                assertEquals(mapOf(1L to id), shelfCopies(all, order, links).parent)
            }
        }
    }

    @Test fun shelfShowsOneJoinedTitleAndOtherCopiesKeepTheirOwnIds() {
        val rows = listOf(folder, previous, paired)
        val all = libraryBooks(rows, listOf(saga))
        val copies = shelfCopies(all, rows)
        val visible = copies.titles(all).single()
        assertEquals(id, visible.bookId)
        assertEquals("Slack Water", visible.title)
        assertEquals("slack water", visible.sortTitle)
        assertEquals(voice.itemId, visible.audio?.itemId)
        assertEquals(saga.name, visible.seriesName)
        assertEquals(6.0, visible.seriesIndex!!, 0.0)
        assertEquals(mapOf(1L to id, 2L to id), copies.parent)
        assertNull(all.last().seriesName)
        assertEquals(listOf(2L, 1L), copies.titles(all.take(2)).map { it.bookId })
        assertEquals("old", all[1].audio?.itemId)
    }

    @Test fun onlyAnExactCorroboratedVolumeSuffixCanSupplyMissingSeriesFields() {
        val host = row(id)
        for (title in listOf("Slack Water (The Letters Series Book 6)", "Slack Water (The Letters Book 6)")) {
            val rows = listOf(host.copy(book = host.book.copy(title = title)), folder, row(3))
            val books = libraryBooks(rows, listOf(saga))
            val copies = shelfCopies(books, rows)
            val shown = copies.titles(books).single()
            assertEquals("Slack Water", shown.title)
            assertEquals(saga.name, shown.seriesName)
            assertEquals(6.0, shown.seriesIndex!!, 0.0)
            assertEquals(title, copies.titles(books.take(1)).single().title)
            assertEquals(listOf(2L, 3L), copies.titles(books.drop(1)).map { it.bookId })
        }
        val conflicting = row(3).copy(book = row(3).book.copy(seriesIndex = 7.0))
        assertEquals(emptyMap<Long, Long>(), group(host, folder, conflicting).parent)
        val unknown = conflicting.copy(book = conflicting.book.copy(seriesId = null, seriesIndex = null), seriesName = null)
        assertEquals(emptyMap<Long, Long>(), group(host, folder, unknown).parent)
        val simple = row(id+1).let { it.copy(book = it.book.copy(title = "Slack Water")) }
        assertEquals(emptyMap<Long, Long>(), group(host, folder, simple).parent)
    }

    @Test fun noHostOrAmbiguousMatchesDoNotGroup() {
        val wrongNumber = row(id).let { it.copy(book = it.book.copy(title = "Slack Water (The Letters Series Book 5)")) }
        for (rows in listOf(listOf(folder, previous), listOf(folder, wrongNumber),
            listOf(folder, paired, row(id + 1, voice.copy(bookId = id + 1))),
            listOf(previous, paired.copy(book = paired.book.copy(title = "Slack Water (Other Book 4)"))))) {
            assertEquals(emptyMap<Long, Long>(), group(*rows.toTypedArray()).parent)
        }
    }

    @Test fun distinctVolumesAndIndependentRecordingsStayVisible() {
        val other = voice.copy(bookId = 2, itemId = "old")
        for (candidate in listOf(
            folder.copy(book = folder.book.copy(authors = "Mary Smith")),
            folder.copy(book = folder.book.copy(seriesIndex = 7.0)),
            row(2, other.copy(itemId = "folder:own")), row(2, other.copy(itemId = "ph:-2")),
            row(2, other.copy(separated = true)),
            row(2, other.copy(seconds = 3600.0))
        )) assertEquals(emptyMap<Long, Long>(), group(candidate, paired).parent)
    }

    @Test fun retainedRecordingOnlyRowsRequireOneMatchingPagehoundRecordingAndNeverSupplyItsPlace() {
        val track = voice.copy(files = "new\t7200.0\t4242")
        val host = row(id, track)
        val old = track.copy(itemId = "previous", bookId = -4, files = "old\t7200.0\t4242")
        fun previousAudio(r: RecordingEntity) = row(r.bookId, r).let {
            it.copy(book = it.book.copy(hasText = false, downloadState = DownloadState.ABSENT))
        }
        val rows = listOf(previousAudio(old), host)
        val copies = group(*rows.toTypedArray())
        assertEquals(mapOf(-4L to id), copies.parent)
        val all = libraryBooks(rows, listOf(saga))
        val finished = all.first().copy(status = ReadStatus.FINISHED, finishedAt = 123L)
        val shown = copies.titles(listOf(finished, all.last())).single()
        assertEquals(id, shown.bookId)
        assertEquals(ReadStatus.NOT_STARTED, shown.status)
        assertEquals(listOf(finished), copies.titles(listOf(finished)))
        for (different in listOf(old.copy(separated = true), old.copy(audio = DownloadState.READY),
            old.copy(audio = DownloadState.WAITING), old.copy(itemId = "folder:same"), old.copy(itemId = "ph:-45"),
            old.copy(narrators = "Another voice"), old.copy(authors = "Another author"), old.copy(files = ""),
            old.copy(files = "old\t7200.0\t1234"), old.copy(files = "old\t7190.0\t4242"))) {
            assertEquals(emptyMap<Long, Long>(), group(previousAudio(different), host).parent)
        }
        for (other in listOf(track.copy(number = 7.0), track.copy(series = "Other Letters"))) {
            val classified = row(id, other).let {
                it.copy(book = it.book.copy(seriesId = saga.seriesId, seriesIndex = 6.0), seriesName = saga.name)
            }
            assertEquals(emptyMap<Long, Long>(), group(previousAudio(old), classified).parent)
        }
        val second = row(id + 1, track.copy(bookId = id + 1, itemId = "ph:-4"))
        assertEquals(emptyMap<Long, Long>(), group(previousAudio(old), host, second).parent)
    }

    @Test fun oneFolderAndOnePreviousDownloadOfAnExactVolumeRemainAccessibleAfterAServerRename() {
        val hosted = row(id).let { it.copy(book = it.book.copy(title = "An independent edition")) }
        val sd = folder.copy(book = folder.book.copy(fileSize = 1234L))
        val previous = row(1).let { it.copy(book = it.book.copy(epubFile = "old.epub"),
            status = ReadStatus.READING, locatorJson = "old page", totalProgression = .42) }
        val rows = listOf(hosted, sd, previous)
        val books = libraryBooks(rows, listOf(saga))
        val copies = shelfCopies(books, rows)
        val visible = copies.titles(books)
        assertEquals(2, visible.size)
        assertEquals(mapOf(1L to 2L), copies.parent)
        assertEquals(1L, visible.last().readingCopyId)
        assertEquals(2L, visible.last().bookId)
        assertEquals(listOf(books.last()), copies.titles(books.takeLast(1)))
        assertEquals(1, SeriesRules.shelves(visible, emptyMap()).single().books.size)
        for (other in listOf(previous.copy(book = previous.book.copy(seriesIndex = 7.0)),
            previous.copy(book = previous.book.copy(fileSize = 100L)),
            previous.copy(book = previous.book.copy(textMd5 = "folder")),
            previous.copy(book = previous.book.copy(title = "Slack Water (The Letters Book 6)")),
            previous.copy(book = previous.book.copy(epubFile = null)),
            previous.copy(book = previous.book.copy(downloadState = DownloadState.ABSENT)),
            previous.copy(book = previous.book.copy(authors = "Another Author")),
            row(1, voice.copy(bookId = 1, itemId = "old")))) {
            assertEquals(emptyMap<Long, Long>(), group(hosted, sd, other).parent)
        }
        assertEquals(emptyMap<Long, Long>(), group(hosted, sd, previous, row(3)).parent)
        assertEquals(emptyMap<Long, Long>(), group(sd, previous).parent)
    }

    @Test fun localVolumeContinuesTheMostRecentlyReadCopyEvenWhenTheFolderWasFinished() {
        val hosted = row(id).let { it.copy(book = it.book.copy(title = "Another work")) }
        val sd = folder.copy(book = folder.book.copy(fileSize = 1234L, lastOpenedAt = 10),
            status = ReadStatus.READING, locatorJson = "folder page", totalProgression = .1)
        val old = row(1).let { it.copy(book = it.book.copy(epubFile = "old.epub", lastOpenedAt = 70),
            status = ReadStatus.READING, locatorJson = "previous page", totalProgression = .7) }
        fun title(local: BookWithState): LibraryBook {
            val rows = listOf(hosted, old, local)
            val books = libraryBooks(rows, listOf(saga))
            val copies = shelfCopies(books, rows)
            assertEquals(mapOf(1L to 2L), copies.parent)
            assertEquals(listOf(books[1]), copies.titles(listOf(books[1])))
            assertEquals(listOf(books[2]), copies.titles(listOf(books[2])))
            return copies.titles(books).single { it.bookId == 2L }
        }
        val done = sd.copy(book = sd.book.copy(lastOpenedAt = 90), status = ReadStatus.FINISHED, finishedAt = 90)
        for (local in listOf(sd, done)) {
            val current = title(local)
            assertEquals(1L, current.readingCopyId)
            assertEquals(BookStep.CONTINUE, current.step(false))
            assertEquals(ReadStatus.READING, current.status)
            assertEquals(.7, current.progress, 0.0)
            assertEquals(70L, current.lastOpenedAt)
            assertNull(current.finishedAt)
            assertEquals("folder page", current.locator)
            val moreRecent = current.copy(bookId = 8, readingCopyId = null, lastOpenedAt = 80)
            assertEquals(moreRecent, Recency.hero(listOf(current, moreRecent)))
            assertEquals(1L, Recency.hero(listOf(current))?.readingCopyId)
        }
        val returned = title(sd.copy(book = sd.book.copy(lastOpenedAt = 80)))
        assertNull(returned.readingCopyId)
        assertEquals(.1, returned.progress, 0.0)
        assertEquals(BookStep.CONTINUE, returned.step(false))
    }

    @Test fun oneSeriesVolumeEvenWhenOlderCopiesWereFinishedOrDownloaded() {
        val rows = (1..6).flatMap { n ->
            val name = "Letter $n"
            val v = voice.copy(title = name, number = n.toDouble(), bookId = id+n, itemId = "ph:-$n")
            fun copy(base: BookWithState, title: String, remote: Boolean = false) = base.copy(
                book = base.book.copy(title = title, seriesIndex = if (remote) null else n.toDouble()))
            listOf(copy(row(id+n, v), if (n in listOf(1,3,6)) "$name (The Letters Series Book $n)" else name, true),
                copy(row(n.toLong(), v.copy(itemId = "retired$n", bookId = n.toLong(), audio = DownloadState.READY)), name)
                    .copy(status = ReadStatus.FINISHED, totalProgression = 1.0, locatorJson = "previous", finishedAt = 42),
                copy(row(10L+n), name).copy(status = ReadStatus.FINISHED, totalProgression = 1.0, locatorJson = "folder"))
        }
        val books = libraryBooks(rows, listOf(saga))
        val copies = shelfCopies(books, rows)
        val titles = copies.titles(books)
        val series = SeriesRules.shelves(titles, emptyMap()).single()
        assertEquals(6, titles.size)
        assertEquals(6, series.finishedCount)
        assertNull(series.next)
        assertEquals((1..6).map { "Letter $it" }, series.books.map { it.title })
        assertEquals((1..6).map { "ph:-$it" }, series.books.map { it.audio!!.itemId })
        assertEquals(12, copies.parent.size)
        assertEquals(12, books.count { it.locator != null })
        assertEquals(6, books.count { it.status == ReadStatus.NOT_STARTED })
        assertEquals(6, copies.titles(books.filter { it.bookId > 10L && it.bookId <= 16L }).size)
        assertEquals(6, copies.titles(books.filter { it.bookId >= PAGEHOUND_IDS }).count { it.status == ReadStatus.NOT_STARTED })
    }

    @Test fun fullCastShelfCountsEachNumberOnceAndKeepsLocalFinishes() {
        val rows = (1..7).flatMap { n ->
            val title = "Letter $n"
            val audio = voice.copy(bookId = id+n, itemId = "ph:-$n", series = "${saga.name} (Full-Cast Editions)",
                title = "$title (Full-Cast Edition)", number = n.toDouble())
            val hosted = row(id+n, audio).let { it.copy(book = it.book.copy(title = title,
                authors = if (n == 1) "M. J. Shaw" else "M.J. Shaw")) }
            val old = row(n.toLong(), if (n == 2) audio.copy(bookId = 2, itemId = "old") else null)
            val finished = old.copy(book = old.book.copy(title = title, authors = "M.J. Shaw", seriesIndex = n.toDouble()),
                status = ReadStatus.FINISHED, locatorJson = "old-$n", totalProgression = 1.0)
            val sd = if (n in listOf(2, 3, 5)) row(10L+n).copy(
                book = finished.book.copy(bookId = 10L+n, fileSize = 120L)) else null
            listOfNotNull(hosted, finished, sd)
        }
        for (order in listOf(rows, rows.reversed())) {
            val all = libraryBooks(order, listOf(saga))
            val copies = shelfCopies(all, order)
            val shelf = SeriesRules.shelves(copies.titles(all), emptyMap()).single()
            assertEquals("The Letters (Full-Cast Editions)", shelf.name)
            assertEquals((1..7).map { id+it }, shelf.books.map { it.bookId })
            assertEquals(7, shelf.finishedCount)
            assertEquals(10, copies.parent.size)
            assertEquals(10, copies.titles(all.filter { it.bookId < PAGEHOUND_IDS }).size)
            assertEquals(7, all.count { it.locator != null })
            assertEquals(7, shelf.books.count { it.locator == null && it.audio != null })
        }
    }

    @Test fun fullCastNeedsOnePairedMatchingWorkAndAnExactVolume() {
        fun host(name: String = "The Letters (Full-Cast Editions)", number: Double? = 6.0, key: Long = id) =
            row(key, voice.copy(bookId = key, series = name, number = number)).let {
                it.copy(book = it.book.copy(title = "Slack Water"))
            }
        assertEquals(mapOf(2L to id), group(folder, host()).parent)
        val regular = row(id + 1, voice.copy(bookId = id + 1))
        assertEquals(mapOf(2L to id + 1), group(folder, host(), regular).parent)
        val cast = saga.copy(seriesId = 12, name = "The Letters (Full-Cast Editions)")
        val unpaired = host().let { it.copy(recordings = emptyList(), seriesName = cast.name,
            book = it.book.copy(seriesId = cast.seriesId, seriesIndex = 6.0)) }
        val rows = listOf(folder, unpaired)
        assertEquals(emptyMap<Long, Long>(), shelfCopies(libraryBooks(rows, listOf(saga, cast)), rows).parent)
        val split = voice.copy(series = "The Letters (Full-Cast Editions)", separated = true)
        assertEquals(emptyMap<Long, Long>(), group(folder, host().copy(recordings = row(id, split).recordings)).parent)
        for (other in listOf(host("Other Letters (Full-Cast Editions)"), host("The Letters (Companion)"),
            host(number = 7.0), host(number = null), host().let { it.copy(book = it.book.copy(title = "Another book")) },
            host().let { it.copy(book = it.book.copy(authors = "Other Writer")) })) {
            assertEquals(emptyMap<Long, Long>(), group(folder, other).parent)
        }
        assertEquals(emptyMap<Long, Long>(), group(folder, host(), host(key = id+1)).parent)
        assertEquals(emptyMap<Long, Long>(), group(folder.copy(book = folder.book.copy(seriesIndex = null)), host()).parent)
        val different = row(2, voice.copy(itemId = "folder:own", bookId = 2))
        assertEquals(emptyMap<Long, Long>(), group(different, host()).parent)
    }

    @Test fun remoteOnlyLibraryUsesNarrationSeriesWithoutChangingEbookMetadata() {
        val books = libraryBooks(listOf(paired), emptyList())
        val copies = shelfCopies(books, listOf(paired))
        val title = copies.titles(books).single()
        assertEquals(saga.name, SeriesRules.shelves(listOf(title), emptyMap()).single().name)
        assertEquals("Slack Water", title.title)
        assertNull(books.single().seriesName)
        assertEquals("Slack Water (The Letters Series Book 6)", books.single().title)
    }

    @Test fun unfinishedCopyHasItsOwnContinueActionAndKeepsItsPage() {
        val rows = listOf(folder.copy(status = ReadStatus.READING, locatorJson = "page", totalProgression = .28),
            paired.copy(book = paired.book.copy(downloadState = DownloadState.ABSENT)))
        val books = libraryBooks(rows, listOf(saga))
        val copies = shelfCopies(books, rows)
        val title = copies.titles(books).single()
        assertEquals(id, title.bookId)
        assertEquals(2L, title.readingCopyId)
        assertEquals(BookStep.CONTINUE, title.step(true))
        assertEquals("ph:-3", title.audio!!.itemId)
        assertNull(title.locator)
        assertEquals("page", books.first().locator)
        assertEquals(BookStep.GET, copies.display(books.last()).step(true))
    }

    @Test fun agreeingCopiesSupplyOneVolumeForTheCombinedShelfOnly() {
        val host = row(id).copy(book = paired.book.copy(title = "Slack Water"))
        val old = row(1).copy(status = ReadStatus.FINISHED, totalProgression = 1.0)
        val rows = listOf(host, old, folder)
        val books = libraryBooks(rows, listOf(saga))
        val copies = shelfCopies(books, rows)
        val title = copies.titles(books).single()
        assertEquals(id, title.bookId)
        assertEquals(saga.name, title.seriesName)
        assertEquals(6.0, title.seriesIndex!!, 0.0)
        assertEquals(ReadStatus.FINISHED, title.status)
        assertNull(title.audio)
        assertNull(copies.titles(books.take(1)).single().seriesName)
        assertEquals(2, copies.titles(books.drop(1)).size)
        val distinct = old.copy(book = old.book.copy(ownSeries = "The Other Letters", ownNumber = 6.0))
        assertEquals(emptyMap<Long, Long>(), group(host, distinct, folder).parent)
        assertEquals(emptyMap<Long, Long>(), group(host, old, folder, host.copy(book = host.book.copy(bookId = id + 1))).parent)
    }

    @Test fun unnumberedHostCannotAbsorbNumberedLocalVolumes() {
        val host = row(id).copy(book = paired.book.copy(title = "Slack Water"))
        val sequel = folder.copy(book = folder.book.copy(bookId = 3, seriesIndex = 7.0))
        assertEquals(emptyMap<Long, Long>(), group(folder, sequel, host).parent)
        val unnumbered = host.copy(book = host.book.copy(seriesId = saga.seriesId), seriesName = saga.name)
        assertEquals(emptyMap<Long, Long>(), group(folder, sequel, unnumbered).parent)
    }

    @Test fun unnumberedTextNeedsAnUnambiguousMatch() {
        val local = folder.copy(book = folder.book.copy(seriesId = null, seriesIndex = null), seriesName = null)
        val host = row(id).copy(book = paired.book.copy(title = "Slack Water"))
        assertEquals(mapOf(2L to id), group(local,host).parent)
        assertEquals(emptyMap<Long,Long>(), group(local,host,host.copy(book = host.book.copy(bookId = id+1))).parent)
    }

    private fun hosted(n: Long, title: String = "Slack Water", r: RecordingEntity? = null) =
        row(id + n, r?.copy(bookId = id + n)).let { it.copy(book = it.book.copy(title = title)) }
    private fun same(vararg links: Pair<Long, List<Long>>) = EditionAliases.from(links.map { (n, copies) ->
        PagehoundEntry("dev", "uuid-${id + n}", id + n, """{"id":"uuid-${id + n}","kind":"epub","generation":"g$n","copies":[${
            copies.joinToString(",") { "\"uuid-${id + it}\"" }}]}""")
    })

    @Test fun hostedEbooksWithTheSameTextAreOneBookWhateverTheirTitles() {
        val rows = listOf(hosted(1, "Renamed"), hosted(2, r = voice), hosted(3, "Another edition"), hosted(4, "Another book"))
        val books = libraryBooks(rows, listOf(saga))
        // Either side can carry the link, and links lead on to each other.
        for (links in listOf(same(1L to listOf(2L), 3L to listOf(1L)), same(1L to listOf(2L, 3L)),
            same(2L to listOf(1L), 1L to listOf(3L, 2L), 3L to listOf(1L)), same(3L to listOf(1L, 99L), 2L to listOf(1L)))) {
            val copies = shelfCopies(books, rows, links)
            assertEquals(mapOf(id + 1 to id + 2, id + 3 to id + 2), copies.parent)
            assertEquals(listOf(id + 2, id + 4), copies.titles(books).map { it.bookId })
            assertEquals(4, books.size)
            assertNull(books.first().audio)
        }
        // An older server sends no links, and an unknown edition adds none.
        for (links in listOf(same(), same(1L to emptyList()), same(1L to listOf(99L))))
            assertEquals(4, shelfCopies(books, rows, links).titles(books).size)
    }

    @Test fun theLastOpenedCopyLeadsWithoutNarrationAndEachKeepsItsPlace() {
        val first = hosted(1).let { it.copy(book = it.book.copy(lastOpenedAt = 10)) }
        val second = hosted(2).let { it.copy(book = it.book.copy(lastOpenedAt = 20), status = ReadStatus.READING,
            locatorJson = "page", totalProgression = .4) }
        val links = same(1L to listOf(2L))
        fun title(vararg rows: BookWithState): LibraryBook {
            val books = libraryBooks(rows.toList(), listOf(saga))
            return shelfCopies(books, rows.toList(), links).titles(books).single()
        }
        assertEquals(id + 2, title(first, second).bookId)
        assertEquals("page", title(first, second).locator)
        // Narration leads, but Continue opens the copy that was being read.
        val paired = hosted(1, r = voice)
        val shown = title(paired, second)
        assertEquals(id + 1, shown.bookId)
        assertEquals(id + 2, shown.readingCopyId)
        assertNull(shown.locator)
    }

    @Test fun aLocalCopyFollowsTheLeadingHostedCopy() {
        // Two hosted editions are ambiguous until the server says they are one text.
        val local = folder.copy(book = folder.book.copy(seriesId = null, seriesIndex = null), seriesName = null)
        val rows = listOf(local, hosted(1), hosted(2).let { it.copy(book = it.book.copy(lastOpenedAt = 5)) })
        val books = libraryBooks(rows, listOf(saga))
        assertEquals(emptyMap<Long, Long>(), shelfCopies(books, rows).parent)
        val copies = shelfCopies(books, rows, same(1L to listOf(2L)))
        assertEquals(mapOf(2L to id + 2, id + 1 to id + 2), copies.parent)
        assertEquals(listOf(id + 2), copies.titles(books).map { it.bookId })
    }
}
