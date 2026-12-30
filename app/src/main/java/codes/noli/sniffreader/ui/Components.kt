package codes.noli.sniffreader.ui

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.R
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ListenStep
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.log.SrLog
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Precision
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File
import kotlin.math.abs

@Composable
fun Label(text: String, style: TextStyle = Type.body, modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE, align: TextAlign = TextAlign.Unspecified) =
    BasicText(text, modifier, style.copy(textAlign = align), maxLines = lines, overflow = TextOverflow.Ellipsis)

val ButtonShape = RoundedCornerShape(6.dp)

/** [primary] is solid black; there is at most one per screen. */
@Composable
fun SrButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, margin: Dp = 24.dp, glyph: Glyph? = null, lines: Int = Int.MAX_VALUE) {
    ActionButton(onClick, modifier, primary, enabled, margin) { color ->
        if (glyph == null) Label(text, Type.strong.copy(color = color), lines = lines, align = TextAlign.Center)
        else Row(verticalAlignment = Alignment.CenterVertically) {
            GlyphMark(glyph, 26.dp, color)
            Label(text, Type.strong.copy(color = color), Modifier.padding(start = 10.dp), lines = lines, align = TextAlign.Center)
        }
    }
}

@Composable
private fun ActionButton(
    onClick: (() -> Unit)?, modifier: Modifier, primary: Boolean, enabled: Boolean, margin: Dp,
    shape: RoundedCornerShape = RoundedCornerShape(50), content: @Composable (Color) -> Unit,
) {
    val ink = if (enabled) Ink.Black else Ink.Gray
    val solid = primary && enabled
    Box(
        modifier.defaultMinSize(minWidth = Dim.touch, minHeight = Dim.touch).clip(shape)
            .then(if (solid) Modifier.background(ink) else Modifier.border(Dim.stroke, ink, shape))
            .then(if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick))
            .padding(horizontal = margin, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        content(if (solid) Ink.White else ink)
    }
}

enum class ReadingMode(val title: String, val icon: Glyph) {
    READ("Read", Glyph.BOOK), LISTEN("Listen", Glyph.HEADPHONES), ALONG("Read Along", Glyph.BOTH),
}

/** Reserve room for the largest selected label so changing tabs never shifts the row. */
@Composable
internal fun labelSize(names: List<String>, style: TextStyle = Type.strong): DpSize {
    val measurer = rememberTextMeasurer()
    val sizes = names.map { measurer.measure(it, style, softWrap = false).size }
    return with(LocalDensity.current) {
        DpSize(sizes.maxOf { it.width }.toDp(), sizes.maxOf { it.height }.toDp())
    }
}

/** Same order on the shelf, the page and the player. Only a live view is selected. */
@Composable
internal fun ModeBar(
    primary: ReadingMode, read: () -> Unit, listen: (() -> Unit)?, along: () -> Unit,
    modifier: Modifier = Modifier, inBook: Boolean = false,
    ebook: EbookStatus = EbookStatus.READY, canListen: Boolean = true,
) = Column(modifier.fillMaxWidth()) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Two gaps, three equally sized controls. Leave breathing room on either side.
        val showNames = labelSize(ReadingMode.entries.map { it.title }).width <= (maxWidth - 24.dp) / 3 - 68.dp
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (mode in ReadingMode.entries) {
                val enabled = when (mode) {
                    ReadingMode.READ -> ebook.enabled
                    ReadingMode.LISTEN -> canListen
                    ReadingMode.ALONG -> true
                }
                val action = when (mode) {
                    ReadingMode.READ -> read
                    ReadingMode.LISTEN -> listen
                    ReadingMode.ALONG -> along
                }
                ActionButton(action, Modifier.weight(1f).semantics {
                    contentDescription = mode.title
                    if (mode == ReadingMode.READ && ebook.line != null) stateDescription = ebook.line
                    if (inBook) selected = mode == primary
                }, mode == primary, enabled, 6.dp, RoundedCornerShape(16.dp)) { ink ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clearAndSetSemantics {}) {
                        GlyphMark(mode.icon, 36.dp, ink)
                        if (showNames) Label(mode.title, Type.strong.copy(color = ink), Modifier.padding(start = 8.dp), lines = 1)
                    }
                }
            }
        }
    }
    if (ebook.line != null) Label(ebook.line, Type.quiet,
        Modifier.padding(top = 8.dp).semantics { hideFromAccessibility() })
}

/** Hears it, at once and wherever its audio is. */
@Composable
fun ListenButton(step: ListenStep, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, text: String = "Listen", margin: Dp = 24.dp) =
    if (step == ListenStep.LISTEN) SrButton(text, onClick, modifier, primary, margin = margin, glyph = Glyph.HEADPHONES, lines = 2)
    else if (step == ListenStep.FOLDER) SrButton("Check folder", onClick, modifier, margin = margin)
    else SrButton("Waiting for Wi-Fi", {}, modifier, enabled = false, margin = margin)

/** The one big button of a book. While it's on its way there's nothing to tap, so it says what's happening instead. */
@Composable
fun BookButton(step: BookStep, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val text = when (step) {
        BookStep.READ -> "Read"
        BookStep.CONTINUE -> "Continue"
        BookStep.GET -> "Get book"
        BookStep.WAITING_FOR_WIFI -> "Waiting for Wi-Fi"
        BookStep.DOWNLOADING -> "Downloading"
        BookStep.TRY_AGAIN -> "Try again"
    }
    val icon = when (step) {
        BookStep.READ, BookStep.CONTINUE -> Glyph.BOOK
        BookStep.GET, BookStep.TRY_AGAIN -> Glyph.DOWNLOAD
        else -> null
    }
    SrButton(text, onClick, modifier, primary = true, glyph = icon,
        enabled = step != BookStep.WAITING_FOR_WIFI && step != BookStep.DOWNLOADING)
}

/** Navigation and reading vectors match Pagehound Mobile. Other e-ink marks use 3 dp strokes. */
enum class Glyph(val draw: DrawScope.(Stroke) -> Unit = {}, val vector: Int? = null) {
    BACK({ s -> line(s, .62f to .2f, .32f to .5f, .62f to .8f) }),
    FORWARD({ s -> line(s, .38f to .2f, .68f to .5f, .38f to .8f) }),
    DOWNLOAD(vector = R.drawable.downloads),
    MINUS({ s -> line(s, .2f to .5f, .8f to .5f) }),
    PLUS({ s -> line(s, .2f to .5f, .8f to .5f); line(s, .5f to .2f, .5f to .8f) }),
    CLOSE({ s -> line(s, .24f to .24f, .76f to .76f); line(s, .76f to .24f, .24f to .76f) }),
    DOWN({ s -> line(s, .22f to .38f, .5f to .66f, .78f to .38f) }),
    SEARCH({ s -> drawCircle(Ink.Black, size.minDimension * .29f, Offset(size.width * .43f, size.height * .43f), style = s); line(s, .65f to .65f, .86f to .86f) }),
    UP({ s -> line(s, .22f to .64f, .5f to .36f, .78f to .64f) }),
    HOME(vector = R.drawable.house),
    VOLUME(vector = R.drawable.volume),
    AUTHOR(vector = R.drawable.author),
    SERIES(vector = R.drawable.series),
    GENRE(vector = R.drawable.genre),
    LIBRARY(vector = R.drawable.books),
    COLLECTIONS(vector = R.drawable.shelves),
    ACTIVITY(vector = R.drawable.activity_clock),
    LOCK({ s ->
        line(s, .19f to .44f, .81f to .44f, .81f to .9f, .19f to .9f, .19f to .44f)
        drawArc(Ink.Black, 180f, 180f, false, Offset(size.width*.31f, size.height*.09f),
            Size(size.width*.38f, size.height*.43f), style = s)
        for (x in listOf(.31f, .69f)) line(s, x to .3f, x to .44f)
    }),
    BOOKMARK({ s -> line(s, .22f to .12f, .78f to .12f, .78f to .9f, .5f to .7f, .22f to .9f, .22f to .12f) }),
    MORE({ for (x in listOf(.2f, .5f, .8f)) drawCircle(Ink.Black, size.minDimension * .076f, Offset(size.width * x, size.height * .5f)) }),
    MOON({ s ->
        val moon = Path().apply {
            moveTo(size.width*.49f, size.height*.11f)
            cubicTo(-size.width*.15f, size.height*.14f, size.width*.14f, size.height*1.36f, size.width*.9f, size.height*.61f)
            cubicTo(size.width*.58f, size.height*.7f, size.width*.37f, size.height*.43f, size.width*.49f, size.height*.11f)
        }
        drawPath(moon, Ink.Black, style=s)
    }),
    HEADPHONES(vector = R.drawable.headphones),
    BOOK(vector = R.drawable.read_book),
    BOTH(vector = R.drawable.narration),
    PAUSE({ for (x in listOf(.28f, .58f)) drawRoundRect(Ink.Black, Offset(size.width * x, size.height * .16f), Size(size.width * .14f, size.height * .68f), CornerRadius(size.width * .04f)) }),
    PLAY({ s ->
        val p = Path().apply { moveTo(size.width * .3f, size.height * .18f); lineTo(size.width * .8f, size.height * .5f); lineTo(size.width * .3f, size.height * .82f); close() }
        drawPath(p, Ink.Black); drawPath(p, Ink.Black, style = s)
    }),
    CHECK({ s -> line(s, .22f to .54f, .42f to .74f, .8f to .28f) }),
    FILTER({ s -> filterLines(s) }),
    FILTER_ON({ s -> filterLines(s); drawCircle(Ink.Black, size.width * .11f, Offset(size.width * .84f, size.height * .77f)) }),
    SETTINGS(vector = R.drawable.account_settings),
    SIGN_OUT(vector = R.drawable.sign_out),
    RECONNECT(vector = R.drawable.reconnect),
}

private fun DrawScope.filterLines(s: Stroke) {
    line(s, .09f to .23f, .91f to .23f)
    line(s, .23f to .5f, .77f to .5f)
    line(s, .39f to .77f, .61f to .77f)
}

private fun DrawScope.line(stroke: Stroke, vararg points: Pair<Float, Float>, color: Color = Ink.Black) {
    val p = Path().apply {
        points.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x * size.width, y * size.height) else lineTo(x * size.width, y * size.height) }
    }
    drawPath(p, color, style = stroke)
}

@Composable
fun GlyphButton(glyph: Glyph, description: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(
        modifier.size(Dim.touch).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { if (enabled) GlyphMark(glyph, 30.dp) }
}

@Composable
fun GlyphMark(glyph: Glyph, size: Dp, ink: Color = Ink.Black) {
    if (glyph.vector != null) {
        Image(painterResource(glyph.vector), null, Modifier.size(size), colorFilter = ColorFilter.tint(ink))
    } else {
        Box(Modifier.size(size).graphicsLayer {
            if (ink != Ink.Black) colorFilter = ColorFilter.tint(ink)
        }.drawBehind { glyph.draw(this, Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)) })
    }
}

/** Black is read, the outline is what's left. */
@Composable
fun ProgressLine(progress: Double, modifier: Modifier = Modifier) = Box(
    modifier.height(10.dp).clearAndSetSemantics {}.drawBehind {
        val s = 2.dp.toPx()
        drawRect(Ink.Black, Offset(s / 2, s / 2), Size(size.width - s, size.height - s), style = Stroke(s))
        drawRect(Ink.Black, size = Size((size.width * progress.coerceIn(0.0, 1.0)).toFloat(), size.height))
    },
)

/** The same for a recording, with a line at each chapter. */
@Composable
fun ChapterLine(progress: Double, chapters: List<AudioChapter>, length: Double, modifier: Modifier = Modifier) = Box(
    modifier.height(14.dp).clearAndSetSemantics {}.drawBehind {
        val s = 2.dp.toPx(); val done = (size.width * progress.coerceIn(0.0, 1.0)).toFloat()
        drawRect(Ink.Black, Offset(s / 2, s / 2), Size(size.width - s, size.height - s), style = Stroke(s))
        drawRect(Ink.Black, size = Size(done, size.height))
        // Closer together than this they'd be a gray smear.
        val at = chapters.map { (size.width * it.start / length).toFloat() }.filter { it > 3 * s && it < size.width - 3 * s }
        if (at.zipWithNext().none { (a, b) -> b - a < 3 * s }) for (x in at) drawRect(if (x < done) Ink.White else Ink.Black, Offset(x - s / 2, if (x < done) s else 0f), Size(s, if (x < done) size.height - 2 * s else size.height))
    },
)

/** Never "0%" once she has started, and never "100%" before she has finished. */
fun percent(progress: Double) = when {
    progress <= 0 -> "0%"
    progress >= 1 -> "100%"
    else -> "${(progress * 100).toInt().coerceIn(1, 99)}%"
}

/** Pick one of a few. The chosen one is solid black. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier, padding: Dp = 20.dp, style: (T) -> TextStyle = { Type.strong }) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val on = value == selected
            Box(
                Modifier.sizeIn(minWidth = Dim.touch, minHeight = Dim.touch).clip(ButtonShape)
                    .then(if (on) Modifier.background(Ink.Black) else Modifier.border(Dim.stroke, Ink.Black, ButtonShape))
                    .selectable(on, role = Role.RadioButton) { onSelect(value) }.padding(horizontal = padding, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) { Label(label, style(value).copy(color = if (on) Ink.White else Ink.Black), align = TextAlign.Center) }
        }
    }
}

/** Shows what's chosen, and opens the list to choose from. See [Menu]. */
@Composable
fun MenuButton(text: String, description: String, open: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) = Row(
    modifier.height(Dim.touch).clip(ButtonShape).background(if (open) Ink.Black else Ink.White).border(Dim.stroke, Ink.Black, ButtonShape)
        .clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 10.dp).semantics { contentDescription = description },
    verticalAlignment = Alignment.CenterVertically,
) {
    Label(text, Type.strong.copy(color = if (open) Ink.White else Ink.Black))
    if (!open) Box(Modifier.padding(start = 4.dp)) { GlyphMark(Glyph.DOWN, 22.dp) } else Spacer(Modifier.width(26.dp))
}

/** The choices of a [MenuButton]. A tap anywhere else closes it. */
@Composable
fun <T> Menu(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier, width: Dp = 220.dp) =
    Column(modifier.width(width).background(Ink.White, ButtonShape).border(3.dp, Ink.Black, ButtonShape).padding(3.dp)) {
        options.forEach { (value, label) ->
            Row(Modifier.fillMaxWidth().height(Dim.touch).selectable(value == selected, role = Role.RadioButton) { onSelect(value) }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(label, if (value == selected) Type.strong else Type.body, Modifier.weight(1f))
                if (value == selected) GlyphMark(Glyph.CHECK, 26.dp)
            }
        }
    }

/**
 * A cover at a fixed size. Without a picture, the title stands in. [heard]: there's a recording. [square]: it's a
 * recording's own, [side] wide, and stands on the same line as the others.
 */
@Composable
fun Cover(path: String?, title: String, width: Dp, modifier: Modifier = Modifier, finished: Boolean = false, absent: Boolean = false, heard: Boolean = false, square: Boolean = false, side: Dp = width, sideMarks: Boolean = false) {
    val height = width * 1.5f
    if (square) Box(modifier.size(side, height), Alignment.BottomCenter) { CoverPicture(path, title, side, side, Modifier, finished, absent, heard, sideMarks) }
    else CoverPicture(path, title, width, height, modifier, finished, absent, heard, sideMarks)
}

@Composable
private fun CoverPicture(path: String?, title: String, width: Dp, height: Dp, modifier: Modifier, finished: Boolean, absent: Boolean, heard: Boolean, sideMarks: Boolean) =
    Box(modifier.size(width, height).background(Ink.White).border(1.5.dp, Ink.Black), contentAlignment = Alignment.Center) {
        if (path != null) {
            AsyncImage(coverRequest(path, width), contentDescription = null, contentScale = ContentScale.Fit,
                alignment = Alignment.BottomCenter,
                modifier = Modifier.fillMaxSize().padding(1.5.dp))
        } else {
            Label(title, Type.tile, Modifier.padding(8.dp).clearAndSetSemantics {}, lines = if (height > width) 5 else 3, align = TextAlign.Center)
        }
        // With large text the jacket can be tiny while the title leaves room on each side.
        val badge = if (sideMarks) minOf(26.dp, height / 2) else minOf(34.dp, width / 2)
        val shift = if (sideMarks) badge + 4.dp else 0.dp
        val inset = badge * (5f / 34f)
        @Composable fun Mark(glyph: Glyph, says: String, at: Alignment) =
            Box(Modifier.align(at).offset(x = if (at == Alignment.BottomStart) -shift else shift)
                .size(badge).background(Ink.White).border(1.5.dp, Ink.Black)
                .padding(inset).semantics { contentDescription = says }) { GlyphMark(glyph, badge - inset * 2) }
        if (heard) {
            if (height > width) Mark(Glyph.BOTH, "Ebook and audiobook", Alignment.BottomStart)
            else Mark(Glyph.HEADPHONES, "Audiobook", Alignment.BottomStart)
        }
        if (absent) Mark(Glyph.DOWNLOAD, "Not on this device", Alignment.BottomEnd)
        if (finished) {
            Box(Modifier.align(Alignment.TopEnd).offset(x = shift).size(badge).background(Ink.Black).padding(inset)
                .semantics { contentDescription = "Finished" }) {
                Box(Modifier.fillMaxSize().drawBehind {
                    line(Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round), .14f to .54f, .4f to .8f, .88f to .22f, color = Ink.White)
                })
            }
        }
    }

/** She only listens: then a mark that says so would be on every cover. */
val LocalAudioOnly = compositionLocalOf { false }

/** A book in a grid or a list, with its marks. [side]: how wide a square one may be. */
@Composable
fun BookCover(book: LibraryBook, width: Dp, modifier: Modifier = Modifier, side: Dp = width, finished: Boolean = book.status == ReadStatus.FINISHED, cellWidth: Dp = width) {
    val jacket = if (book.hasText) width else side
    Cover(book.coverPath, book.title, width, modifier, finished, absent = book.away,
        heard = book.audio != null && !LocalAudioOnly.current, square = !book.hasText, side = side,
        sideMarks = jacket < 96.dp && cellWidth - jacket >= 60.dp)
}

/** An author, square and as tall as a cover next to it. The face is usually in the upper half. */
@Composable
fun Portrait(path: String, size: Dp, modifier: Modifier = Modifier) = Box(modifier.size(size).border(1.5.dp, Ink.Black)) {
    AsyncImage(coverRequest(path, size), contentDescription = null, contentScale = ContentScale.Crop, alignment = BiasAlignment(0f, -.4f), modifier = Modifier.fillMaxSize().padding(1.5.dp))
}

/** The same size every time, so a page flip finds its covers already in memory. */
@Composable
private fun coverRequest(path: String, width: Dp): ImageRequest {
    val px = with(LocalDensity.current) { width.roundToPx() }
    return request(LocalContext.current, path, px)
}

private fun request(context: android.content.Context, path: String, px: Int) =
    ImageRequest.Builder(context).data(File(path)).size(px, px * 3 / 2).precision(Precision.INEXACT).memoryCacheKey("$path@$px").build()

@Composable
fun PreloadCovers(paths: List<String>, width: Dp) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { width.roundToPx() }
    LaunchedEffect(paths, px) { paths.forEach { SingletonImageLoader.get(context).enqueue(request(context, it, px)) } }
}

/** Told whenever a page of the library is turned, so its shadows can be cleared. */
val LocalPageTurned = compositionLocalOf<() -> Unit> { {} }

/** -1 and +1 from the hardware page buttons. */
val LocalPageKeys = compositionLocalOf<Flow<Int>> { emptyFlow() }

/** How many columns a grid gets: as many as fit at [cell] wide, but at least [least]. On the Go 7 that is 2 shelves or 3 books. */
enum class Across(val cell: Dp, val least: Int) { LIST(Dp.Infinity, 1), SHELVES(245.dp, 1), BOOKS(175.dp, 1) }

/**
 * A grid that shows whole pages, never scrolls, and turns by swipe, by the arrows or by the page buttons.
 * As many rows and columns as fit, each row at least [cellHeight] tall.
 */
@Composable
fun <T> PagedGrid(
    items: List<T>,
    across: Across,
    cellHeight: Dp,
    page: MutableIntState,
    modifier: Modifier = Modifier,
    /** The item to show first, while [page] is still -1. */
    startAt: Int = 0,
    onNeighbours: @Composable (List<T>) -> Unit = {},
    cell: @Composable (T) -> Unit,
) = BoxWithConstraints(modifier) {
    val columns = (maxWidth / across.cell).toInt().coerceAtLeast(across.least)
    val room = (maxHeight - Dim.touch).coerceAtLeast(Dim.touch)
    val rows = (room / cellHeight).toInt().coerceAtLeast(1)
    // Round down once in pixels so rounding each row never steals space from the page keys.
    val rowHeight = with(LocalDensity.current) {
        val pixels = (constraints.maxHeight - Dim.touch.roundToPx()).coerceAtLeast(0)
        minOf((pixels / rows).toDp(), cellHeight * 1.12f)
    }
    val size = rows * columns
    val pages = ((items.size + size - 1) / size).coerceAtLeast(1)
    val current = (if (page.intValue < 0) startAt / size else page.intValue).coerceIn(0, pages - 1)
    val turnedAt = remember { longArrayOf(0) }
    val turned = LocalPageTurned.current
    val turn by rememberUpdatedState { by: Int ->
        turnedAt[0] = SystemClock.uptimeMillis()
        page.intValue = (current + by).coerceIn(0, pages - 1)
        if (page.intValue != current) turned()
    }
    LaunchedEffect(current) {
        withFrameNanos {} // The frame that shows the new page has been drawn by the next one.
        withFrameNanos {}
        if (turnedAt[0] > 0) SrLog.perf("library.flip ms=${SystemClock.uptimeMillis() - turnedAt[0]} page=${current + 1}/$pages")
    }
    val keys = LocalPageKeys.current
    LaunchedEffect(keys) { keys.collect { turn(it) } }
    onNeighbours(items.drop((current - 1).coerceAtLeast(0) * size).take(size * 3))

    Column(Modifier.fillMaxSize().turnsBySwipe { turn(it) }) {
        val shown = items.drop(current * size).take(size)
        for (row in shown.chunked(columns)) {
            Row(Modifier.fillMaxWidth().height(rowHeight)) {
                row.forEach { Box(Modifier.weight(1f).fillMaxHeight()) { cell(it) } }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        Spacer(Modifier.weight(1f))
        if (pages > 1) PageBar(current, pages) { turn(it) }
    }
}

private fun Modifier.turnsBySwipe(turn: (Int) -> Unit) = pointerInput(Unit) {
    var dragged = 0f
    detectHorizontalDragGestures(
        onDragStart = { dragged = 0f },
        onDragEnd = { if (abs(dragged) > 40.dp.toPx()) turn(if (dragged < 0) 1 else -1) },
    ) { change, by -> change.consume(); dragged += by }
}

private object WithTheNext

/** Stays on the page of what comes after it in a [PagedColumn]. */
fun Modifier.withTheNext() = layoutId(WithTheNext)

/** What belongs together in a [PagedColumn]. */
@Composable
fun Section(title: String, top: Dp = 12.dp) = Label(title, Type.section, Modifier.withTheNext().padding(top = top, bottom = 2.dp))

/** Rows below each other. Those that don't fit get a page of their own, so none is ever cut off. Nothing scrolls. */
@Composable
fun PagedColumn(modifier: Modifier = Modifier, wrap: Boolean = false, content: @Composable () -> Unit) {
    val page = rememberSaveable { mutableIntStateOf(0) }
    val pages = remember { intArrayOf(1) }
    val turned by rememberUpdatedState(LocalPageTurned.current)
    val turn = remember { { by: Int ->
        val from = page.intValue.coerceAtMost(pages[0] - 1)
        page.intValue = (from + by).coerceIn(0, pages[0] - 1)
        if (page.intValue != from) turned()
    } }
    val keys = LocalPageKeys.current
    LaunchedEffect(keys) { keys.collect { turn(it) } }
    SubcomposeLayout((if (wrap) modifier.fillMaxWidth() else modifier.fillMaxSize()).turnsBySwipe(turn)) { room ->
        val found = subcompose("rows", content)
        val rows = found.map { it.measure(Constraints(maxWidth = room.maxWidth)) }
        val starts = mutableListOf(0)
        if (rows.sumOf { it.height } > room.maxHeight) {
            val height = room.maxHeight - Dim.touch.roundToPx()
            var used = 0
            var i = 0
            while (i < rows.size) {
                var last = i
                while (last < rows.lastIndex && found[last].layoutId == WithTheNext) last++
                val block = i..last
                // Rows that belong together but don't fit on one page still all have to be reachable.
                for (part in if (block.sumOf { rows[it].height } <= height) listOf(block) else block.map { it..it }) {
                    val needed = part.sumOf { rows[it].height }
                    if (used > 0 && used + needed > height) { starts += part.first; used = 0 }
                    used += needed
                }
                i = last + 1
            }
        }
        pages[0] = starts.size
        val current = page.intValue.coerceAtMost(starts.lastIndex)
        val bar = if (starts.size > 1) subcompose("bar") { PageBar(current, starts.size, turn) }.map { it.measure(Constraints(maxWidth = room.maxWidth)) } else emptyList()
        layout(room.maxWidth, if (wrap && starts.size == 1) rows.sumOf { it.height }.coerceAtMost(room.maxHeight) else room.maxHeight) {
            var y = 0
            for (i in starts[current] until (starts.getOrNull(current + 1) ?: rows.size)) { rows[i].place(0, y); y += rows[i].height }
            bar.forEach { it.place(0, room.maxHeight - it.height) }
        }
    }
}

/** Text that doesn't fit is split into pages of whole lines. Nothing scrolls. */
@Composable
fun PagedText(text: String, style: TextStyle, modifier: Modifier = Modifier) = BoxWithConstraints(modifier) {
    val measurer = rememberTextMeasurer()
    val width = constraints.maxWidth
    val all = remember(text, width, style) { measurer.measure(text, style, constraints = Constraints(maxWidth = width)) }
    val density = LocalDensity.current
    fun fitting(room: Float): Int { var n = 0; while (n < all.lineCount && all.getLineBottom(n) <= room) n++; return n.coerceAtLeast(1) }
    val height = constraints.maxHeight.toFloat()
    val perPage = if (fitting(height) >= all.lineCount) all.lineCount else fitting(height - with(density) { Dim.touch.toPx() })
    if (perPage < minOf(2, all.lineCount)) return@BoxWithConstraints // A small screen with no room for it.
    val pages = (all.lineCount + perPage - 1) / perPage
    val page = remember(text) { mutableIntStateOf(0) }
    val current = page.intValue.coerceIn(0, pages - 1)
    val turn by rememberUpdatedState { by: Int -> page.intValue = (current + by).coerceIn(0, pages - 1) }
    val keys = LocalPageKeys.current
    LaunchedEffect(keys) { keys.collect { turn(it) } }
    Column(Modifier.fillMaxSize().turnsBySwipe { turn(it) }) {
        val last = minOf((current + 1) * perPage, all.lineCount) - 1
        Label(text.substring(all.getLineStart(current * perPage), all.getLineEnd(last)).trim(), style)
        Spacer(Modifier.weight(1f))
        if (pages > 1) PageBar(current, pages) { turn(it) }
    }
}

@Composable
private fun PageBar(current: Int, pages: Int, turn: (Int) -> Unit) =
    Row(Modifier.fillMaxWidth().height(Dim.touch), Arrangement.Center, Alignment.CenterVertically) {
        GlyphButton(Glyph.BACK, "Previous page", { turn(-1) }, Modifier.width(96.dp), enabled = current > 0)
        Label("${current + 1} / $pages", Type.strong, Modifier.width(96.dp), align = TextAlign.Center)
        GlyphButton(Glyph.FORWARD, "Next page", { turn(1) }, Modifier.width(96.dp), enabled = current < pages - 1)
    }

/** Back arrow and title, for every screen below Home. */
@Composable
fun ScreenHeader(title: String, onBack: () -> Unit, lines: Int = 2, trailing: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        GlyphButton(Glyph.BACK, "Back", onBack)
        val compact = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 500
        Label(title, if (compact && title.length > 15) Type.book else Type.screen, Modifier.weight(1f).padding(start = 4.dp), lines = lines)
        trailing()
    }
