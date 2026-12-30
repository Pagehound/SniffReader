package codes.noli.sniffreader.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import codes.noli.sniffreader.domain.AuthorShelf
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SearchIndex
import codes.noli.sniffreader.domain.SeriesShelf
import codes.noli.sniffreader.domain.byline
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** After this long without a key the results are drawn. On every key would flicker. */
private const val PAUSE = 500L

/** [text] belongs to the caller, so it's still there when she comes back from a book. */
@Composable
fun SearchScreen(text: TextFieldState, index: SearchIndex, actions: BookActions) {
    var asked by rememberSaveable { mutableStateOf(text.text.toString()) }
    LaunchedEffect(text) { snapshotFlow { text.text.toString() }.collectLatest { if (it != asked) { delay(PAUSE); asked = it } } }
    val found = remember(asked, index) {
        val from = System.nanoTime()
        index.find(asked).also { if (asked.isNotBlank()) SrLog.perf("search ms=${(System.nanoTime() - from) / 1_000_000} books=${it.books.size}") }
    }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Coming back from a book she wants to see the results, not the keyboard.
    LaunchedEffect(Unit) { if (text.text.isEmpty()) focus.requestFocus() }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = Dim.margin, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            GlyphButton(Glyph.BACK, "Back", { focusManager.clearFocus(); actions.onBack() })
            LineField(text, "Search", Modifier.weight(1f).focusRequester(focus), Glyph.SEARCH, ImeAction.Search,
                onClear = {
                    asked = ""
                    focus.requestFocus()
                    keyboard?.show()
                },
                onGo = { asked = text.text.toString(); focusManager.clearFocus() })
            actions.onFilters?.let { open ->
                FilterButton(actions.filtered) {
                    asked = text.text.toString()
                    focusManager.clearFocus()
                    open()
                }
            }
        }
        ActiveLibraryScope()
        val rows = remember(found) { found.series + found.authors + found.books }
        when {
            asked.isBlank() -> Label("Title, series, author or genre. \u201cthrone 3\u201d finds the third Throne of Glass.", Type.quiet, Modifier.padding(horizontal = 72.dp, vertical = 8.dp))
            rows.isEmpty() -> Label("Nothing found for \u201c${asked.trim()}\u201d.", modifier = Modifier.padding(horizontal = 72.dp, vertical = 8.dp))
            else -> {
                val page = rememberSaveable(asked) { mutableIntStateOf(-1) }
                var selected by rememberSaveable(asked) { mutableStateOf<String?>(null) }
                // Closing the keyboard changes how many rows fit. Keep the selected result
                // visible until the next explicit page turn, even if the shelf changed.
                val start = remember(rows, selected) {
                    selected?.let { key -> rows.indexOfFirst { resultKey(it) == key }.coerceAtLeast(0) } ?: 0
                }
                PagedGrid(rows, Across.LIST, 92.dp, page, Modifier.weight(1f).padding(horizontal = Dim.margin), startAt = start) { item ->
                    ResultRow(item, actions) {
                        selected = resultKey(item)
                        page.intValue = -1
                        focusManager.clearFocus()
                    }
                }
            }
        }
    }
}

private fun resultKey(item: Any): String = when (item) {
    is LibraryBook -> "book ${item.bookId}"
    is SeriesShelf -> "series ${item.name}"
    else -> "author ${(item as AuthorShelf).name}"
}

@Composable
private fun ResultRow(item: Any, actions: BookActions, onSelect: () -> Unit) {
    val book = item as? LibraryBook
    val shelf = item as? SeriesShelf
    val author = item as? AuthorShelf
    val shown = book ?: shelf?.let { it.next ?: it.books.first() } ?: author!!.books.first()
    Row(Modifier.fillMaxSize().clickable(role = Role.Button) {
        onSelect()
        when { book != null -> actions.onBook(book); shelf != null -> actions.onSeries(shelf.seriesId); else -> actions.onAuthor(author!!.name) }
    }, verticalAlignment = Alignment.CenterVertically) {
        if (author?.photo != null) Portrait(author.photo, 52.dp) else Cover(shown.coverPath, shown.title, 52.dp, finished = false, absent = false)
        Column(Modifier.weight(1f).padding(horizontal = 18.dp)) {
            Label(book?.title ?: shelf?.name ?: author!!.name, Type.tile, lines = 1)
            Label(when {
                book != null -> listOfNotNull(seriesLine(book), book.byline.ifEmpty { null }).joinToString(", ")
                shelf != null -> "Series, ${books(shelf.books.size)}"
                else -> "Author, ${books(author!!.books.size)}"
            }, Type.quiet, lines = 1)
        }
        when {
            book == null -> GlyphMark(Glyph.FORWARD, 26.dp)
            book.absent -> Box(Modifier.semantics { contentDescription = "Not on this device" }) { GlyphMark(Glyph.DOWNLOAD, 28.dp) }
            book.status == ReadStatus.FINISHED -> Box(Modifier.semantics { contentDescription = "Finished" }) { GlyphMark(Glyph.CHECK, 28.dp) }
            book.status == ReadStatus.READING -> Label(percent(book.progress), Type.strong)
        }
    }
}

/** One line of typing. */
@Composable
fun LineField(text: TextFieldState, description: String, modifier: Modifier = Modifier, glyph: Glyph? = null, action: ImeAction = ImeAction.Done,
    number: Boolean = false, onClear: () -> Unit = {}, onGo: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    BasicTextField(text, modifier.semantics { contentDescription = description }, textStyle = Type.body.copy(fontSize = 21.sp),
        keyboardOptions = KeyboardOptions(capitalization = if (glyph == null) KeyboardCapitalization.Sentences else KeyboardCapitalization.None, autoCorrectEnabled = false,
            keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text, imeAction = action),
        onKeyboardAction = KeyboardActionHandler { onGo() }, lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(Color.Transparent), interactionSource = interaction, // A blinking cursor is a refresh every half second.
        decorator = TextFieldDecorator { inner ->
            Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch).border(if (focused) 5.dp else Dim.stroke, Ink.Black).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                if (glyph != null) GlyphMark(glyph, 26.dp)
                Box(Modifier.weight(1f).padding(horizontal = if (glyph != null) 12.dp else 0.dp)) { inner() }
                if (text.text.isNotEmpty()) GlyphButton(Glyph.CLOSE, "Clear", { text.clearText(); onClear() }) else Box(Modifier.size(Dim.touch))
            }
        })
}
