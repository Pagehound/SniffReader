package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.AudioFolderInfo
import codes.noli.sniffreader.data.folder.FolderIssue
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.data.ListeningSettings
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.data.account.isUnprotected
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AudioNote
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ListenStep
import codes.noli.sniffreader.domain.byline
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.shortChapter
import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.listen.StopAfter
import codes.noli.sniffreader.listen.VoiceTrouble
import kotlinx.coroutines.delay

/** Everything she can do with recordings. */
data class AudioActions(
    val onListen: (bookId: Long) -> Unit = {},
    val onToggle: () -> Unit = {},
    /** Seconds, back or forward. */
    val onSkip: (Int) -> Unit = {},
    val onChapter: (Int) -> Unit = {},
    val onGoTo: (Double) -> Unit = {},
    val onSpeed: (Float) -> Unit = {},
    /** Returns how loud it is then, from 0 to 10. */
    val onVolume: (Int) -> Int = { 6 },
    val onStopAfter: (StopAfter) -> Unit = {},
    /** The other device's place: go there, or stay. */
    val onAnswer: (shown: ServerListening, there: Boolean) -> Unit = { _, _ -> },
    val onClose: () -> Unit = {},
    val onGet: (itemId: String) -> Unit = {},
    val onRemove: (itemId: String) -> Unit = {},
    val onSeparate: (bookId: Long) -> Unit = {},
    /** The audio goes back to where she had listened, and the page with it. */
    val onGoBack: (bookId: Long) -> Unit = {},
    /** Heard to the end, perhaps asleep: her page goes back to where it was, and the audio with it. */
    val onPageBack: (bookId: Long) -> Unit = {},
    val onConnect: (server: String, username: String, password: String) -> Unit = { _, _, _ -> },
    val onChooseFolder: () -> Unit = {},
    val onCheckFolder: () -> Unit = {},
    val onStopFolder: () -> Unit = {},
    val onSignOut: () -> Unit = {},
    val onSync: () -> Unit = {},
    val onAnalysis: (AnalysisTarget, AnalysisAction) -> Unit = { _, _ -> },
)

/** "Read by Claire Danes, 13 h 32 min". */
fun readBy(a: Audio): String = listOfNotNull(a.narrators.joinToString(" and ").ifEmpty { null }?.let { "Read by ${if (a.narrators.size > 2) "${a.narrators[0]} and others" else it}" }, AudioRules.duration(a.seconds)).joinToString(", ")

/** Where its audio is. */
fun whereAudio(a: Audio, room: Boolean = true): String = when {
    a.local -> if (a.here) "In your folder" else "Audiobook unavailable"
    a.here -> "On this device"
    a.onItsWay -> "Download queued"
    a.failed -> if (room) "Couldn't be downloaded" else "Not enough space on this device"
    else -> "On the server"
}

/** "5 h 12 min", or "8 min" near the start. */
fun moment(seconds: Double): String = if (seconds < 30) "the start" else AudioRules.duration(seconds)

// ---- one book's recording ----

private fun downloadStatus(audio: Audio, download: AudioDownload?, online: Boolean) = when {
    audio.failed -> "Download failed"
    download?.active == true -> "Downloading"
    !online -> "Waiting for Wi-Fi"
    else -> "Download queued"
}

internal fun downloadSummary(audio: Audio, download: AudioDownload?, online: Boolean): String {
    val status = downloadStatus(audio, download, online)
    val percent = download?.percent ?: return status
    return when {
        download.active -> "$status $percent%"
        percent == 0 -> status
        audio.failed -> "Download failed at $percent%"
        else -> "$percent% downloaded"
    }
}

/** One indicator for all the files, independent of the page or chapter she has reached. */
@Composable
internal fun DownloadPanel(audio: Audio, download: AudioDownload?, online: Boolean, actions: AudioActions) {
    val percent = download?.percent
    val saved = download?.saved ?: 0L
    val total = download?.total ?: audio.size
    val amount = when {
        saved == 0L -> "0 MB"
        saved < 1_000_000L -> "Less than 1 MB"
        else -> "${saved / 1_000_000} MB"
    }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label(downloadStatus(audio, download, online), Type.strong, Modifier.weight(1f))
            if (percent != null) Label("$percent%", Type.strong, Modifier.padding(start = 12.dp))
        }
        if (percent != null) ProgressLine(percent / 100.0, Modifier.fillMaxWidth().padding(top = 10.dp))
        FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            val detail = when {
                download == null -> if (total > 0) AudioRules.size(total) else "Size unknown"
                total > 0 -> "$amount of ${(total + 999_999) / 1_000_000} MB"
                else -> "$amount saved"
            }
            Label(detail, Type.quiet, Modifier.padding(end = 12.dp))
            if (audio.failed) SrButton("Try again", { actions.onGet(audio.itemId) }, glyph = Glyph.DOWNLOAD)
            else SrButton("Cancel download", { actions.onRemove(audio.itemId) })
        }
    }
}

@Composable
fun AudiobookScreen(book: LibraryBook, audio: Audio, online: Boolean, actions: AudioActions, onBack: () -> Unit, places: Places = Places.TOGETHER, wayBack: AudioNote? = null, analysis: Analysis? = null, download: AudioDownload? = null, folder: AudioFolderInfo? = null) = Box(Modifier.fillMaxSize()) {
    val info = LocalShelfUi.current.edition(book.bookId)
    var rating by rememberSaveable(book.bookId) { mutableStateOf(false) }
    BehindSheet(rating) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader("Audiobook", onBack)
            PagedColumn(Modifier.padding(start = 68.dp, end = Dim.margin)) {
                Label(book.title, Type.book, lines = 2)
                Label(readBy(audio), Type.quiet, Modifier.padding(top = 2.dp, bottom = 20.dp), lines = 2)
                if (info.mixed) RatingLink(book.bookId, audio = true) { rating = true }
                if (audio.local) Setting(whereAudio(audio), when {
                    audio.here -> listOfNotNull(folder?.name, AudioRules.size(audio.size)).joinToString(" · ")
                    folder?.issue == FolderIssue.PERMISSION -> "Give Sniff Reader access to the folder again."
                    folder != null && folder.checked == null -> folder.description()
                    else -> "Check that the card is in and all the files are still in your folder. Your place is saved."
                }) {
                    if (!audio.here) CheckAudioFolder(folder, actions)
                }
                else if (audio.onItsWay || info.audioDownload && audio.failed && download != null && download.saved > 0) DownloadPanel(audio, download, online, actions)
                else Setting(whereAudio(audio), AudioRules.size(audio.size) + if (!audio.here && !online) ". Listening needs Wi-Fi." else "") {
                    if (audio.here) SrButton("Remove audiobook", { actions.onRemove(audio.itemId) }) else if (info.audioDownload) SrButton(if (audio.failed) "Try again" else "Get audiobook", { actions.onGet(audio.itemId) }, glyph = Glyph.DOWNLOAD)
                }
                if (book.hasText && info.remote == null) Label(when {
                    audio.proof == Proof.DIFFERENT -> "It isn't the same text as the ebook, so page and audio stay apart."
                    places == Places.APART -> "Page and audio stay separate. Change this in Editions."
                    audio.proof == Proof.PROVEN -> "Page and audio are kept together."
                    else -> "Sniff Reader checks that the narration matches before syncing your place."
                }, modifier = Modifier.padding(top = 16.dp))
                if (info.remote == null && book.hasText && (!audio.local || audio.here) && places != Places.APART && audio.proof != Proof.DIFFERENT) {
                    when {
                        !book.downloaded || !audio.here -> Label(when {
                            audio.onItsWay && book.downloaded -> "You can analyze this pair once the download finishes."
                            !book.downloaded && !audio.here && !audio.onItsWay -> "Download both books to analyze them for Read Along."
                            !book.downloaded -> "Download the ebook from the book page to analyze this pair."
                            else -> "Download the audiobook to analyze this pair."
                        }, Type.quiet, Modifier.padding(top = 12.dp))
                        analysis != null -> AnalysisPanel(analysis, actions.onAnalysis)
                    }
                }
                if (info.previousAudio != null) TaskRow(info.previousAudio)
                else if (wayBack?.seconds != null) Setting("You last listened to ${moment(wayBack.seconds)}", AudioRules.chapterAt(audio.chapters, wayBack.seconds)?.let { AudioRules.name(audio.chapters, it) }) { SrButton("Go back there", { actions.onGoBack(book.bookId) }) }
            }
        }
    }
    if (rating) RatingSheet(book.bookId, book.title, audio = true) { rating = false }
}

internal fun AudioFolderInfo.description(): String {
    val count = if (found == 1) "1 audiobook" else "$found audiobooks"
    val skippedText = when (skipped) {
        0 -> ""
        1 -> " · 1 file skipped"
        else -> " · $skipped files skipped"
    }
    return when {
        current > 0 -> "Checking file $current of $total"
        issue == FolderIssue.PERMISSION -> "Choose the folder again to restore access."
        issue == FolderIssue.UNREADABLE -> "Can't open the folder. Check the card and try again."
        issue == FolderIssue.PARTIAL -> "Couldn't check the whole folder. Check the card and try again.$skippedText"
        checked == null -> "Checking folder"
        else -> count + skippedText
    }
}

@Composable
internal fun CheckAudioFolder(folder: AudioFolderInfo?, actions: AudioActions) {
    if (folder?.issue == FolderIssue.PERMISSION) SrButton("Choose folder again", actions.onChooseFolder)
    else SrButton("Check now", actions.onCheckFolder, enabled = folder?.checked != null && folder.current == 0)
}

// ---- while she listens ----

/** What the voice is doing, in words. They change once a minute, and with them everything that's drawn. */
class VoiceNow(p: Playing, speed: Float) {
    val itemId = p.itemId
    val on = p.on
    val shown = p.at
    val bookLeft = "${AudioRules.duration((p.length - p.at).coerceAtLeast(0.0) / speed)} left"
    val chapter: String? = p.chapter?.let { AudioRules.name(p.chapters, it) }
    /** At the speed she listens at. */
    val left: String = "${AudioRules.duration(p.left / speed)} left"
    val progress = if (p.length > 0) shown / p.length else 0.0
    val hasChapters = p.chapters.isNotEmpty()
    /** The same picture as long as this is the same. */
}

@Composable
fun rememberVoice(p: Playing, speed: Float): VoiceNow {
    val sample = remember(p.itemId, p.on, p.trouble, p.stopAfter, speed) { VoiceSample(p, speed) }
    return sample.at(p, speed, android.os.SystemClock.elapsedRealtime())
}

/** The transport still receives every position. E-ink only needs a minute tick or a seek. */
internal class VoiceSample(p: Playing, speed: Float, now: Long = android.os.SystemClock.elapsedRealtime()) {
    private var rendered = VoiceNow(p, speed)
    private var updated = now
    fun at(p: Playing, speed: Float, now: Long): VoiceNow {
        val age = now - updated
        val expected = rendered.shown + if (p.on) age * speed / 1000.0 else 0.0
        if (age >= 60_000 || p.on != rendered.on || kotlin.math.abs(p.at - expected) >= 5.0 || !p.on && p.at != rendered.shown) {
            updated = now
            rendered = VoiceNow(p, speed)
        }
        return rendered
    }
}

/** At the bottom of every page of the library. */
@Composable
fun VoiceStrip(playing: Playing, speed: Float, onToggle: () -> Unit, onClose: (() -> Unit)? = null, v: VoiceNow = rememberVoice(playing, speed), onOpen: () -> Unit) {
    AwaitWaveform(playing.itemId)
    Column(Modifier.background(Ink.White)) {
        Edge()
        Row(Modifier.fillMaxWidth().height(64.dp).clickable(role = Role.Button, onClickLabel = "Open the audiobook", onClick = onOpen).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            GlyphButton(if (v.on) Glyph.PAUSE else Glyph.PLAY, if (v.on) "Pause" else "Play", onToggle, Modifier.width(72.dp))
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                // The waveform runs under both, or its bars have no room on a phone.
                Row {
                    Label(playing.title + v.chapter?.let { ", ${shortChapter(it)}" }.orEmpty(), modifier = Modifier.weight(1f), lines = 1)
                    Label(v.left, Type.strong, Modifier.padding(start = 12.dp), lines = 1)
                }
                BookWaveform(playing.itemId, v.progress, 22.dp, Modifier.padding(top = 4.dp), playhead = true)
            }
            if (!v.on && onClose != null) GlyphButton(Glyph.CLOSE, "Close player", onClose)
            else GlyphMark(Glyph.UP, 26.dp)
        }
    }
}

/** In place of the footer while the voice is on. A little higher: the rest lies in the page's own margin, so no word moves. */
@Composable
fun ReaderStrip(playing: Playing, speed: Float, onToggle: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier, /** What the book calls it, while the pages turn with the voice. */ chapter: String? = null, onPlayer: (() -> Unit)? = null, pageKey: Any? = null) {
    val v = remember(playing.itemId, playing.on, chapter, speed, pageKey) { VoiceNow(playing, speed) }
    Row(modifier.fillMaxWidth().height(Dim.touch).sheet().clickable(role = Role.Button, onClickLabel = "Open the controls", onClick = onOpen).padding(end = Dim.margin), verticalAlignment = Alignment.CenterVertically) {
        GlyphButton(if (v.on) Glyph.PAUSE else Glyph.PLAY, if (v.on) "Pause" else "Play", onToggle, Modifier.width(72.dp))
        Label(chapter ?: v.chapter ?: playing.title, Type.quiet, Modifier.weight(1f).padding(end = 16.dp), lines = 1)
        Label(v.left, Type.quiet, Modifier.padding(end = 12.dp), lines = 1)
        if (onPlayer != null) GlyphButton(Glyph.HEADPHONES, "Open player", onPlayer) else GlyphMark(Glyph.UP, 22.dp)
    }
}

fun troubleText(t: VoiceTrouble) = when (t) {
    VoiceTrouble.FOLDER -> "Can’t read the audiobook. Check the card and folder in Settings."
    VoiceTrouble.OFFLINE -> "Can’t reach the server. Check Wi-Fi and try again."
    VoiceTrouble.SIGN_IN_AGAIN -> "The server doesn't accept your password any more. Sign in to Pagehound again in Settings."
    VoiceTrouble.GONE -> "The server doesn't have this recording any more."
    VoiceTrouble.FORMAT -> "This device can't play this recording."
    VoiceTrouble.OTHER -> "This recording doesn't play right now. Try again."
}

private enum class Over { NOTHING, CONTENTS, PANEL, MARKS, ALONG }

@Composable
fun ListenScreen(
    book: LibraryBook, audio: Audio, playing: Playing?, settings: ListeningSettings, actions: AudioActions,
    onLibrary: () -> Unit, volume: Int = 6, contentsAtStart: Boolean = false, panelAtStart: Boolean = false,
    online: Boolean = true, folder: AudioFolderInfo? = null, onRead: () -> Unit = {},
) {
    val ui = LocalShelfUi.current
    val info = ui.edition(book.bookId)
    var over by remember(audio.itemId) { mutableStateOf(if (contentsAtStart) Over.CONTENTS else if (panelAtStart) Over.PANEL else Over.NOTHING) }
    var capture by remember(audio.itemId) { mutableStateOf<MarkCapture?>(null) }
    val close = { over = Over.NOTHING }
    val keys = LocalPageKeys.current
    val skip by rememberUpdatedState { by: Int -> if (over == Over.NOTHING && playing != null) actions.onSkip(by * settings.skip) }
    LaunchedEffect(keys) { keys.collect { skip(it) } }
    BackHandler(enabled = over != Over.NOTHING, onBack = close)
    if (over == Over.CONTENTS && playing != null) {
        ContentsScreen(playing.chapters.indices.map {
            ContentsRow(AudioRules.name(playing.chapters, it), 0, it == playing.chapter)
        }, { actions.onGoTo(playing.chapters[it].start); close() }, close, bookId = book.bookId, audio = true) {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SrButton("Previous chapter", { close(); actions.onChapter(-1) })
                SrButton("Next chapter", { close(); actions.onChapter(1) })
            }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        BehindSheet(over != Over.NOTHING) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    LibraryButton(onLibrary)
                    Spacer(Modifier.weight(1f))
                    GlyphButton(Glyph.BOOKMARK, "Bookmarks", {
                        capture = ui.capture(book.bookId, true)
                        over = Over.MARKS
                    })
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Dim.margin), Alignment.Center) {
                    val side = minOf(maxWidth*.54f, maxHeight - 134.dp)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val path = audio.coverPath ?: book.coverPath.takeIf { !book.hasText }
                        if (side >= 72.dp && path != null) Cover(path, book.title, side/1.5f, square = true, side = side)
                        Label(book.title, if (this@BoxWithConstraints.maxHeight < 240.dp) Type.book else Type.screen,
                            Modifier.padding(top = 12.dp), lines = 2, align = TextAlign.Center)
                        Label(book.byline, Type.body, Modifier.padding(top = 4.dp), lines = 1, align = TextAlign.Center)
                    }
                }
                // Give a newly requested player time to attach. After process death the
                // same headphones can reopen it, once per attempt and never over a pause.
                var retry by remember(audio.itemId, playing == null) { mutableStateOf(false) }
                LaunchedEffect(audio.itemId, playing == null, retry) {
                    if (playing == null && !retry) { delay(1_500); retry = true }
                }
                val listenStep = audio.step(online)
                val recover: (() -> Unit)? = if (playing == null && retry && info.canListen &&
                    listenStep != ListenStep.WAITING_FOR_WIFI) ({
                    retry = false
                    if (listenStep == ListenStep.FOLDER) ui.onAudio?.invoke(book.bookId)
                    else actions.onListen(book.bookId)
                }) else null
                if (book.hasText) ModeBar(
                    ReadingMode.LISTEN, onRead, recover, {
                        launchAlong(book, info, ui, setup = {
                            when {
                                info.conflict?.open != null -> info.conflict.open.invoke()
                                info.places == Places.APART -> ui.onEditions?.invoke(book.bookId)
                                else -> ui.onAlongSetup?.invoke(book.bookId)
                            }
                        }) { over = Over.ALONG }
                    }, Modifier.padding(horizontal = Dim.margin, vertical = 8.dp),
                    inBook = true, ebook = book.ebookStatus(info, online),
                    canListen = playing != null || recover != null,
                )
                if (playing == null) {
                    if (retry && info.canListen && !book.hasText) Box(Modifier.padding(horizontal = Dim.margin).padding(bottom = 28.dp)) {
                        ListenButton(listenStep, { actions.onListen(book.bookId) }, Modifier.fillMaxWidth().heightIn(min = 72.dp), primary = true)
                    }
                    if (retry && book.hasText && listenStep == ListenStep.WAITING_FOR_WIFI)
                        Label("Listening needs Wi-Fi.", Type.quiet, Modifier.padding(horizontal = Dim.margin, vertical = 8.dp))
                    return@Column
                }
                val question = playing.question?.takeIf { !playing.on }
                when {
                    playing.trouble == VoiceTrouble.FOLDER -> Column(Modifier.padding(Dim.margin), Arrangement.spacedBy(12.dp)) {
                        if (audio.here) ListenButton(ListenStep.LISTEN, { actions.onListen(book.bookId) })
                        else {
                            Label(troubleText(VoiceTrouble.FOLDER))
                            CheckAudioFolder(folder, actions)
                        }
                    }
                    playing.trouble != null && playing.trouble != VoiceTrouble.OFFLINE && playing.trouble != VoiceTrouble.OTHER ->
                        Label(troubleText(playing.trouble), modifier = Modifier.padding(Dim.margin))
                    question != null -> ListeningQuestion(question, { actions.onAnswer(question, true) }, { actions.onAnswer(question, false) })
                    else -> {
                        if (playing.trouble != null) Label(troubleText(playing.trouble), Type.strong,
                            Modifier.padding(start = Dim.margin, end = Dim.margin, bottom = 12.dp))
                        PlayerTransport(playing, settings, actions, { over = Over.CONTENTS }, { over = Over.PANEL })
                    }
                }
            }
        }
        when (over) {
            Over.MARKS -> BookmarkSheet(book.bookId, capture, close)
            Over.ALONG -> AlongSheet(book, info, close)
            Over.PANEL -> if (playing != null) {
                Box(Modifier.fillMaxSize().clickable(onClickLabel = "Close", onClick = close), Alignment.BottomCenter) {
                    VoicePanel(settings.speed, volume, playing.stopAfter, playing.chapters.isNotEmpty(), actions, close)
                }
            }
            else -> Unit
        }
    }
}

@Composable
private fun PlayerTransport(
    playing: Playing, settings: ListeningSettings, actions: AudioActions,
    contents: () -> Unit, panel: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Dim.margin)) {
    val v = rememberVoice(playing, settings.speed)
    val narrow = maxWidth < 370.dp
    Column(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (v.hasChapters) Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
            .clickable(role = Role.Button, onClickLabel = "Chapters", onClick = contents), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Label(v.chapter ?: "Chapters", Type.strong, Modifier.weight(1f, fill = false), lines = 2, align = TextAlign.Center)
            GlyphMark(Glyph.FORWARD, 24.dp)
        }
        BookWaveform(playing.itemId, v.progress, if (narrow) 48.dp else 64.dp, playhead = true, marks = rememberMarks(playing.chapters, playing.length))
        WaveformNote(playing.itemId)
        AwaitWaveform(playing.itemId)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceBetween) {
            Label(elapsed(v.shown), Type.strong)
            Label(v.bookLeft, Type.quiet)
        }
        val speed = "%.2f".format(java.util.Locale.US, settings.speed).trimEnd('0').trimEnd('.') + "×"
        @Composable fun Speed() = Box(Modifier.size(64.dp).clickable(role = Role.Button, onClickLabel = "Speed, volume and sleep", onClick = panel), Alignment.Center) {
            Label(speed, Type.strong)
        }
        @Composable fun Timer() = GlyphButton(Glyph.MOON, "Sleep timer", panel)
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            if (!narrow) Speed()
            SkipButton(settings.skip, -1) { actions.onSkip(-settings.skip) }
            Box(Modifier.size(84.dp).clip(CircleShape).background(Ink.Black).clickable(role = Role.Button, onClick = actions.onToggle)
                .semantics { contentDescription = if (v.on) "Pause" else "Play" }, Alignment.Center) {
                GlyphMark(if (v.on) Glyph.PAUSE else Glyph.PLAY, 40.dp, Ink.White)
            }
            SkipButton(settings.skip, 1) { actions.onSkip(settings.skip) }
            if (!narrow) Timer()
        }
        if (narrow) Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) { Speed(); Timer() }
    }
}

/** Another device is elsewhere in the recording. */
@Composable
fun ListeningQuestion(there: ServerListening, onGo: () -> Unit, onStay: () -> Unit) = Column(Modifier.sheet()) {
    Edge()
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 14.dp), Arrangement.spacedBy(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Label(if (there.finished) "On your other device you finished it." else "Your other device is at ${moment(there.seconds)}.", modifier = Modifier.widthIn(min = 200.dp).weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { SrButton(if (there.finished) "Mark finished" else "Go there", onGo, margin = 16.dp); SrButton("Stay here", onStay, margin = 16.dp) }
    }
}

/** Chapter, time left, and everything to move around with. */
@Composable
fun VoiceControls(playing: Playing, settings: ListeningSettings, actions: AudioActions, onContents: () -> Unit, onPanel: () -> Unit, /** What the book calls it, where the pages turn with the voice. */ chapter: String? = null) = Column(Modifier.sheet()) {
    val v = rememberVoice(playing, settings.speed)
    Edge()
    Column(Modifier.padding(horizontal = Dim.margin).padding(top = 14.dp, bottom = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label(chapter ?: v.chapter ?: playing.title, Type.book, Modifier.weight(1f).padding(end = 24.dp), lines = 1)
            Label(v.left, Type.strong)
        }
        ChapterLine(v.progress, playing.chapters, playing.length, Modifier.fillMaxWidth().padding(top = 10.dp))
        Row(Modifier.fillMaxWidth().padding(top = 14.dp).height(84.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            if (v.hasChapters) GlyphButton(Glyph.BACK, "Previous chapter", { actions.onChapter(-1) }) else Spacer(Modifier.width(Dim.touch))
            SkipButton(settings.skip, -1) { actions.onSkip(-settings.skip) }
            Box(Modifier.size(84.dp).clip(CircleShape).background(Ink.Black).clickable(role = Role.Button, onClick = actions.onToggle).semantics { contentDescription = if (v.on) "Pause" else "Play" }, Alignment.Center) {
                GlyphMark(if (v.on) Glyph.PAUSE else Glyph.PLAY, 46.dp, Ink.White)
            }
            SkipButton(settings.skip, 1) { actions.onSkip(settings.skip) }
            if (v.hasChapters) GlyphButton(Glyph.FORWARD, "Next chapter", { actions.onChapter(1) }) else Spacer(Modifier.width(Dim.touch))
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), Arrangement.spacedBy(12.dp)) {
            if (v.hasChapters) SrButton("Contents", onContents, Modifier.weight(3f), margin = 8.dp)
            SrButton("Speed, volume, sleep", onPanel, Modifier.weight(4f), margin = 8.dp)
        }
    }
}

/** An arrow that goes round, and how many seconds. */
@Composable
private fun SkipButton(seconds: Int, by: Int, onClick: () -> Unit) = Box(
    Modifier.size(72.dp).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = "$seconds seconds ${if (by < 0) "back" else "forward"}" }, Alignment.Center,
) {
    Box(Modifier.size(46.dp).drawBehind {
        val s = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = 3.dp.toPx()
        // It begins at the arrow and leaves a gap in front of it.
        drawArc(Ink.Black, -90f, -by * 310f, false, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset), style = s)
        val tip = Offset(size.width / 2, inset); val out = by * 7.dp.toPx()
        drawPath(Path().apply { moveTo(tip.x - out, tip.y - 6.dp.toPx()); lineTo(tip.x, tip.y); lineTo(tip.x - out, tip.y + 6.dp.toPx()) }, Ink.Black, style = s)
    }.clearAndSetSemantics {}, Alignment.Center) { Label("$seconds", Type.strong) }
}

/** How fast, how loud, and when it stops. [volume] is from 0 to 10. */
@Composable
fun VoicePanel(speed: Float, volume: Int, stopAfter: StopAfter, hasChapters: Boolean, actions: AudioActions, onDone: () -> Unit) = Column(Modifier.sheet()) {
    val loud = remember { mutableIntStateOf(volume) }
    Edge()
    Column(Modifier.padding(horizontal = Dim.margin).padding(top = 12.dp, bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Listening", Type.section, Modifier.weight(1f))
            SrButton("Done", onDone)
        }
        TextRow("Speed") {
            StepButton(Glyph.MINUS, "Slower", speed > ListeningSettings.SPEEDS.first()) { actions.onSpeed(ListeningSettings.step(speed, -1)) }
            Label("${"%.2f".format(java.util.Locale.US, speed).trimEnd('0').trimEnd('.')}\u00d7", Type.section, Modifier.width(96.dp), align = TextAlign.Center)
            StepButton(Glyph.PLUS, "Faster", speed < ListeningSettings.SPEEDS.last()) { actions.onSpeed(ListeningSettings.step(speed, 1)) }
        }
        TextRow("Volume") {
            StepButton(Glyph.MINUS, "Quieter", loud.intValue > 0) { loud.intValue = actions.onVolume(-1) }
            Steps(loud.intValue - 1, 10)
            StepButton(Glyph.PLUS, "Louder", loud.intValue < 10) { loud.intValue = actions.onVolume(1) }
        }
        Label("Stop after", modifier = Modifier.padding(top = 8.dp, bottom = 8.dp))
        Choice(listOfNotNull(StopAfter.NEVER to "Never", StopAfter.MIN_15 to "15 min", StopAfter.MIN_30 to "30 min", StopAfter.MIN_60 to "60 min", (StopAfter.CHAPTER to "This chapter").takeIf { hasChapters }), stopAfter, actions.onStopAfter, padding = 12.dp)
    }
}
