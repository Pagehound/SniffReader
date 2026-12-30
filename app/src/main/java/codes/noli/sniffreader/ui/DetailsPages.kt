package codes.noli.sniffreader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import codes.noli.sniffreader.data.needsBinding
import codes.noli.sniffreader.domain.Genres
import codes.noli.sniffreader.domain.PagehoundGenres
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.SeriesShelf

data class DetailActions(
    val onGenre: (bookId: Long, genre: String, on: Boolean) -> Unit = { _, _, _ -> },
    val onRenameGenre: (from: String, to: String, ids: Set<Long>) -> Unit = { _, _, _ -> },
    val onDeleteGenre: (name: String, ids: Set<Long>) -> Unit = { _, _ -> },
    /** No name: in no series. No number: the next free one. */
    val onSeries: (bookId: Long, name: String?, number: Double?) -> Unit = { _, _, _ -> },
    val forAudience: ((Long) -> DetailActions)? = null,
)

enum class DetailStep { ALL, GENRE, SERIES, NEW_SERIES, NUMBER }

/** A book's series, number and genres. Each tap counts at once. */
@Composable
fun DetailsScreen(book: LibraryBook, books: List<LibraryBook>, series: List<SeriesShelf>, actions: DetailActions, onBack: () -> Unit, start: DetailStep = DetailStep.ALL) {
    var step by rememberSaveable { mutableStateOf(start) }
    val page = rememberSaveable { mutableIntStateOf(0) }
    val up = { step = if (step == DetailStep.NEW_SERIES) DetailStep.SERIES else DetailStep.ALL }
    BackHandler(enabled = step != DetailStep.ALL) { up() }
    val name = book.seriesName
    when (step) {
        DetailStep.ALL -> {}
        DetailStep.GENRE -> return NameScreen(
            "New genre", "Add", "", emptyList(), up, tidy = { Genres.tidy(it, emptyList()) },
            validate = { genre ->
                if (book.bookId.needsBinding && !PagehoundGenres.canAdd(genre)) "Choose a genre such as Mystery or History." else null
            },
        ) { up(); actions.onGenre(book.bookId, it, true) }
        DetailStep.SERIES -> return SeriesChoice(book, series, { step = DetailStep.NEW_SERIES }, up) { up(); actions.onSeries(book.bookId, it, null) }
        DetailStep.NEW_SERIES -> return NameScreen("New series", "Create", "", series.map { it.name }, up, tidy = SeriesRules::tidy) { step = DetailStep.ALL; actions.onSeries(book.bookId, it, null) }
        DetailStep.NUMBER -> if (name != null) return NumberScreen(book, series.firstOrNull { it.seriesId == book.seriesId }?.books.orEmpty(), up) { up(); actions.onSeries(book.bookId, name, it) }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Details", onBack)
        Label(book.title, Type.quiet, Modifier.padding(start = 68.dp, bottom = 16.dp), lines = 1)
        Row(Modifier.fillMaxWidth().padding(horizontal = Dim.margin)
            .drawBehind { drawRect(Ink.Black, size = Size(size.width, Dim.stroke.toPx())) },
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            QuietRow("Series", name ?: "None", Modifier.weight(2f)) { step = DetailStep.SERIES }
            if (name != null) QuietRow("Number", book.seriesIndex?.let(SeriesRules::number) ?: "None", Modifier.weight(1f)) { step = DetailStep.NUMBER }
        }
        Row(Modifier.fillMaxWidth().padding(start = Dim.margin, end = Dim.margin, top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Genres", Type.section, Modifier.weight(1f))
            SrButton("New genre", { step = DetailStep.GENRE })
        }
        val choices = remember(books, book.bookId) {
            val all = Genres.choices(books)
            if (book.bookId.needsBinding) all.filter(PagehoundGenres::canAdd) else all
        }
        PagedGrid(choices, Across.SHELVES, Dim.touch, page, Modifier.weight(1f).padding(horizontal = Dim.margin)) { g ->
            val on = g in book.genres
            Row(Modifier.fillMaxSize().toggleable(on, role = Role.Checkbox) { actions.onGenre(book.bookId, g, it) }, verticalAlignment = Alignment.CenterVertically) {
                CheckBox(on)
                Label(g, if (on) Type.strong else Type.body, Modifier.padding(start = 12.dp, end = 6.dp), lines = 1)
            }
        }
    }
}

@Composable
private fun SeriesChoice(book: LibraryBook, series: List<SeriesShelf>, onNew: () -> Unit, onBack: () -> Unit, onPick: (String?) -> Unit) = Column(Modifier.fillMaxSize()) {
    ScreenHeader("Series", onBack)
    Label(book.title, Type.quiet, Modifier.padding(start = 68.dp, bottom = 16.dp), lines = 1)
    val page = rememberSaveable { mutableIntStateOf(-1) }
    val all = listOf<SeriesShelf?>(null) + series
    PagedGrid(all, Across.LIST, 64.dp, page, Modifier.weight(1f).padding(horizontal = Dim.margin), startAt = all.indexOfFirst { it?.seriesId == book.seriesId }.coerceAtLeast(0)) { s ->
        val on = s?.seriesId == book.seriesId
        Row(Modifier.fillMaxSize().selectable(on, role = Role.RadioButton) { if (on) onBack() else onPick(s?.name) }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp)) { if (on) GlyphMark(Glyph.CHECK, 30.dp) }
            Label(s?.name ?: "Not in a series", if (s == null) Type.body else Type.tile, Modifier.weight(1f).padding(horizontal = 16.dp), lines = 1)
            if (s != null) Label(books(s.books.size), Type.quiet)
        }
    }
    SrButton("New series", onNew, Modifier.padding(horizontal = Dim.margin).padding(top = 8.dp, bottom = 20.dp))
}

/** 1, 2.5 or 0.5. A number another book has may be used; it says so. */
@Composable
private fun NumberScreen(book: LibraryBook, mates: List<LibraryBook>, onBack: () -> Unit, onDone: (Double) -> Unit) {
    val text = rememberTextFieldState(book.seriesIndex?.let(SeriesRules::number).orEmpty())
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val typed = text.text.toString().trim().replace(',', '.')
    val number = typed.takeIf { Regex("""\d{1,4}(\.\d{1,2})?""").matches(it) }?.toDouble()
    val other = mates.firstOrNull { it.bookId != book.bookId && it.seriesIndex == number && number != null }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime)) {
        ScreenHeader("Number in ${book.seriesName}", onBack)
        Column(Modifier.padding(horizontal = 68.dp)) {
            LineField(text, "Number", Modifier.focusRequester(focus), number = true) { number?.let(onDone) }
            Label(when { other != null -> "${other.title} is number ${SeriesRules.number(number!!)} too."; number == null && typed.isNotEmpty() -> "A number like 3 or 2.5."; else -> " " },
                modifier = Modifier.padding(top = 10.dp, bottom = 10.dp), lines = 1)
            SrButton("Save", { number?.let(onDone) }, primary = true, enabled = number != null)
        }
    }
}
