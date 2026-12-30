package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.libraryBooks
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.BookWithState
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.Shelves
import codes.noli.sniffreader.domain.sortTitle

enum class LibraryScope(val label: String) { ALL("All books"), SHARED("Shared"), PRIVATE("Private") }

data class HostedFormat(
    val item: String, val library: String, val isPrivate: Boolean, val revision: Long,
    val collections: Set<Long> = emptySet(), val actions: List<String> = emptyList(),
    val generation: String = "",
)

/** The display id still opens the real pair. Only the visible format contributes to browsing. */
internal fun BookWithState.splitFormats(online: Boolean): Pair<LibraryBook, LibraryBook> {
    val r = requireNotNull(recording).recording
    val key = book.accountKey
    val textSeries = book.seriesId?.let { id -> seriesName?.let { SeriesEntity(key, id, it, sortTitle(it)) } }
    val text = libraryBooks(listOf(copy(recordings = emptyList())), listOfNotNull(textSeries)).single()
    val name = r.series
    val id = SeriesNames(emptyMap()).idOf(null, name)
    val series = if (name != null && id != null) listOf(SeriesEntity(key, id, name, sortTitle(name))) else emptyList()
    val audio = BookEntity(key, book.bookId, r.itemId, r.title, sortTitle(r.title), r.authors, r.description,
        r.addedAt, id, r.number, coverFile = r.coverFile, downloadState = DownloadState.ABSENT, tags = r.genres, hasText = false)
    val row = BookWithState(audio, name, null, null, null, null, null, null, null, recordings)
    return text to libraryBooks(listOf(row), series, online).single()
}

/** Series sharing spans the whole catalog. A paired format can belong to a different series. */
internal fun Library.shareableSeries(name: String, ui: ShelfUi): List<HostedFormat> {
    val volumes = mutableListOf<Pair<LibraryBook, HostedFormat>>()
    fun include(book: LibraryBook, format: HostedFormat?) {
        if (format?.isPrivate == true && "share" in format.actions && book.seriesName.equals(name, ignoreCase = true))
            volumes.add(book to format)
    }
    for (book in books.orEmpty()) {
        val info = ui.filterEdition(book.bookId)
        if (book.hasText) include(info.textOnly ?: book, info.ebook)
        if (book.audio != null) include(info.audioOnly ?: book, info.recording)
    }
    return volumes.sortedWith { a, b -> SeriesRules.order.compare(a.first, b.first) }
        .map { it.second }.distinctBy { it.item }
}

internal fun Library.scoped(ui: ShelfUi, branch: String? = null): Library {
    if (books == null) return this
    if (ui.scope == LibraryScope.ALL && branch == null) {
        if (ui.onScope == null) return this
        // Only group matching identities returned to this reader. Never assign another edition's
        // pairing, place or cache keys to the chosen parent. Scoped views retain the original IDs.
        val hosts = books.flatMap { book ->
            val info = ui.filterEdition(book.bookId)
            listOfNotNull(
                info.ebook?.takeIf { book.hasText && it.generation.isNotBlank() }?.let { (true to it.generation) to (book to it) },
                info.recording?.takeIf { book.audio != null && it.generation.isNotBlank() }?.let { (false to it.generation) to (book to it) },
            )
        }.groupBy({ it.first }, { it.second })
        val parents = mutableMapOf<Long, Long>()
        for (group in hosts.values) {
            if (group.none { it.second.isPrivate } || group.all { it.second.isPrivate }) continue
            val preferred = group.maxWith(compareBy<Pair<LibraryBook, HostedFormat>> { it.first.hasText && it.first.audio != null }
                .thenBy { it.second.isPrivate }).first.bookId
            // A recording can be a companion on one row and standalone on another. Never hide
            // a different reciprocal pair on the strength of only one matching file.
            for ((book, _) in group) if (book.bookId != preferred && (!book.hasText || book.audio == null))
                parents[book.bookId] = preferred
        }
        if (parents.isEmpty()) return this
        val links = copies.parent.mapValues { parents[it.value] ?: it.value } + parents
        return copy(copies = copies.copy(parent = links))
    }
    val changed = mutableSetOf<Long>()
    val membership = mutableMapOf<Long, Set<Long>>()
    fun include(format: HostedFormat?, hosted: Boolean): Boolean = when {
        !hosted -> branch == null
        format == null -> false
        branch != null && branch != format.library -> false
        ui.scope == LibraryScope.ALL -> true
        else -> format.isPrivate == (ui.scope == LibraryScope.PRIVATE)
    }
    val selected = books.mapNotNull { book ->
        val info = ui.filterEdition(book.bookId)
        val text = book.hasText && include(info.ebook, book.bookId >= PAGEHOUND_IDS)
        val audio = book.audio != null && include(info.recording, book.audio.itemId.startsWith("ph:"))
        val result = when {
            !text && !audio -> null
            text == book.hasText && audio == (book.audio != null) -> book
            text -> info.textOnly
            else -> info.audioOnly
        }
        if (result !== book) changed.add(book.bookId)
        if (result != null && (info.ebook != null || info.recording != null)) {
            membership[book.bookId] = listOfNotNull(info.ebook.takeIf { text }, info.recording.takeIf { audio })
                .flatMapTo(mutableSetOf()) { it.collections }
        }
        result
    }
    val byId = selected.associateBy { it.bookId }
    val shelves = collections.map { shelf ->
        shelf.copy(books = shelf.books.mapNotNull { b ->
            byId[b.bookId]?.takeIf { shelf.id >= 0 || membership[b.bookId]?.contains(shelf.id) == true }
        }.sortedWith(Shelves.inShelf))
    }
    return copy(books = selected, collections = shelves, copies = copies.without(changed))
}
