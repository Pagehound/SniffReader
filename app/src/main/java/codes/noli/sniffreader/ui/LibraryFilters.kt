package codes.noli.sniffreader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.domain.BookFormat
import codes.noli.sniffreader.domain.BookSort
import codes.noli.sniffreader.domain.Shelf
import codes.noli.sniffreader.domain.Where

private enum class FilterPage { OVERVIEW, LIBRARY, SOURCE, FORMAT, PROGRESS, SORT }

private val BookFormat.label get() = when (this) {
    BookFormat.ALL -> "All formats"
    BookFormat.EBOOK -> "Ebooks"
    BookFormat.AUDIOBOOK -> "Audiobooks"
    BookFormat.BOTH -> "Both formats"
    BookFormat.MISSING_EBOOK -> "Missing ebook"
    BookFormat.MISSING_AUDIOBOOK -> "Missing audiobook"
}

private val Shelf.label get() = when (this) {
    Shelf.ALL -> "Any progress"
    Shelf.NOT_STARTED -> "Not started"
    Shelf.IN_PROGRESS -> "In progress"
    Shelf.FINISHED -> "Finished"
}

private val Where.label get() = when (this) {
    Where.ANYWHERE -> "Any location"
    Where.HERE -> "On this device"
    Where.ELSEWHERE -> "Not on this device"
}

private val BookSort.label get() = when (this) {
    BookSort.TITLE -> "Title"
    BookSort.AUTHOR -> "Author"
    BookSort.RECENT -> "Last opened"
    BookSort.NEWEST -> "Date added"
}

@Composable
internal fun FilterButton(active: Boolean, open: () -> Unit) =
    GlyphButton(if (active) Glyph.FILTER_ON else Glyph.FILTER, "Filters", open)

@Composable
internal fun BookActions.Filters() {
    onFilters?.let { FilterButton(filtered, it) }
}

/** Group pages and search refine the books already in view, without changing their origin. */
@Composable
internal fun LibraryFilters(
    library: Library, formatState: MutableState<BookFormat>, progress: Shelf, onProgress: (Shelf) -> Unit,
    scope: Boolean = false, sourceState: MutableState<String?>? = null, branchState: MutableState<String?>? = null,
    place: Where = Where.ANYWHERE, onPlace: (Where) -> Unit = {}, sort: BookSort? = null,
    onSort: (BookSort) -> Unit = {}, close: () -> Unit,
) {
    val ui = LocalShelfUi.current
    var format by formatState
    val source = sourceState?.value
    val branch = branchState?.value
    val libraries = ui.sharedLibraries
    val sources = remember(library, ui.filterEdition) {
        library.books.orEmpty().flatMap { book ->
            val edition = ui.filterEdition(book.bookId)
            listOfNotNull(edition.ebookSource, edition.audioSource)
        }.distinct()
    }
    val location = library.books.orEmpty().any { it.away } || place != Where.ANYWHERE
    var page by rememberSaveable { mutableStateOf(FilterPage.OVERVIEW) }
    val title = when (page) {
        FilterPage.OVERVIEW -> "Filters"
        FilterPage.LIBRARY -> "Library"
        FilterPage.SOURCE -> "Source"
        FilterPage.FORMAT -> "Format"
        FilterPage.PROGRESS -> "Progress"
        FilterPage.SORT -> "Sort books"
    }
    PageSheet(title, { if (page == FilterPage.OVERVIEW) close() else page = FilterPage.OVERVIEW }) {
        when (page) {
            FilterPage.OVERVIEW -> {
                if (scope) {
                    if (ui.onScope == null) ui.onSignInAgain?.let { reconnect ->
                        TaskRow(ShelfTask("Sign in to see libraries", open = reconnect), glyph = Glyph.RECONNECT)
                    }
                    ui.onScope?.let { choose ->
                        Label("Scope", Type.strong, Modifier.withTheNext())
                        for (view in LibraryScope.entries) PickRow(view, ui.scope, view.label) {
                            branchState?.value = null
                            choose(it)
                        }
                    }
                    if (ui.scope != LibraryScope.PRIVATE && (libraries.size > 1 || branch != null))
                        TaskRow(ShelfTask("Library", if (branch == null) "All libraries" else libraries[branch] ?: "Unavailable") {
                            page = FilterPage.LIBRARY
                        })
                }
                TaskRow(ShelfTask("Format", format.label) { page = FilterPage.FORMAT })
                TaskRow(ShelfTask("Progress", progress.label) { page = FilterPage.PROGRESS })
                if (sort != null) TaskRow(ShelfTask("Sort books", sort.label) { page = FilterPage.SORT })
                if (scope && (sources.size > 1 || source != null || location)) {
                    val selected = listOfNotNull(source, place.takeUnless { it == Where.ANYWHERE }?.label)
                    TaskRow(ShelfTask("Source", selected.joinToString(", ").ifBlank { "All sources" }) { page = FilterPage.SOURCE })
                }
            }
            FilterPage.LIBRARY -> {
                PickRow<String?>(null, branch, "All libraries") { branchState?.value = null }
                for ((id, label) in libraries.entries.sortedBy { it.value }) {
                    PickRow<String?>(id, branch, label) {
                        ui.onScope?.invoke(LibraryScope.SHARED)
                        branchState?.value = it
                    }
                }
            }
            FilterPage.SOURCE -> {
                if (sources.size > 1 || source != null) {
                    PickRow<String?>(null, source, "All sources") { sourceState?.value = null }
                    sources.forEach { PickRow<String?>(it, source, it) { value -> sourceState?.value = value } }
                }
                if (location) {
                    if (sources.size > 1 || source != null) Section("Storage")
                    Where.entries.forEach { PickRow(it, place, it.label, onPlace) }
                }
            }
            FilterPage.FORMAT -> BookFormat.entries.forEach { PickRow(it, format, it.label) { value -> format = value } }
            FilterPage.PROGRESS -> Shelf.entries.forEach { PickRow(it, progress, it.label, onProgress) }
            FilterPage.SORT -> if (sort != null) BookSort.entries.forEach { PickRow(it, sort, it.label, onSort) }
        }
        FlowRow(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (page != FilterPage.OVERVIEW) SrButton("Back to filters", { page = FilterPage.OVERVIEW })
            else SrButton("Clear filters", {
                format = BookFormat.ALL
                onProgress(Shelf.ALL)
            }, enabled = format != BookFormat.ALL || progress != Shelf.ALL)
            SrButton("Show results", close, primary = true)
        }
    }
}
