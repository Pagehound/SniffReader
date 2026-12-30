package codes.noli.sniffreader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.data.Amount
import codes.noli.sniffreader.data.ReadingFont
import codes.noli.sniffreader.data.TextSettings
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.ListenStep
import codes.noli.sniffreader.domain.shortChapter
import codes.noli.sniffreader.reader.Trouble
import codes.noli.sniffreader.reader.VoiceLine

/** Where she is, as the reader shows it. [progress] is in the whole book. */
data class ReadingPlace(val chapter: String, val progress: Double)

data class ContentsRow(val title: String, val depth: Int, val current: Boolean)

/** The next book in the series, for the Finished screen. */
data class NextBook(val bookId: Long, val title: String, val number: String?, val cover: String?, val step: BookStep,
    /** Set when there's nothing to read, only to hear: how, and "Audiobook, 14 h 24 min". */
    val listen: ListenStep? = null, val length: String? = null)

object Zones {
    const val BAND = .12f
    const val BACK = .30f
}

val FOOTER = 44.dp

/** Under every page: the chapter, and how far she is. */
@Composable
fun ReaderFooter(place: ReadingPlace?, modifier: Modifier = Modifier) =
    Row(modifier.fillMaxWidth().height(FOOTER).background(Ink.White).padding(horizontal = Dim.margin), verticalAlignment = Alignment.CenterVertically) {
        if (place == null) return@Row
        Label(place.chapter, Type.quiet, Modifier.weight(1f).padding(end = 24.dp), lines = 1)
        Label(percent(place.progress), Type.quiet)
    }

/** White, and nothing goes through: a tap beside a button does nothing, instead of turning the page below. */
fun Modifier.sheet() = background(Ink.White).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }

/** A white sheet over part of the page. One thick edge tells them apart; the page itself stays as it is. */
@Composable
internal fun Edge() = Box(Modifier.fillMaxWidth().height(3.dp).background(Ink.Black))

data class ReaderMenuActions(
    val onLibrary: () -> Unit = {}, val onText: () -> Unit = {}, val onContents: () -> Unit = {}, val onChapter: (Int) -> Unit = {},
    val onListen: () -> Unit = {}, val onRead: () -> Unit = {}, val onAlong: () -> Unit = {},
)

@Composable
internal fun LibraryButton(onLibrary: () -> Unit) {
    Row(Modifier.height(Dim.touch).clickable(role = Role.Button, onClick = onLibrary).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp, Dim.touch), Alignment.Center) { GlyphMark(Glyph.LIBRARY, 30.dp) }
        Label("Library", Type.strong)
    }
}

@Composable
fun ReaderTopBar(title: String, actions: ReaderMenuActions, bookId: Long? = null, onBookmarks: (MarkCapture?) -> Unit = {}) {
    val ui = LocalShelfUi.current
    Column(Modifier.sheet()) {
        Row(Modifier.fillMaxWidth().height(80.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            LibraryButton(actions.onLibrary)
            Label(title, Type.tile, Modifier.weight(1f).padding(horizontal = 12.dp), lines = 1, align = TextAlign.Center)
            Box(Modifier.size(80.dp, Dim.touch).clickable(role = Role.Button, onClickLabel = "Change the text", onClick = actions.onText), Alignment.Center) { Label("Aa", Type.book) }
            if (bookId != null) GlyphButton(Glyph.BOOKMARK, "Bookmarks", { onBookmarks(ui.capture(bookId, false)) })
        }
        Edge()
    }
}

@Composable
fun ReaderBottomBar(place: ReadingPlace?, hasPrevious: Boolean, hasNext: Boolean, actions: ReaderMenuActions, mode: ReadingMode? = null, canListen: Boolean = true) = Column(Modifier.sheet()) {
    Edge()
    Column(Modifier.padding(horizontal = Dim.margin).padding(top = 14.dp, bottom = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label(place?.chapter.orEmpty(), Type.book, Modifier.weight(1f).padding(end = 24.dp), lines = 2)
            Label(percent(place?.progress ?: 0.0), Type.screen)
        }
        ProgressLine(place?.progress ?: 0.0, Modifier.fillMaxWidth().padding(top = 12.dp))
        if (mode != null) ModeBar(mode, actions.onRead, actions.onListen, actions.onAlong,
            Modifier.padding(top = 20.dp), inBook = true, canListen = canListen)
        Row(Modifier.fillMaxWidth().padding(top = if (mode != null) 12.dp else 20.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(12.dp)) {
            ChapterButton(Glyph.BACK, "Previous", hasPrevious, Modifier.weight(1f).fillMaxHeight()) { actions.onChapter(-1) }
            SrButton("Contents", actions.onContents, Modifier.weight(1f).fillMaxHeight(), margin = 8.dp)
            ChapterButton(Glyph.FORWARD, "Next", hasNext, Modifier.weight(1f).fillMaxHeight()) { actions.onChapter(1) }
        }
    }
}

/** At the first or last chapter the button goes away: a gray one would look like it still does something. */
@Composable
private fun ChapterButton(glyph: Glyph, word: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    if (!enabled) { Spacer(modifier); return }
    if (LocalConfiguration.current.screenWidthDp < 500) {
        SrButton("$word chapter", onClick, modifier, margin = 8.dp)
        return
    }
    SrButton(if (glyph == Glyph.BACK) "\u2039  $word chapter" else "$word chapter  \u203a", onClick, modifier, margin = 8.dp)
}

/** Covers the lower half, so she sees each change on the page above it. */
@Composable
fun TextPanel(text: TextSettings, onChange: ((TextSettings) -> TextSettings) -> Unit, onDone: () -> Unit) = Column(Modifier.sheet()) {
    Edge()
    Column(Modifier.padding(horizontal = Dim.margin).padding(top = 12.dp, bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Text", Type.section, Modifier.weight(1f))
            SrButton("Done", onDone)
        }
        TextRow("Font") {
            Choice(listOf(ReadingFont.LITERATA to "Literata", ReadingFont.ATKINSON to "Atkinson", ReadingFont.BOOK to "Book's own"), text.font,
                { f -> onChange { it.copy(font = f) } }, style = { if (it == ReadingFont.LITERATA) Type.tile else Type.strong })
        }
        TextRow("Size") {
            val last = TextSettings.SIZES.lastIndex
            StepButton(Glyph.MINUS, "Smaller", text.size > 0) { onChange { it.copy(size = (it.size - 1).coerceAtLeast(0)) } }
            Steps(text.size, last + 1)
            StepButton(Glyph.PLUS, "Larger", text.size < last) { onChange { it.copy(size = (it.size + 1).coerceAtMost(last)) } }
        }
        TextRow("Margins") { Choice(listOf(Amount.SMALL to "Narrow", Amount.MEDIUM to "Medium", Amount.LARGE to "Wide"), text.margins, { m -> onChange { it.copy(margins = m) } }) }
        TextRow("Line spacing") { Choice(listOf(Amount.SMALL to "Tight", Amount.MEDIUM to "Medium", Amount.LARGE to "Loose"), text.spacing, { l -> onChange { it.copy(spacing = l) } }) }
        TextRow("Right edge") { Choice(listOf(true to "Straight", false to "Ragged"), text.justified, { j -> onChange { it.copy(justified = j) } }) }
        TextRow("Bold") { Choice(listOf(false to "Off", true to "On"), text.bold, { b -> onChange { it.copy(bold = b) } }) }
    }
}

@Composable
internal fun TextRow(name: String, control: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), itemVerticalAlignment = Alignment.CenterVertically,
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(name, modifier = Modifier.widthIn(min = 88.dp).weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) { control() }
    }

/** Gone when there's no further to go, but its place stays, so nothing moves. */
@Composable
internal fun StepButton(glyph: Glyph, description: String, enabled: Boolean, onClick: () -> Unit) =
    GlyphButton(glyph, description, onClick, if (enabled) Modifier.border(Dim.stroke, Ink.Black, ButtonShape) else Modifier, enabled)

/** Fill the bars up to and including the selected text size. */
@Composable
internal fun Steps(size: Int, count: Int) =
    Row(Modifier.height(Dim.touch).padding(horizontal = 12.dp).clearAndSetSemantics {}, Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        repeat(count) { i ->
            val on = i <= size
            Box(Modifier.size(10.dp, (12 + 3 * i).dp).then(if (on) Modifier.background(Ink.Black) else Modifier.border(1.5.dp, Ink.Black)))
        }
    }

@Composable
fun ContentsScreen(
    rows: List<ContentsRow>, onPick: (Int) -> Unit, onBack: () -> Unit, bookId: Long? = null,
    audio: Boolean = false, chapterControls: @Composable () -> Unit = {},
) {
    val ui = LocalShelfUi.current
    var marks by remember(bookId, audio) { mutableStateOf(false) }
    var capture by remember(bookId, audio) { mutableStateOf<MarkCapture?>(null) }
    Box(Modifier.fillMaxSize().sheet()) {
        BehindSheet(marks) {
            Column(Modifier.fillMaxSize()) {
                ScreenHeader("Contents", onBack) {
                    if (bookId != null) GlyphButton(Glyph.BOOKMARK, "Bookmarks", {
                        capture = ui.capture(bookId, audio)
                        marks = true
                    })
                }
                chapterControls()
                ContentsRows(rows, onPick)
            }
        }
        if (marks && bookId != null) BookmarkSheet(bookId, capture) { marks = false }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ContentsRows(rows: List<ContentsRow>, onPick: (Int) -> Unit) {
    val start = rows.indexOfFirst { it.current }.coerceAtLeast(0)
    val page = remember { mutableIntStateOf(-1) }
    PagedGrid(rows.indices.toList(), Across.LIST, 68.dp, page, Modifier.weight(1f).padding(horizontal = Dim.margin), startAt = start) { i ->
        val row = rows[i]
        Row(Modifier.fillMaxSize().clickable(role = Role.Button) { onPick(i) }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(8.dp).fillMaxHeight(.6f).background(if (row.current) Ink.Black else Ink.White))
            Label(row.title, if (row.current) Type.strong else Type.body, Modifier.padding(start = (16 + 28 * row.depth.coerceAtMost(2)).dp), lines = 1)
        }
    }
}

/** Shown once, before her first page. */
@Composable
fun ReaderGuide(onStart: () -> Unit) = Column(Modifier.fillMaxSize().background(Ink.White).clickable(onClickLabel = "Start reading", onClick = onStart)) {
    @Composable fun Zone(name: String, detail: String?, modifier: Modifier) = Column(modifier, Arrangement.Center, Alignment.CenterHorizontally) {
        Label(name, Type.book, align = TextAlign.Center)
        if (detail != null) Label(detail, Type.quiet, Modifier.padding(top = 6.dp), align = TextAlign.Center)
    }
    Zone("Menu", null, Modifier.fillMaxWidth().weight(Zones.BAND))
    Edge()
    Row(Modifier.fillMaxWidth().weight(1 - 2 * Zones.BAND)) {
        Zone("Previous\npage", null, Modifier.fillMaxHeight().weight(Zones.BACK))
        Box(Modifier.width(3.dp).fillMaxHeight().background(Ink.Black))
        Zone("Next page", "Swiping and the buttons\non the side work too.\n\nTap anywhere to start.", Modifier.fillMaxHeight().weight(1 - Zones.BACK))
    }
    Edge()
    Zone("Menu", null, Modifier.fillMaxWidth().weight(Zones.BAND))
}

/** Another device is further, or elsewhere. Reading on without answering is fine: it's asked again next time. */
@Composable
fun PlaceQuestion(progress: Double, onGo: () -> Unit, onStay: () -> Unit) = PageLine("Your other device is at ${percent(progress)}.", "Go to ${percent(progress)}" to onGo, "Stay here" to onStay)

/** One sentence over the bottom of the page, and what she can do about it. */
@Composable
fun PageLine(text: String, vararg actions: Pair<String, () -> Unit>) = Column(Modifier.sheet()) {
    Edge()
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 14.dp), Arrangement.spacedBy(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Label(text, Type.body, Modifier.widthIn(min = 200.dp).weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { for ((name, act) in actions) SrButton(name, act, margin = 16.dp) } // Side by side, also below the sentence.
    }
}

/** What there is to say about the voice and the page. [chapter]: the one on the page. */
@Composable
fun VoiceLines(line: VoiceLine, chapter: String?, isAway: Boolean, actions: VoiceLineActions) {
    fun to(name: String?) = name?.let(::shortChapter)
    when (line) {
        VoiceLine.None -> if (isAway) PageLine("The voice is on another page.", "Go back to it" to actions.onComeBack, "Listen from here" to actions.onListenHere)
        is VoiceLine.Went -> if (line.was != null && line.was != chapter) PageLine("You listened to here. Your last page was in ${to(line.was)}.", "Back to ${to(line.was)}" to { actions.onBack(true) }, "Stay here" to { actions.onBack(false) })
            else PageLine("You listened to here. Your last page was earlier${line.was?.let { " in ${to(it)}" }.orEmpty()}.", "Back to that page" to { actions.onBack(true) }, "Stay here" to { actions.onBack(false) })
        is VoiceLine.Ask -> PageLine(line.at?.let { "The audio is at ${to(it)}." } ?: "The audio is at another place.", (line.at?.let { "Go to ${to(it)}" } ?: "Go there") to { actions.onAnswer(true) }, "Stay here" to { actions.onAnswer(false) })
        is VoiceLine.Elsewhere -> if (line.shown.finished) PageLine("On your other device you finished it.", "Mark finished" to { actions.onAnswer(true) }, "Stay here" to { actions.onAnswer(false) })
            else (to(line.at) ?: moment(line.shown.seconds)).let { at -> PageLine("Your other device is at $at.", "Go to $at" to { actions.onAnswer(true) }, "Stay here" to { actions.onAnswer(false) }) }
        VoiceLine.Finding -> PageLine("Finding this page in the audio", "Cancel" to actions.onCancel)
        is VoiceLine.NotFound -> if (line.folder) PageLine("The audiobook folder can’t be read.", "Check folder" to actions.onFolder, "Not now" to actions.onCancel)
            else if (line.offline) PageLine("The server can't be reached. Check that Wi-Fi is on.", "Try again" to actions.onListenHere, "Not now" to actions.onCancel)
            else PageLine("This page wasn't found in the audio.", (line.at?.let { "Listen from ${to(it)}" } ?: "Listen from the start") to actions.onListenThere, "Not now" to actions.onCancel)
    }
}

data class VoiceLineActions(val onAnswer: (there: Boolean) -> Unit = {}, val onBack: (toHers: Boolean) -> Unit = {}, val onComeBack: () -> Unit = {}, val onListenHere: () -> Unit = {}, val onListenThere: () -> Unit = {}, val onCancel: () -> Unit = {}, val onFolder: () -> Unit = {})

@Composable
fun ReaderProblem(title: String, trouble: Trouble?, onDownload: () -> Unit, onLibrary: () -> Unit) =
    Column(Modifier.fillMaxSize().sheet().padding(horizontal = 56.dp), Arrangement.Center) {
        Label("Couldn't open this book", Type.screen)
        Label(title, Type.book, Modifier.padding(top = 16.dp))
        Label(when (trouble) {
            Trouble.FILE -> "The file may be damaged. Downloading it again usually helps, and your place is kept."
            Trouble.FOLDER -> "Its file can't be read right now. Your place is kept."
            Trouble.SPACE -> "There's not enough space to open this book. Your place is kept."
            null -> "Go back to the library and open it again. Your place is kept."
        }, modifier = Modifier.padding(top = 12.dp))
        FlowRow(Modifier.padding(top = 28.dp), Arrangement.spacedBy(16.dp), Arrangement.spacedBy(12.dp)) {
            if (trouble == Trouble.FILE) SrButton("Download again", onDownload, primary = true, glyph = Glyph.DOWNLOAD)
            SrButton("Back to library", onLibrary)
        }
    }

/** [onRemove] is null for a folder: her files are hers. */
data class FinishedActions(val onNext: () -> Unit = {}, val onLibrary: () -> Unit = {}, val onRemove: (() -> Unit)? = {}, /** After the voice has finished it: back to her own page, and what the button says. */ val onBack: Pair<String, () -> Unit>? = null, val ebookOnly: Boolean = false)

/**
 * [next] is null when nothing is left to read in the series. [missing] names a gap right after this book:
 * "Book 4 of The Tidewater Letters isn't in the library."
 */
@Composable
fun FinishedScreen(title: String, series: String?, next: NextBook?, missing: String?, actions: FinishedActions, bookId: Long? = null, listened: Boolean = false) {
    var rating by rememberSaveable(bookId) { mutableStateOf(false) }
    val info = bookId?.let { LocalShelfUi.current.edition(it) }
    val audioRating = listened && info?.mixed == true
    var offer by rememberSaveable(bookId) { mutableStateOf(false) }
    LaunchedEffect(bookId, info?.offerRating) {
        if (!offer && info?.offerRating == true) {
            offer = true
            info.onRatingShown?.invoke()
        }
    }
    val compact = LocalConfiguration.current.screenWidthDp < 540 || LocalConfiguration.current.screenHeightDp < 760
    Box(Modifier.fillMaxSize().sheet()) {
        BehindSheet(rating) {
            Column(Modifier.fillMaxSize().padding(horizontal = if (compact) Dim.margin else 56.dp), Arrangement.Center) {
                Label("You finished", Type.section)
                Label(title, if (compact) Type.book else Type.screen, Modifier.padding(top = 4.dp), lines = 2)
                if (offer && bookId != null) RatingLink(bookId, audioRating) { rating = true }
                if (next != null) {
                    Label("Next in $series", Type.quiet, Modifier.padding(top = if (compact) 12.dp else 24.dp), lines = 1)
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp).clickable(role = Role.Button, onClick = actions.onNext), verticalAlignment = Alignment.CenterVertically) {
                        val width = if (compact) 62.dp else 128.dp
                        Cover(next.cover, next.title, width, square = next.listen != null, side = width * 1.5f)
                        Column(Modifier.padding(start = 28.dp)) {
                            if (next.number != null && !compact) Label(next.number, Type.numeral)
                            Label(next.title, Type.book, Modifier.padding(top = 8.dp), lines = 3)
                            if (next.length != null) Label(next.length, Type.quiet, Modifier.padding(top = 2.dp))
                        }
                    }
                    val button = Modifier.fillMaxWidth().padding(top = 28.dp).heightIn(min = 72.dp)
                    if (next.listen != null) ListenButton(next.listen, actions.onNext, button, primary = true) else BookButton(next.step, actions.onNext, button)
                }
                if (missing != null) Label(missing, modifier = Modifier.padding(top = 28.dp))
                FlowRow(Modifier.padding(top = if (next != null) 16.dp else 36.dp), Arrangement.spacedBy(16.dp), Arrangement.spacedBy(12.dp)) {
                    SrButton("Back to library", actions.onLibrary, primary = next == null)
                    // The voice went on without her? Then this is the page she had.
                    actions.onBack?.let { (name, go) -> SrButton(name, go) }
                    if (actions.onRemove != null) SrButton(if (actions.ebookOnly) "Remove ebook" else "Remove from device", actions.onRemove)
                }
            }
        }
        if (bookId != null && rating) RatingSheet(bookId, title, audioRating, dismiss = { rating = false })
    }
}
