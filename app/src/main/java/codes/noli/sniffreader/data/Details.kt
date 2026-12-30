package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.BookWithState
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.NativeCatalog
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.CwaWeb
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.Genres
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.PagehoundGenres
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun lines(s: String) = s.lines().filter { it.isNotEmpty() }

/** Visible books with their effective metadata. [reachable] reflects the most recent audio sync. */
internal fun libraryBooks(rows: List<BookWithState>, series: List<SeriesEntity>, reachable: Boolean = false): List<LibraryBook> {
    val names = SeriesNames(series.associate { it.seriesId to it.name })
    val books = rows.map { r ->
        val b = r.book
        val recording = r.recording?.recording
        val heard = r.recording?.state
        val audio = recording?.let { audio(it, heard!!, reachable, b.lastOpenedAt) }
        // One book, one status: read or heard. A recording heard to the end finishes only a book that's nothing else.
        val text = r.status ?: ReadStatus.NOT_STARTED
        val status = if (text == ReadStatus.FINISHED || !b.hasText && heard?.isDone == true) ReadStatus.FINISHED
            else if (text == ReadStatus.READING || audio?.heard == true) ReadStatus.READING else ReadStatus.NOT_STARTED
        // A Pagehound edition has explicit genres, including custom names and an intentionally empty list.
        // Neither a recording nor a lookup on another book in its series can supply a shared edit.
        val hosted = b.bookId.needsBinding
        val ownSeries = b.ownSeries?.takeUnless { hosted }
        val localAudio = recording?.takeUnless { hosted || it.itemId.startsWith("ph:") }
        val series = localAudio?.series
        val tags = lines(b.tags).let { if (localAudio != null && Genres.of(it).isEmpty()) it + lines(localAudio.genres) else it }.distinct()
        LibraryBook(
            bookId = b.bookId, title = b.title, sortTitle = b.sortTitle, authors = lines(b.authors), description = b.description?.ifBlank { null } ?: recording?.description,
            seriesId = names.idOf(b.seriesId, ownSeries, series), seriesName = names.nameOf(b.seriesId, ownSeries, series),
            seriesIndex = if (ownSeries != null) b.ownNumber else if (b.seriesId == null && series != null) localAudio.number else b.seriesIndex,
            coverPath = b.coverFile, downloaded = b.downloadState == DownloadState.READY,
            absent = b.downloadState == DownloadState.ABSENT, failed = b.downloadState == DownloadState.FAILED, removed = b.choice == Choice.REMOVED, addedAt = b.addedAt,
            lastOpenedAt = listOfNotNull(b.lastOpenedAt, audio?.lastListenedAt).maxOrNull(), status = status,
            progress = if (text == ReadStatus.NOT_STARTED && audio?.heard == true) audio.progress else r.totalProgression ?: 0.0,
            finishedAt = if (b.hasText) r.finishedAt else heard?.finishedAt, serverTimestamp = r.serverTimestamp, tags = tags,
            ownGenres = if (hosted) null else b.ownGenres?.let(::lines), foundGenres = if (hosted) emptyList() else lines(r.foundGenres.orEmpty()),
            hasText = b.hasText, audio = audio, locator = r.locatorJson, pageProgress = r.totalProgression ?: 0.0,
            genres = if (hosted) PagehoundGenres.display(tags) else emptyList(),
        )
    }
    if (books.none { it.bookId.needsBinding }) return Genres.fill(books)
    if (books.all { it.bookId.needsBinding }) return books
    val local = Genres.fill(books.filterNot { it.bookId.needsBinding }).associateBy { it.bookId }
    return books.map { local[it.bookId] ?: it }
}

private fun audio(r: RecordingEntity, s: ListeningState, reachable: Boolean, read: Long?) = Audio(r.itemId, lines(r.narrators), r.seconds, AudioText.files(r.files).sumOf { it.size }, s.seconds, s.status,
    here = r.audio == DownloadState.READY, onItsWay = r.audio == DownloadState.WAITING, failed = r.audio == DownloadState.FAILED, reachable, s.lastListenedAt, (s.lastListenedAt ?: 0) > (read ?: 0), r.proof, r.coverFile, r.chapters)

/** What she changes about a book: its genres, its series and its number. It counts here at once, and on the server when it can. */
class Details(
    private val dao: LibraryDao,
    private val accounts: AccountStore,
    private val cwa: CwaClient,
    private val web: CwaWeb,
    queueSend: suspend (accountKey: String) -> Unit,
) {
    private val edits = ShelfEdits(dao, accounts, queueSend)
    fun native(db: SniffDb, client: PagehoundClient, catalog: NativeCatalog) = edits.native(db, client, catalog)

    suspend fun setGenre(bookId: Long, genre: String, on: Boolean, audience: Long? = null) = change(bookId) { books ->
        val b = books.firstOrNull { it.bookId == bookId } ?: return@change
        val choices = Genres.choices(books)
        val name = if (bookId.needsBinding && genre in choices) genre else Genres.tidy(genre, choices).ifEmpty { return@change }
        if (on && bookId.needsBinding && !PagehoundGenres.canAdd(name)) return@change
        if ((name in b.genres) == on) return@change
        save(b, audience = audience, genres = if (on) b.genres + name else b.genres - name)
    }

    /** Bulk genre changes are local. Editing a shared edition requires choosing that edition explicitly. */
    suspend fun renameGenre(from: String, to: String, ids: Set<Long>? = null) = change { books ->
        val name = Genres.tidy(to, Genres.choices(books) - from).ifEmpty { return@change }
        if (name.equals(from, ignoreCase = true)) return@change
        for (b in books) if ((ids == null || b.bookId in ids) && from in b.genres) save(b, genres = b.genres.map { if (it == from) name else it })
    }

    suspend fun deleteGenre(name: String, ids: Set<Long>? = null) = change { books ->
        for (b in books) if ((ids == null || b.bookId in ids) && name in b.genres) save(b, genres = b.genres - name)
    }

    /** [name] null: in no series. [number] null: the next free one, or the one it has if it's in this series already. */
    suspend fun setSeries(bookId: Long, name: String?, number: Double? = null, audience: Long? = null) = change(bookId) { books ->
        val b = books.firstOrNull { it.bookId == bookId } ?: return@change
        val typed = name?.takeIf { n -> books.any { it.seriesName == n } } ?: SeriesRules.tidy(name.orEmpty())
        if (typed.isEmpty()) return@change if (b.seriesName != null) save(b, audience = audience, series = "") else Unit
        val mates = books.filter { it.bookId != bookId && it.seriesName.equals(typed, ignoreCase = true) }
        val kept = b.seriesIndex.takeIf { b.seriesName.equals(typed, ignoreCase = true) }
        val index = number ?: kept ?: SeriesRules.free(mates)
        if (!index.isFinite() || b.seriesName.equals(typed, ignoreCase = true) && b.seriesIndex == index) return@change
        save(b, audience = audience, series = mates.firstOrNull()?.seriesName ?: typed, number = index)
    }

    private suspend fun ShelfEdits.Change.save(
        b: LibraryBook, genres: List<String>? = null, series: String? = null, number: Double? = null, audience: Long? = null,
    ) {
        if (b.bookId.needsBinding) {
            modify { s -> edit(store, account, s, b.bookId, genres, series, number, audience) }
        } else if (genres != null) {
            dao.setOwnGenres(account.key, b.bookId, genres.distinct().joinToString("\n"), b.genres.joinToString("\n"))
        } else if (series != null) dao.setOwnSeries(account.key, b.bookId, series, number)
    }

    private suspend fun change(bookId: Long? = null, block: suspend ShelfEdits.Change.(List<LibraryBook>) -> Unit) {
        edits.change {
            val hosted = bookId?.needsBinding == true
            val rows = dao.library(account.key).filter { it.book.bookId.needsBinding == hosted }
            block(libraryBooks(rows, dao.series(account.key)))
        }
    }

    /** Once the server's series and numbers were read. The server's copy counts again where it says the same, if it was read after [since]. */
    suspend fun settle(account: Account, since: Long) {
        if (accounts.nativeOnly || account.nativeOnly) return
        val names = dao.series(account.key).associate { it.seriesId to it.name }
        val heard = dao.heardSeries(account.key).map { it.bookId }.toSet()
        for (b in dao.books(account.key)) {
            val own = b.ownSeries?.takeIf { b.hasText } ?: continue
            if ((b.detailsAt ?: 0) < since) continue
            if (own.isEmpty() && b.bookId in heard) continue // Without her choice its audiobook's series would come back.
            val same = own.equals(names[b.seriesId].orEmpty(), ignoreCase = true) && (own.isEmpty() || b.seriesIndex != null && b.ownNumber != null && Math.abs(b.seriesIndex - b.ownNumber) < 0.001)
            if (same) dao.settleSeries(account.key, b.bookId, own, b.ownNumber)
        }
    }

    // ---- the server ----

    private val sending = Mutex()

    /**
     * Sends what the server doesn't have, one book after the other. Each request makes the server rewrite the book's
     * file, so it reads first and sends only what's different. Whatever fails waits for the next time and holds up no
     * other book. [fresh]: the books whose series and number were just read; the others' wait, because an earlier
     * change may have arrived. Returns the books whose series or number was sent: those have to be read again.
     */
    suspend fun send(account: Account, fresh: Set<Long>): Set<Long> = sending.withLock {
        if (accounts.nativeOnly || account.nativeOnly) return@withLock emptySet()
        val pass = Pass(account, dao.series(account.key).associate { it.seriesId to it.name })
        val moved = HashSet<Long>()
        for (r in dao.library(account.key)) {
            if (!accounts.isCurrent(account)) break
            if (!r.book.hasText) continue // The server has never heard of it.
            val b = dao.book(account.key, r.book.bookId) ?: continue // She may have changed it since the pass began.
            val found = lines(r.foundGenres.orEmpty()).takeIf { b.ownGenres == null }.orEmpty()
            val none = Genres.of(lines(b.tags)).isEmpty()
            if (b.genresBefore != null || found.isNotEmpty() && none) orWait(b) { pass.sendGenres(b, b.ownGenres?.let(::lines) ?: found) }
            // It has genres on the server. If someone takes them off there, what we once found mustn't bring them back.
            else if (found.isNotEmpty()) dao.forgetFound(account.key, b.bookId)
            if (b.ownSeries != null && b.bookId in fresh) orWait(b) { if (pass.sendSeries(b, b.ownSeries)) moved += b.bookId }
        }
        moved
    }

    /** A strange answer about one thing holds up nothing else. */
    private suspend fun orWait(b: BookEntity, block: suspend () -> Unit) = try { block() } catch (e: ServerException.BadAnswer) { SrLog.w("details", "book ${b.bookId}: ${e.message}") } catch (e: ServerException.BadStatus) { SrLog.w("details", "book ${b.bookId}: ${e.message}") }

    private inner class Pass(private val account: Account, private val series: Map<Long, String>) {
        /** Every tag on the server. Asked for once, and only if a genre is new to a book. Without it nothing is added: a wrong spelling renames the tag for every book. */
        private var known: List<String>? = null
        private suspend fun known() = known ?: cwa.tags(account).also { known = it }

        suspend fun sendGenres(b: BookEntity, own: List<String>) {
            fun List<String>.has(g: String) = any { it.equals(g, ignoreCase = true) }
            val before = lines(b.genresBefore.orEmpty())
            if (own.isNotEmpty()) known() // Before the book is read, so nothing comes between reading and changing it.
            val there = cwa.details(account, b.uuid).tags
            val add = own.filter { !Genres.of(there).has(it) }
            val off = before.filter { !own.has(it) && Genres.of(there).has(it) }
            // Found online, but by now someone has given it a genre: that one counts.
            if (b.ownGenres == null && Genres.of(there).isNotEmpty()) { dao.setTags(account.key, b.bookId, there.joinToString("\n")); return dao.forgetFound(account.key, b.bookId) }
            val now = if (add.isEmpty() && off.isEmpty()) there else {
                val tags = Genres.change(there, add, off, known())
                if (!accounts.isCurrent(account)) return
                // She has just chosen herself. Her choice goes with the next pass.
                if (b.ownGenres == null && dao.book(account.key, b.bookId)?.ownGenres != null) return
                if (b.genresBefore != null) dao.widenGenresBefore(account.key, b.bookId, (before + add).distinct().joinToString("\n"))
                web.editBook(account, b.bookId, "tags", tags.joinToString(","))
                known = known().filter { k -> tags.none { it.equals(k, ignoreCase = true) } } + tags
                cwa.details(account, b.uuid).tags
            }
            dao.setTags(account.key, b.bookId, now.joinToString("\n"))
            if (b.ownGenres == null && Genres.of(now).isNotEmpty()) dao.forgetFound(account.key, b.bookId)
            val done = add.all { Genres.of(now).has(it) } && off.none { Genres.of(now).has(it) }
            if (done && b.ownGenres != null) dao.settleGenres(account.key, b.bookId, b.ownGenres)
            SrLog.i("details", "book ${b.bookId}: genres ${if (!done) "not taken over" else if (add.isEmpty() && off.isEmpty()) "were there" else "sent"}")
        }

        suspend fun sendSeries(b: BookEntity, own: String): Boolean {
            val other = !own.equals(series[b.seriesId].orEmpty(), ignoreCase = true)
            if (!accounts.isCurrent(account)) return false
            if (other) web.editBook(account, b.bookId, "series", series.values.firstOrNull { it.equals(own, ignoreCase = true) } ?: own)
            val number = b.ownNumber.takeIf { own.isNotEmpty() }
            // The book may have the number already from before it was in a series. Asking costs less than rewriting its file.
            val there = if (other && number != null) cwa.details(account, b.uuid).seriesIndex else b.seriesIndex
            val renumber = number != null && (there == null || Math.abs(there - number) >= 0.001)
            if (renumber && accounts.isCurrent(account)) web.editBook(account, b.bookId, "series_index", SeriesRules.number(number!!))
            if (other || renumber) SrLog.i("details", "book ${b.bookId}: series and number sent")
            return other || renumber
        }
    }
}
