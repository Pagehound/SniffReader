package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Shape
import codes.noli.sniffreader.domain.Sound
import codes.noli.sniffreader.domain.WaveformBook
import codes.noli.sniffreader.domain.WaveformState
import codes.noli.sniffreader.domain.WaveformStatus
import codes.noli.sniffreader.domain.WaveformWork
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * How loud a recording is from start to end, or an even line while nobody knows. Pagehound's web page and its other
 * apps draw the same 96 bars, [height] high. [playhead]: a line at the exact place, for the player.
 */
@Composable
internal fun BookWaveform(itemId: String, progress: Double, height: Dp, modifier: Modifier = Modifier, playhead: Boolean = false, marks: ChapterMarks? = null) = key(itemId) {
    val ui = LocalShelfUi.current
    val source = ui.waveforms
    val ref = ui.waveform(itemId)
    val shape by remember(source) { source.shapes.map { it[itemId] }.distinctUntilChanged() }
        .collectAsState(source.shapes.value[itemId])
    if (ref != null) LaunchedEffect(source, ref) { source.load(ref) }
    SoundBars(shape?.takeIf { !ui.resolved || it.generation == ref?.generation }, progress, height, modifier, playhead, marks?.takeIf { it.starts.isNotEmpty() })
}

/** Where a recording's chapters begin. The same as long as they do, so a new second alone draws nothing. */
@Immutable
internal data class ChapterMarks(val starts: List<Double>, val seconds: Double)
@Composable
internal fun rememberMarks(chapters: List<AudioChapter>, seconds: Double) = remember(chapters, seconds) {
    ChapterMarks(chapters.map { it.start }.filter { it > 0 }, seconds)
}
/** The dots have a strip of their own, clear of the tallest bar. */
private val markStrip = 8.dp

/** The recording behind [itemId], if it's Pagehound's. While the shelf is read again the last one stays. */
@Composable
private fun rememberRecording(itemId: String): WaveformBook? {
    val ui = LocalShelfUi.current
    val last = remember(itemId) { arrayOf(ui.recordings[itemId]) }
    if (ui.resolved) last[0] = ui.recordings[itemId]
    return last[0]
}

/** Asks for news as long as this is in front of her. */
@Composable
internal fun WatchWaveforms(recording: String? = null) {
    val news = LocalShelfUi.current.news
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(news, recording, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { news.watch(recording) }
    }
}

/** For a player with an even line: its waveform comes in as soon as there is one. */
@Composable
internal fun AwaitWaveform(itemId: String) {
    rememberRecording(itemId)?.takeIf { !it.measured }?.let { WatchWaveforms(it.recording) }
}

/** Why there's an even line, and where to see more. Nothing on a server that doesn't say. */
@Composable
internal fun WaveformNote(itemId: String) {
    val ui = LocalShelfUi.current
    val book = rememberRecording(itemId) ?: return
    fun words(s: WaveformStatus?) = s?.let { WaveformWork.note(it, book.recording, book.measured) to
        (WaveformWork.state(it, book.recording, book.measured) != WaveformState.UNAVAILABLE) }
    val (text, more) = remember(ui.news, book) { ui.news.status.map(::words).distinctUntilChanged() }
        .collectAsState(words(ui.news.status.value)).value ?: return
    if (text == null) return
    val open = ui.onActivity.takeIf { more }
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .then(if (open != null) Modifier.clickable(role = Role.Button, onClick = open) else Modifier),
        verticalAlignment = Alignment.CenterVertically) {
        Label(text, Type.quiet, Modifier.weight(1f))
        if (open != null) Label("See progress", Type.strong, Modifier.padding(start = 12.dp), lines = 1)
    }
}

@Composable
private fun SoundBars(shape: Shape?, progress: Double, tall: Dp, modifier: Modifier, playhead: Boolean, marks: ChapterMarks?) {
    val fraction = progress.coerceIn(0.0, 1.0).toFloat()
    // Only what changes the picture. Without a playhead that's a whole bar.
    val played = (0 until Sound.BARS).count { it < fraction * Sound.BARS }
    val mark = fraction.takeIf { playhead }
    Canvas(modifier.fillMaxWidth().height(if (marks == null) tall else tall + markStrip).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
    }) {
        val top = if (marks == null) 0f else markStrip.toPx()
        val track = size.height - top
        val pitch = size.width / Sound.BARS
        val bar = pitch * .58f
        val least = maxOf(bar, 2.dp.toPx())
        for (i in 0 until Sound.BARS) {
            val height = ((shape?.bars?.get(i) ?: 0f) * .92f * track).coerceAtLeast(least)
            drawRoundRect(if (i < played) Ink.Black else Ink.Muted,
                Offset((i + .5f) * pitch - bar / 2, top + (track - height) / 2), Size(bar, height), CornerRadius(bar / 2))
        }
        if (mark != null) {
            val line = 2.dp.toPx()
            val x = (size.width * mark).coerceIn(line / 2, size.width - line / 2)
            drawRect(Ink.Black, Offset(x - line / 2, top), Size(line, track))
        }
        if (marks != null) for (x in Sound.marks(marks.starts, marks.seconds, size.width, 8.dp.toPx(), 3.dp.toPx()))
            drawCircle(Ink.Gray, 1.5.dp.toPx(), Offset(x, 2.5.dp.toPx()))
    }
}

/** How far an analysis or a conversion is. A fixed shape that has nothing to do with the recording: that's [BookWaveform]. */
@Composable
internal fun Waveform(progress: Double, modifier: Modifier = Modifier) {
    val fraction = progress.coerceIn(0.0, 1.0).toFloat()
    Canvas(modifier.fillMaxWidth().semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
    }) {
        val mark = size.width * fraction
        val count = (size.width / 6.dp.toPx()).toInt().coerceAtLeast(2)
        val y = size.height * .5f
        for (i in 0 until count) {
            val x = (i + .5f) * size.width / count
            val envelope = (.5 + .5 * cos(i * .31))
            val amp = .18 + (.52 + .26 * sin(i * .14 + 1)) * envelope * (.76 + .24 * abs(cos(i * .92)))
            val dy = y * amp.toFloat()
            if (abs(mark - x) >= 5.dp.toPx()) drawLine(
                if (x < mark) Ink.Black else Ink.Gray, Offset(x, y - dy), Offset(x, y + dy),
                if (x < mark) 3.6.dp.toPx() else 1.4.dp.toPx(), StrokeCap.Round
            )
        }
        drawLine(Ink.Black, Offset(mark, 0f), Offset(mark, size.height), 4.dp.toPx())
    }
}

@Composable
internal fun Rule() = Box(Modifier.fillMaxWidth().height(Dim.stroke).background(Ink.Black))

/** Modal ink surfaces leave the underlying page visible, but suspend its paging and focus. */
@Composable
internal fun BehindSheet(open: Boolean, content: @Composable () -> Unit) {
    val keys = LocalPageKeys.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(open) { if (!open) focus.restoreFocusedChild() }
    CompositionLocalProvider(LocalPageKeys provides if (open) emptyFlow() else keys) {
        Box(Modifier.focusRequester(focus).onFocusEvent {
            if (it.hasFocus && !open) focus.saveFocusedChild()
        }.focusGroup().then(if (open) Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false } else Modifier)) {
            content()
        }
    }
}

/** Inline, so no window animation, gray scrim or extra display refresh. The rows paginate as a unit. */
@Composable
internal fun PageSheet(
    title: String,
    dismiss: () -> Unit,
    done: Boolean = false,
    body: @Composable () -> Unit
) {
    BackHandler(onBack = dismiss)
    val close by rememberUpdatedState(dismiss)
    val initial = remember { FocusRequester() }
    LaunchedEffect(title) { initial.requestFocus() }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { close() } }, contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().sheet().semantics { paneTitle = title; isTraversalGroup = true }
            .pointerInput(Unit) { detectTapGestures {} }) {
            Edge()
            Row(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(title, Type.book, Modifier.weight(1f).semantics { heading() })
                if (done) SrButton("Done", dismiss, Modifier.focusRequester(initial), primary = true)
                else GlyphButton(Glyph.CLOSE, "Close", dismiss, Modifier.focusRequester(initial))
            }
            key(title) { PagedColumn(Modifier.padding(horizontal = Dim.margin).padding(bottom = 20.dp), wrap = true, content = body) }
        }
    }
}

@Composable
internal fun TaskIcon(glyph: Glyph?) {
    if (glyph != null) {
        GlyphMark(glyph, 26.dp)
        Spacer(Modifier.width(10.dp))
    }
}

@Composable
internal fun TaskRow(task: ShelfTask, showChevron: Boolean = task.open != null, glyph: Glyph? = null) {
    val action = task.open
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .then(if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TaskIcon(glyph)
        Column(Modifier.weight(1f)) {
            Label(task.title, Type.strong)
            if (task.detail != null) Label(task.detail, Type.quiet)
        }
        if (showChevron) GlyphMark(Glyph.FORWARD, 26.dp)
    }
}

@Composable
internal fun <T> PickRow(value: T, selected: T, label: String, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .selectable(selected == value, role = Role.RadioButton) { onPick(value) }, verticalAlignment = Alignment.CenterVertically) {
        Label(label, if (selected == value) Type.strong else Type.body, Modifier.weight(1f))
        if (selected == value) GlyphMark(Glyph.CHECK, 28.dp)
    }
}

@Composable
internal fun EditionsArt(book: LibraryBook, width: Dp, modifier: Modifier = Modifier) {
    // The heading beside the art already gives the full title. A missing jacket should
    // still identify its format, even at a size where a single word won't fit.
    @Composable fun Jacket(path: String?, side: Dp, audio: Boolean) {
        val height = if (audio) side else side * 1.5f
        if (path == null) Box(Modifier.size(side, height).border(1.5.dp, Ink.Black), Alignment.Center) {
            GlyphMark(if (audio) Glyph.HEADPHONES else Glyph.BOOK, side * .56f)
        } else Cover(path, book.title, height / 1.5f, square = audio, side = side)
    }
    Box(modifier.size(width), Alignment.Center) {
        if (book.audio != null && book.hasText) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                Jacket(book.coverPath, width * .51f, false)
                Jacket(book.audio.coverPath, width * .43f, true)
            }
        } else if (book.hasText) Jacket(book.coverPath, width / 1.5f, false)
        else Jacket(book.audio?.coverPath ?: book.coverPath, width, true)
    }
}

@Composable
private fun Star(filled: Boolean, size: Dp) = Canvas(Modifier.size(size)) {
    val path = Path()
    val radius = this.size.width * .45f
    repeat(10) { i ->
        val r = if (i % 2 == 0) radius else radius*.5f
        val a = (i - 2.5) * PI/5
        val x = center.x + r * cos(a).toFloat()
        val y = center.y + r * sin(a).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    if (filled) drawPath(path, Ink.Black)
    drawPath(path, Ink.Black, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
}

@Composable
internal fun RatingLink(bookId: Long, audio: Boolean = false, onOpen: () -> Unit) {
    val shelf = LocalShelfUi.current
    if (shelf.onRate == null) return
    val edition = shelf.edition(bookId)
    val stars = if (audio) edition.audioRating else edition.rating
    val format = if (audio) "audiobook" else "ebook"
    val name = if (edition.mixed) "Your $format rating" else "Your rating"
    val label = if (stars != null) name else "Rate this " + (if (edition.mixed) format else "book")
    FlowRow(Modifier.fillMaxWidth().heightIn(min = Dim.touch).clickable(role = Role.Button, onClick = onOpen)
        .semantics { stateDescription = stars?.let { "$it of 5" } ?: "Unrated" }
        .padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.Center) {
        Row(Modifier.align(Alignment.CenterVertically), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (i in 1..5) Star(i <= (stars ?: 0), 22.dp)
        }
        Label(label, Type.strong, Modifier.align(Alignment.CenterVertically))
    }
}

@Composable
internal fun RatingSheet(bookId: Long, title: String, audio: Boolean = false, dismiss: () -> Unit) {
    val shelf = LocalShelfUi.current
    val edition = shelf.edition(bookId)
    val rate = shelf.onRate
    val stars = if (audio) edition.audioRating else edition.rating
    val heading = if (!edition.mixed) "Your rating" else if (audio) "Your audiobook rating" else "Your ebook rating"
    PageSheet(heading, dismiss, done = true) {
        Label(title, Type.body, Modifier.withTheNext(), lines = 2)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= Dim.touch * 5) {
                Row(Modifier.fillMaxWidth().selectableGroup().padding(vertical = 12.dp)) {
                    for (i in 1..5) Column(Modifier.weight(1f)
                        .selectable(stars == i, enabled = rate != null, role = Role.RadioButton) { rate?.invoke(bookId, audio, i) }
                        .semantics { contentDescription = if (i == 1) "1 star" else "$i stars" }.padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Star(i <= (stars ?: 0), 40.dp)
                    }
                }
            } else Column {
                for (i in 1..5) PickRow(i, stars, "$i of 5") { rate?.invoke(bookId, audio, it) }
            }
        }
        if (stars == null) Label("Unrated", Type.strong)
        else if (rate != null) SrButton("Clear rating", { rate(bookId, audio, null) })
    }
}

@Composable
internal fun BookmarkSheet(bookId: Long, capture: MarkCapture?, dismiss: () -> Unit) {
    val shelf = LocalShelfUi.current
    val marks = shelf.bookmarks(bookId)
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    var existing by remember { mutableStateOf(emptySet<String>()) }
    // Room may emit the saved bookmark after the tap returns. Only promote its new row,
    // keeping older bookmarks at the same position independently actionable.
    val added = if (capture != null && result == true) marks.firstOrNull {
        it.id !in existing && it.audio == capture.audio && it.label == capture.label.take(96)
    } else null
    val ordered = if (added == null) marks else listOf(added) + marks.filterNot { it.id == added.id }
    PageSheet("Bookmarks", dismiss) {
        if (capture != null && result != true) Column(Modifier.padding(bottom = 14.dp)) {
            Label(capture.label, Type.body, Modifier.padding(bottom = 8.dp))
            SrButton(if (saving) "Saving" else "Add bookmark here", {
                if (!saving) {
                    existing = marks.mapTo(mutableSetOf()) { it.id }
                    saving = true
                    scope.launch { try { result = capture.save() } finally { saving = false } }
                }
            }, primary = true, enabled = !saving, glyph = Glyph.BOOKMARK)
            if (result == false) Label("Couldn’t save this bookmark. Try again.", Type.strong)
        }
        if (marks.isEmpty() && result != true) Label("No bookmarks yet", Type.quiet)
        for (mark in ordered) key(mark.id) {
            val kind = if (mark.audio) "Audiobook" else "Ebook"
            val open = shelf.onOpenMark?.takeIf { mark.available }
            val remove = shelf.onRemoveMark
            val detail = when {
                !mark.available -> "$kind unavailable"
                mark.pending -> "Sync pending"
                mark == added && capture?.hosted == false -> "Saved on this device"
                else -> null
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).semantics { if (mark == added) liveRegion = LiveRegionMode.Polite }) {
                    TaskRow(ShelfTask("$kind, ${mark.label}", detail,
                        open?.let { { dismiss(); it(bookId, mark.id) } }))
                }
                if (remove != null) GlyphButton(Glyph.CLOSE, "Remove $kind bookmark at ${mark.label}", { removing = mark.id })
            }
            if (removing == mark.id && remove != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SrButton("Remove bookmark", {
                    removing = null
                    if (mark == added) result = null
                    remove(bookId, mark.id)
                })
                SrButton("Keep", { removing = null })
            }
        }
    }
}
