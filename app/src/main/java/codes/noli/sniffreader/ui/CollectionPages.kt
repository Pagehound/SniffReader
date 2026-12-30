package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.domain.BookCollection
import codes.noli.sniffreader.domain.GenreShelf
import codes.noli.sniffreader.domain.Genres
import codes.noli.sniffreader.domain.oneLine
import codes.noli.sniffreader.domain.LibraryBook

data class CollectionActions(
    /** Makes one, with this book in it. */
    val onCreate: (name: String, bookId: Long?) -> Unit = { _, _ -> },
    val onRename: (id: Long, name: String) -> Unit = { _, _ -> },
    val onDelete: (id: Long) -> Unit = {},
    val onSet: (id: Long, bookId: Long, inside: Boolean) -> Unit = { _, _, _ -> },
)

@Composable
fun CollectionScreen(c: BookCollection, others: List<String>, actions: CollectionActions, pages: BookActions, askAtStart: Boolean = false) =
    ShelfScreen(c.name, c.books, others, joins = false, "Delete this collection? Its books stay.", "Delete collection", pages, askAtStart,
        onRename = if (c.shared) null else { name -> actions.onRename(c.id, name) }, onDelete = { actions.onDelete(c.id) })

@Composable
fun GenreScreen(genre: GenreShelf, others: List<String>, actions: DetailActions, pages: BookActions, askAtStart: Boolean = false) {
    val ids = genre.books.mapTo(mutableSetOf()) { it.bookId }
    ShelfScreen(genre.name, genre.books, others, joins = true, "Take \u201c${genre.name}\u201d off ${if (genre.books.size == 1) "this book" else "these ${genre.books.size} books"}? The books stay.", "Delete genre", pages, askAtStart,
        onRename = if (genre.books.any { kotlin.math.abs(it.bookId) >= codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS }) null
            else { name -> actions.onRenameGenre(genre.name, name, ids) }, onDelete = { actions.onDeleteGenre(genre.name, ids) })
}

/** The books of a collection or a genre, which she can rename and delete. No [onRename]: it isn't hers to change. */
@Composable
private fun ShelfScreen(name: String, books: List<LibraryBook>, others: List<String>, joins: Boolean, question: String, delete: String, pages: BookActions, askAtStart: Boolean,
    onRename: ((String) -> Unit)?, onDelete: () -> Unit) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    var asking by rememberSaveable { mutableStateOf(askAtStart) }
    val page = rememberSaveable { mutableIntStateOf(0) } // Up here, so it's still the same page after Rename.
    if (renaming && onRename != null) return NameScreen("Rename $name", "Save", name, others, { renaming = false }, joins, if (joins) { t -> Genres.tidy(t, others) } else BookCollection::tidy) { renaming = false; onRename(it) }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(name, pages.onBack) { if (!asking) pages.Filters() }
        if (!joins && !asking) ActiveLibraryScope()
        if (asking && onRename != null) {
            Column(Modifier.padding(start = 68.dp, end = Dim.margin, bottom = 16.dp)) {
                Label(question)
                Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(12.dp)) {
                    SrButton(delete, { onDelete(); pages.onBack() }, primary = true)
                    SrButton("Keep it", { asking = false })
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(start = 68.dp, end = Dim.margin, bottom = 16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Label(if (books.isEmpty()) "Empty" else books(books.size), Type.quiet, Modifier.weight(1f))
                if (onRename == null) Label(if (joins) "Edit on each book" else "Shared with you", Type.quiet) else {
                    SrButton("Rename", { renaming = true })
                    SrButton("Delete", { asking = true })
                }
            }
        }
        if (books.isEmpty() && pages.filtered) Label("No matches", modifier = Modifier.padding(horizontal = 68.dp))
        else if (books.isEmpty() && onRename != null) Label("Add books from their own page, under Collections.", modifier = Modifier.padding(horizontal = 68.dp))
        else if (books.isNotEmpty()) BookGrid(books, name, pages.onBook, page)
    }
}

/** Which collections a book is in. Each tap counts at once. */
@Composable
fun BookCollectionsScreen(book: LibraryBook, all: List<BookCollection>, actions: CollectionActions, onBack: () -> Unit) {
    var naming by rememberSaveable { mutableStateOf(false) }
    val page = rememberSaveable { mutableIntStateOf(0) }
    val own = all.filter { !it.shared }
    if (naming) return NameScreen("New collection", "Create", "", own.map { it.name }, { naming = false }, tidy = BookCollection::tidy) { naming = false; actions.onCreate(it, book.bookId) }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Collections", onBack)
        Label(book.title, Type.quiet, Modifier.padding(start = 68.dp, bottom = 16.dp), lines = 1)
        Box(Modifier.weight(1f)) {
            if (own.isEmpty()) Label(
                if (all.any { it.shared }) "Shared collections are read-only here. Create a personal collection to add this book."
                else "Create a collection to add this book.",
                modifier = Modifier.padding(horizontal = 68.dp),
            )
            else PagedGrid(own, Across.LIST, 68.dp, page, Modifier.fillMaxSize().padding(horizontal = Dim.margin)) { c ->
                val inside = c.books.any { it.bookId == book.bookId }
                Row(Modifier.fillMaxSize().toggleable(inside, role = Role.Checkbox) { actions.onSet(c.id, book.bookId, it) }, verticalAlignment = Alignment.CenterVertically) {
                    CheckBox(inside)
                    Label(c.name, Type.tile, Modifier.weight(1f).padding(horizontal = 16.dp), lines = 1)
                    Label(if (c.books.isEmpty()) "Empty" else books(c.books.size), Type.quiet)
                }
            }
        }
        val shared = all.filter { it.shared && it.books.any { b -> b.bookId == book.bookId } }.joinToString(", ") { it.name }
        if (shared.isNotEmpty()) Label("Also in $shared, shared with you.", Type.quiet, Modifier.padding(horizontal = Dim.margin, vertical = 4.dp), lines = 1)
        SrButton("New collection", { naming = true }, Modifier.padding(horizontal = Dim.margin).padding(top = 8.dp, bottom = 20.dp), primary = own.isEmpty())
    }
}

@Composable
fun CheckBox(on: Boolean) = Box(Modifier.size(32.dp).then(if (on) Modifier.background(Ink.Black) else Modifier.border(Dim.stroke, Ink.Black)), Alignment.Center) {
    if (on) GlyphMark(Glyph.CHECK, 26.dp, Ink.White)
}

/**
 * Asks for one name. One that's taken can't be used, and it says so instead of failing later. With [joins] it can, and
 * says what happens. [tidy] is how the name will be kept, so that's what is checked.
 */
@Composable
fun NameScreen(title: String, done: String, start: String, taken: List<String>, onBack: () -> Unit, joins: Boolean = false, tidy: (String) -> String = ::oneLine,
    validate: (String) -> String? = { null }, onDone: (String) -> Unit) {
    BackHandler(onBack = onBack) // Only out of here, not off the page below.
    val text: TextFieldState = rememberTextFieldState(start)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val name = tidy(text.text.toString())
    val exists = !name.equals(start, ignoreCase = true) && taken.any { it.equals(name, ignoreCase = true) }
    val issue = if (name.isNotEmpty()) validate(name) else null
    val ready = name.isNotEmpty() && issue == null && (joins || !exists)
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime)) {
        ScreenHeader(title, onBack)
        Column(Modifier.padding(horizontal = 68.dp)) {
            LineField(text, "Name", Modifier.focusRequester(focus)) { if (ready) onDone(name) }
            Label(issue ?: if (!exists) " " else if (joins) "You already have \u201c$name\u201d. The two become one." else "You already have one called \u201c$name\u201d.", modifier = Modifier.padding(top = 10.dp, bottom = 10.dp))
            SrButton(done, { onDone(name) }, primary = true, enabled = ready)
        }
    }
}
