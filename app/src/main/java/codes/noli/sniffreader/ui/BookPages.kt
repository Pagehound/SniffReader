package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import codes.noli.sniffreader.data.continueIn
import codes.noli.sniffreader.data.pagehound.ProgressAction
import codes.noli.sniffreader.data.pagehound.ProgressChoice
import codes.noli.sniffreader.data.pagehound.ProgressScope
import codes.noli.sniffreader.domain.Places
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.AuthorShelf
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ListenStep
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.byline
import codes.noli.sniffreader.domain.bookDescription
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.SeriesShelf
import codes.noli.sniffreader.domain.shortChapter
import codes.noli.sniffreader.domain.step

data class BookActions(
    val onBack: () -> Unit = {},
    val onBook: (LibraryBook) -> Unit = {},
    val onSeries: (seriesId: Long) -> Unit = {},
    val onAuthor: (name: String) -> Unit = {},
    /** The big button: reads, gets or retries. */
    val onStep: (LibraryBook, BookStep) -> Unit = { _, _ -> },
    val onProgress: suspend (ProgressChoice) -> Boolean = { false },
    val onPrepareReset: suspend (ProgressChoice) -> ProgressChoice? = { it },
    /** Null for a folder: her files are hers. */
    val onRemove: ((LibraryBook) -> Unit)? = {},
    val onCollections: (LibraryBook) -> Unit = {},
    val onDetails: (LibraryBook) -> Unit = {},
    val onListen: (LibraryBook) -> Unit = {},
    /** The page about its recording. */
    val onAudio: (LibraryBook) -> Unit = {},
    val onFilters: (() -> Unit)? = null,
    val filtered: Boolean = false,
)

fun books(n: Int) = if (n == 1) "1 book" else "$n books"

private fun state(b: LibraryBook) = when (b.status) {
    ReadStatus.FINISHED -> "Finished"
    ReadStatus.READING -> if (b.audio?.latest == true && b.audio.heard) "Listening, ${percent(b.audio.progress)}"
        else "Reading, ${percent(b.progress)}"
    ReadStatus.NOT_STARTED -> "Not started"
}

/** The whole series in order. The next one to read has its button right here. */
@Composable
fun SeriesScreen(
    shelf: SeriesShelf, online: Boolean, actions: BookActions, shareable: List<HostedFormat> = emptyList(),
) = Column(Modifier.fillMaxSize()) {
    ScreenHeader(shelf.name, actions.onBack) { actions.Filters() }
    val ui = LocalShelfUi.current
    ui.onShare?.let { share ->
        if (shareable.isNotEmpty()) SrButton("Share series", { share(shareable, true) }, Modifier.padding(horizontal = Dim.margin))
    }
    val authors = shelf.books.flatMap { it.authors }.distinct()
    Label(listOf(if (authors.size > 2) "Several authors" else authors.joinToString(" and "),
        books(shelf.books.size) + if (shelf.finishedCount > 0) ", ${shelf.finishedCount} finished" else "").filter { it.isNotEmpty() }.joinToString(" · "),
        Type.quiet, Modifier.padding(start = 68.dp, bottom = 12.dp), lines = 1)
    val page = rememberSaveable { mutableIntStateOf(-1) }
    val next = shelf.next
    val compact = LocalConfiguration.current.screenWidthDp < 540 || LocalDensity.current.fontScale > 1.2f
    PagedGrid(shelf.books, Across.LIST, if (compact) 178.dp else 106.dp, page, Modifier.weight(1f).padding(horizontal = Dim.margin), startAt = shelf.books.indexOf(next).coerceAtLeast(0)) { book ->
        Row(Modifier.fillMaxSize().clickable(role = Role.Button) { actions.onBook(book) }, verticalAlignment = Alignment.CenterVertically) {
            Label(book.seriesIndex?.let(SeriesRules::number).orEmpty(), if (compact) Type.book else Type.screen,
                Modifier.width(if (compact) 46.dp else 72.dp).padding(end = 12.dp), lines = 1, align = TextAlign.End)
            BookCover(book, if (compact) 74.dp else 62.dp)
            @Composable fun resume() {
                if (book != next) return
                val info = LocalShelfUi.current.filterEdition(book.bookId)
                val step = book.step(online)
                if (info.canListen && book.audio != null && (!book.hasText || step == BookStep.GET && book.audio.ready))
                    ListenButton(book.audio.step(online), { actions.onListen(book) }, primary = true)
                else if (book.hasText && (book.readingCopyId != null || book.downloaded || info.ebookDownload)) BookButton(step, { actions.onStep(book, step) })
            }
            Column(Modifier.weight(1f).padding(horizontal = if (compact) 12.dp else 20.dp)) {
                Label(book.title, Type.book.copy(fontSize = Type.section.fontSize, lineHeight = Type.section.lineHeight), lines = 2)
                Label(state(book), Type.quiet, Modifier.padding(top = 2.dp), lines = 1)
                if (compact && book == next) Box(Modifier.padding(top = 8.dp)) { resume() }
            }
            if (!compact) resume()
        }
    }
}

/** Their series first, then their single books. */
@Composable
fun AuthorScreen(author: AuthorShelf, actions: BookActions) = Column(Modifier.fillMaxSize()) {
    ScreenHeader(author.name, actions.onBack) { actions.Filters() }
    Label(books(author.books.size) + if (author.finishedCount > 0) ", ${author.finishedCount} finished" else "", Type.quiet, Modifier.padding(start = 68.dp, bottom = 16.dp))
    val page = rememberSaveable { mutableIntStateOf(0) }
    PagedGrid(author.series + author.singles, Across.SHELVES, cellHeight = CELL, page, Modifier.weight(1f).padding(horizontal = Dim.margin)) { item ->
        when (item) {
            is SeriesShelf -> SeriesTile(item) { actions.onSeries(it.seriesId) }
            is LibraryBook -> GroupTile(item.title, listOf(item), state(item), single = item) { actions.onBook(item) }
        }
    }
}

private enum class BookPanel { NONE, MORE, EDITIONS, MANAGE, RATING, MARKS, ABOUT, ANALYSIS, ALONG, RECORDINGS, MY_EDITION }

private fun ProgressChoice.label(pair: Boolean, otherCopy: Boolean = false): String {
    if (action == ProgressAction.RESET) return when {
        scope == ProgressScope.BOTH -> "Reset both editions"
        !pair -> "Reset progress"
        scope == ProgressScope.EBOOK -> "Reset ebook progress"
        else -> "Reset audiobook progress"
    }
    val target = when {
        scope == ProgressScope.BOTH -> "both editions "
        pair -> if (scope == ProgressScope.EBOOK) "ebook " else "audiobook "
        otherCopy -> "this copy "
        else -> ""
    }
    return "Mark $target" + if (action == ProgressAction.FINISH) "finished" else "unfinished"
}

@Composable
fun BookScreen(
    book: LibraryBook, online: Boolean, actions: BookActions, together: Boolean = false,
    analysis: Analysis? = null, download: AudioDownload? = null, showEditions: Boolean = false,
    copies: List<LibraryBook> = emptyList(),
    audioActions: AudioActions = AudioActions(), showAlong: Boolean = false,
) {
    val ui = LocalShelfUi.current
    val info = ui.edition(book.bookId)
    val audio = book.audio
    var panel by rememberSaveable(book.bookId, showEditions, showAlong) {
        mutableStateOf(when {
            showEditions -> BookPanel.EDITIONS
            showAlong -> BookPanel.ALONG
            else -> BookPanel.NONE
        })
    }
    // A confirmation is deliberately not restored onto a new account, edition or job.
    var separation by remember(panel, book.bookId, audio?.itemId, info.sharedPair, info.onSeparate != null) {
        mutableStateOf<(() -> Unit)?>(null)
    }
    var removePrevious by remember(panel, book.bookId) { mutableStateOf<(suspend () -> Boolean)?>(null) }
    val close = { if (showAlong) actions.onBack() else panel = BookPanel.NONE }
    val editions = { panel = BookPanel.EDITIONS }
    val pair = book.hasText && audio != null
    val finishedElsewhere = book.status == ReadStatus.NOT_STARTED && book.continueIn(copies) == null &&
        copies.any { it.hasText && it.status == ReadStatus.FINISHED }
    val description = remember(book.description) { bookDescription(book.description) }
    val job = info.remote
    val owner = if (job == null) "This device" else "Pagehound"
    val status = when {
        job == null -> analysis?.summary()
        job.required == RequiredDownload.AUDIOBOOK && audio != null && (audio.onItsWay || audio.failed) ->
            downloadSummary(audio, download, online)
        job.required == RequiredDownload.EBOOK && !book.downloaded && !book.absent ->
            if (book.failed) "Ebook download failed" else if (online) "Getting ebook" else "Waiting for Wi-Fi"
        else -> listOfNotNull(job.status, job.percent?.let { "$it%" }).joinToString(" · ")
    }
    val goToAudio = { actions.onAudio(book) }
    val sharing = ui.onShare?.let { share ->
        val formats = listOfNotNull(info.ebook, info.recording).filter { it.actions.isNotEmpty() }
        if (formats.isEmpty()) null else ShelfTask("Sharing and access") { close(); share(formats, false) }
    }
    val choices = info.progress?.takeIf { it.book == book.bookId && it.recording == audio?.itemId &&
        (it.page != null) == book.hasText }?.choices().orEmpty()
    val (resets, marks) = choices.partition { it.action == ProgressAction.RESET }
    val manage = when {
        resets.isNotEmpty() -> ShelfTask("Manage editions") { panel = BookPanel.MANAGE }
        else -> sharing?.copy(title = "Manage editions")
    }
    val progressScope = rememberCoroutineScope()
    var busy by remember(book.bookId) { mutableStateOf(false) }
    var failed by remember(panel, book.bookId) { mutableStateOf(false) }
    var reset by remember(panel, book.bookId) { mutableStateOf<ProgressChoice?>(null) }
    var beforePause by remember(panel, book.bookId) { mutableStateOf<ProgressChoice?>(null) }
    fun prepareReset(choice: ProgressChoice) {
        if (busy) return
        busy = true
        failed = false
        progressScope.launch {
            beforePause = choice
            reset = actions.onPrepareReset(choice)
            failed = reset == null
            busy = false
        }
    }
    fun apply(choice: ProgressChoice) {
        if (busy) return
        busy = true
        failed = false
        progressScope.launch {
            if (actions.onProgress(choice)) close() else failed = true
            busy = false
        }
    }
    val analyze = { if (job == null) goToAudio() else panel = BookPanel.ANALYSIS }
    Box(Modifier.fillMaxSize()) {
        BehindSheet(panel != BookPanel.NONE) {
            Column(Modifier.fillMaxSize().padding(horizontal = Dim.margin)) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GlyphButton(Glyph.BACK, "Back", actions.onBack)
                    Spacer(Modifier.weight(1f))
                    GlyphButton(Glyph.BOOKMARK, "Bookmarks", { panel = BookPanel.MARKS })
                    GlyphButton(Glyph.MORE, "More", { panel = BookPanel.MORE })
                }
                PagedColumn {
                    LeadBook(book, online, null, { actions.onStep(book, book.step(online)) }, { actions.onListen(book) },
                        setup = { panel = BookPanel.ALONG }) { panel = BookPanel.RATING }
                    book.continueIn(copies)?.let { current ->
                        val source = ui.filterEdition(current.bookId).ebookSource ?: "On this device"
                        TaskRow(ShelfTask("Continue reading another copy", "$source · " + pageLocation(current)) {
                            actions.onStep(current, BookStep.CONTINUE)
                        })
                    }
                    if (pair) {
                        when {
                            info.conflict != null -> TaskRow(info.conflict)
                            info.places == Places.APART -> TaskRow(ShelfTask("Places kept separate", "Change in Editions", editions))
                            info.ready == true -> Label(positions(book, info.tied ?: together), Type.quiet,
                                Modifier.padding(bottom = 16.dp))
                        }
                    } else if (book.status != ReadStatus.NOT_STARTED) PlaceSummary(book)
                    if (!description.isNullOrBlank()) Column(Modifier.fillMaxWidth().clickable(role = Role.Button,
                        onClickLabel = "Full description") { panel = BookPanel.ABOUT }) {
                        Rule()
                        Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Label("About the book", Type.book, Modifier.weight(1f))
                            GlyphMark(Glyph.FORWARD, 24.dp)
                        }
                        Label(description, Type.body, Modifier.padding(top = 6.dp, bottom = 18.dp), lines = 3)
                    }
                    Column {
                        Rule()
                        val formats = when {
                            info.ebook?.isPrivate == true && info.recording?.isPrivate == true -> "Private ebook and audiobook"
                            info.ebook?.isPrivate == true -> if (pair) "Private ebook, audiobook in ${info.recording?.library ?: info.audioSource}" else "Private ebook"
                            info.recording?.isPrivate == true -> if (pair) "Ebook in ${info.ebook?.library ?: info.ebookSource} and private audiobook" else "Private audiobook"
                            pair -> "Ebook and audiobook"
                            book.hasText -> "Ebook"
                            else -> "Audiobook"
                        }
                        val note = when {
                            finishedElsewhere -> " · Finished in another copy"
                            pair && book.status == ReadStatus.FINISHED -> " · Finished"
                            else -> ""
                        }
                        TaskRow(ShelfTask("Editions", formats + note, editions))
                    }
                    if (audio != null && (audio.onItsWay || audio.failed))
                        TaskRow(ShelfTask("Audiobook download", downloadSummary(audio, download, online), goToAudio))
                    if (pair && status != null) Column(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
                        .clickable(role = Role.Button, onClick = analyze).padding(bottom = 14.dp)) {
                        TaskRow(ShelfTask(if (info.ready == true) "Read Along update" else "Read Along analysis", "$owner · $status"), showChevron = true)
                        val percent = if (job != null) job.percent else analysis?.percent?.takeIf { analysis.active || it > 0 }
                        if (percent != null) Waveform(percent / 100.0, Modifier.height(38.dp))
                    }
                }
            }
        }
        // Commit this navigation once. An edit inside Editions must not swap the sheet underneath her.
        if (panel == BookPanel.ALONG && info.conflict == null && info.places == Places.APART)
            androidx.compose.runtime.SideEffect { panel = BookPanel.EDITIONS }
        when (panel) {
            BookPanel.NONE -> Unit
            BookPanel.MARKS -> BookmarkSheet(book.bookId, null, close)
            BookPanel.RATING -> RatingSheet(book.bookId, book.title, dismiss = close)
            BookPanel.ALONG -> when {
                info.conflict != null || info.ready == true -> AlongSheet(book, info, close)
                job != null -> RemotePanel(book, info, job, download, online, actions, audioActions, close)
                else -> PageSheet("Read Along", close) {
                    when {
                        audio == null -> Label("This book has no recording.")
                        audio.proof == Proof.DIFFERENT -> Label("The recording doesn’t match this ebook.")
                        !book.downloaded && info.ebookDownload -> {
                            Label("Download the ebook to use Read Along.", modifier = Modifier.padding(bottom = 16.dp))
                            val step = book.step(online)
                            BookButton(step, { actions.onStep(book, step) })
                        }
                        !audio.here -> TaskRow(ShelfTask("Audiobook", whereAudio(audio), goToAudio))
                        analysis != null -> AnalysisPanel(analysis, audioActions.onAnalysis)
                        else -> TaskRow(ShelfTask("Editions", "Check the ebook and audiobook", editions))
                    }
                }
            }
            BookPanel.MORE -> if (removePrevious != null) {
                val remove = checkNotNull(removePrevious)
                val scope = rememberCoroutineScope()
                var busy by remember { mutableStateOf(false) }
                var failed by remember { mutableStateOf(false) }
                PageSheet("Remove previous download?", { if (!busy) close() }) {
                    Label(book.title, Type.body)
                    Label("Your place and bookmarks stay on this device. Pagehound downloads stay too. You won’t be able to download this old copy again or transfer its place to Pagehound.",
                        modifier = Modifier.padding(vertical = 12.dp))
                    if (failed) Label("Couldn’t remove this copy. Close the book and try again.")
                    SrButton("Remove previous download", {
                        failed = false
                        busy = true
                        scope.launch {
                            if (remove()) close() else { busy = false; failed = true }
                        }
                    }, enabled = !busy, primary = true)
                    SrButton("Cancel", close, enabled = !busy)
                }
            } else PageSheet("More", close) {
                for (task in listOfNotNull(info.previousPage, info.previousAudio)) {
                    TaskRow(task.copy(open = { close(); task.open?.invoke() }))
                }
                for (author in book.authors) TaskRow(ShelfTask(author, "Author") { close(); actions.onAuthor(author) })
                if (book.seriesId != null) TaskRow(ShelfTask(seriesLine(book) ?: "Series", open = { close(); actions.onSeries(book.seriesId) }))
                manage?.let { TaskRow(it) }
                if (info.canEdit) TaskRow(ShelfTask("Details", book.genres.joinToString(", ").ifEmpty { null }) { close(); actions.onDetails(book) })
                if (info.canCollect) TaskRow(ShelfTask("Collections", book.collections.joinToString(", ").ifEmpty { null }) { close(); actions.onCollections(book) })
                if (failed) Label("Couldn’t change progress. Check the current editions and try again.")
                for (choice in marks) TaskRow(ShelfTask(choice.label(pair, finishedElsewhere),
                    open = if (busy) null else ({ apply(choice) })))
                if (audio != null) TaskRow(ShelfTask("Audiobook", open = goToAudio))
                if (info.removePreviousEpub != null) TaskRow(ShelfTask("Remove previous download", "Ebook only") {
                    removePrevious = info.removePreviousEpub
                })
                if (book.removable && info.ebookSource != "Folder" && info.ebookSource != "Previous library" && actions.onRemove != null) TaskRow(ShelfTask(if (audio?.local == true) "Remove ebook" else "Remove downloads",
                    "Keep your place and the originals") { close(); actions.onRemove(book) })
            }
            BookPanel.MANAGE -> {
                val selected = reset
                val cancel = { if (!busy) { reset = null; failed = false } }
                if (selected == null) PageSheet("Manage editions", { if (!busy) close() }) {
                    sharing?.let { TaskRow(it) }
                    if (failed) Label("Couldn’t prepare the reset. Check the current editions and try again.", Type.strong)
                    for (option in resets) TaskRow(ShelfTask(option.label(pair),
                        if (pair) null else if (book.hasText) "Ebook" else "Audiobook",
                        open = if (busy) null else ({ prepareReset(option) })))
                    if (resets.isEmpty() && sharing == null) Label("No progress to reset.")
                } else PageSheet(selected.label(pair) + "?", cancel) {
                    Label(book.title, Type.book, lines = 3)
                    if (selected.page != null) Label(info.ebook?.label("Ebook") ?: "Ebook")
                    if (selected.audio != null) Label(info.recording?.label("Audiobook") ?: "Audiobook")
                    Label(when (selected.scope) {
                        ProgressScope.EBOOK -> "Your saved page will be cleared. Bookmarks stay."
                        ProgressScope.AUDIOBOOK -> "Listening will start from the beginning. Bookmarks stay."
                        ProgressScope.BOTH -> "Your saved page and listening position will be cleared. Bookmarks stay."
                    }, modifier = Modifier.padding(vertical = 16.dp))
                    // The player transaction can return before Room emits the new places.
                    val shown = resets.firstOrNull()?.shown
                    val ready = selected.current(shown) != null
                    val waiting = !ready && beforePause != null && beforePause?.shown == shown && beforePause != selected
                    if (!waiting && beforePause != null) androidx.compose.runtime.SideEffect { beforePause = null }
                    if ((!ready && !waiting) || failed)
                        Label("Couldn’t reset progress. Check the current editions and try again.", Type.strong)
                    else SrButton(if (selected.scope == ProgressScope.BOTH) "Reset both editions" else "Reset progress",
                        { apply(selected) }, enabled = ready && !busy)
                    SrButton("Cancel", cancel, Modifier.padding(top = 12.dp), enabled = !busy)
                }
            }
            BookPanel.ABOUT -> {
                BackHandler(onBack = close)
                Column(Modifier.fillMaxSize().sheet()) {
                    ScreenHeader("About the book", close)
                    PagedText(description.orEmpty(), Type.body, Modifier.padding(horizontal = Dim.margin))
                }
            }
            BookPanel.EDITIONS -> if (separation != null) PageSheet("Separate editions?", { separation = null }) {
                val shared = info.ebookSource == "Pagehound" && info.audioSource == "Pagehound"
                Label(when {
                    info.sharedPair?.personal == true -> "This separates these editions for your account."
                    shared -> "This separates these editions for everyone using Pagehound."
                    info.mixed -> "This removes the link on this device. The Pagehound edition will keep its own place."
                    else -> "This separates these folder editions on this device."
                })
                Label("Your places and bookmarks stay with each edition.", modifier = Modifier.padding(vertical = 12.dp))
                SrButton(if (shared) "Separate on Pagehound" else "Separate on this device",
                    { separation?.invoke(); close() })
            } else PageSheet("Editions", close) {
                if (book.hasText) {
                    val location = listOfNotNull(book.pageChapter?.let(::shortChapter),
                        book.textProgress.takeIf { it > 0 }?.let(::percent)).joinToString(", ")
                    EditionRow("Ebook", info.ebook, info.ebookSource,
                        if (book.downloaded) "On this device" else "Not downloaded", location)
                }
                if (audio != null) {
                    val location = listOfNotNull(audio.chapter?.let(::shortChapter),
                        audio.at?.takeIf { it >= 1 }?.let(::elapsed)).joinToString(", ")
                    EditionRow("Audiobook", info.recording, info.audioSource,
                        if (audio.onItsWay || audio.failed) downloadSummary(audio, download, online) else whereAudio(audio),
                        location, readBy(audio), goToAudio)
                }
                manage?.let { TaskRow(it) }
                if (pair && info.places != null) {
                    Section("When switching formats")
                    val shared = info.ebookSource == "Pagehound" && info.audioSource == "Pagehound"
                    Label(if (shared) "For this book on Pagehound." else "For all local books on this device.", Type.quiet)
                    if (info.onPlaces != null) for ((value, name) in followChoices) PickRow(value, info.places, name, info.onPlaces)
                    else Label(followChoices.getValue(info.places), Type.quiet)
                }
                if (info.replacements.isNotEmpty()) TaskRow(ShelfTask("Use my edition",
                    "Change the match for my account") { panel = BookPanel.MY_EDITION })
                if (info.alternatives.isNotEmpty()) TaskRow(ShelfTask("Other recordings",
                    "${info.alternatives.size} available") { panel = BookPanel.RECORDINGS })
                if (copies.isNotEmpty()) {
                    Section("Other copies")
                    for (copy in copies) {
                        val edition = ui.filterEdition(copy.bookId)
                        val source = when {
                            copy.hasText -> edition.ebook?.label("Ebook") ?: edition.ebookSource ?: "On this device"
                            else -> edition.recording?.label("Audiobook") ?: "Audiobook · " + (edition.audioSource ?: "Previous library")
                        }
                        TaskRow(ShelfTask(source, listOf(copy.title, state(copy)).joinToString(" · ")) { actions.onBook(copy) })
                    }
                }
                if (info.onSeparate != null) TaskRow(ShelfTask("Separate editions", open = { separation = info.onSeparate }))
            }
            BookPanel.RECORDINGS -> RecordingList(info.alternatives, editions)
            BookPanel.MY_EDITION -> RecordingList(info.replacements, editions, replacing = true)
            BookPanel.ANALYSIS -> if (job != null) RemotePanel(book, info, job, download, online, actions, audioActions, close) else PageSheet("Read Along analysis", close) {
                Label("This job is no longer available.", Type.quiet)
            }
        }
    }
}

/** Only materialize the visible page, even if the server has thousands of other recordings. */
@Composable
private fun RecordingList(choices: List<ShelfTask>, back: () -> Unit, replacing: Boolean = false) {
    BackHandler(onBack = back)
    val page = rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<ShelfTask?>(null) }
    val choice = selected
    val leave = { selected = null }
    val dense = LocalConfiguration.current.screenWidthDp < 500 || LocalDensity.current.fontScale > 1.15f
    BehindSheet(choice != null) {
        Column(Modifier.fillMaxSize().sheet()) {
            ScreenHeader(if (replacing) "Use my edition" else "Other recordings", back)
            if (choices.isEmpty()) Label(if (replacing) "No other matches" else "No other recordings", Type.quiet, Modifier.padding(Dim.margin))
            else PagedGrid(choices, Across.LIST, if (dense) 152.dp else 114.dp, page,
                Modifier.fillMaxSize().padding(horizontal = Dim.margin)) { task ->
                Column(Modifier.fillMaxSize().clickable(role = Role.Button, enabled = task.open != null) {
                    selected = task
                }.padding(vertical = 8.dp)) {
                    Label(task.title, Type.strong, lines = 2)
                    if (task.detail != null) Label(task.detail, Type.quiet, lines = 3)
                }
            }
        }
    }
    if (choice != null) PageSheet(if (replacing) "Change my match?" else "Use this recording?", leave) {
        val available = choices.firstOrNull { it === choice }
        Label(choice.title, Type.strong)
        choice.detail?.let { Label(it, modifier = Modifier.padding(vertical = 10.dp)) }
        if (replacing) Label("This replaces your current match. Other readers keep theirs. Each edition keeps its saved place.",
            modifier = Modifier.padding(bottom = 16.dp))
        if (available?.open != null) SrButton(if (replacing) "Use my edition" else "Continue",
            { leave(); back(); available.open.invoke() }, primary = true)
        else Label("The edition changed. Choose it again.", Type.quiet)
        if (replacing) SrButton("Cancel", leave, Modifier.padding(top = 12.dp))
    }
}

internal val followChoices = linkedMapOf(Places.ASK to "Ask me", Places.TOGETHER to "Keep together", Places.APART to "Keep separate")

private val LibraryBook.textProgress get() = if (audio == null) progress else pageProgress

private fun HostedFormat.label(name: String) = if (isPrivate) "Private ${name.lowercase()}" else "$name in $library"

@Composable
private fun EditionRow(
    name: String, edition: HostedFormat?, source: String?, availability: String, location: String,
    narration: String? = null, open: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .then(if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClick = open))
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label(edition?.label(name) ?: name, Type.strong, Modifier.weight(1f, fill = false))
                if (edition?.isPrivate == true) {
                    Spacer(Modifier.width(8.dp))
                    GlyphMark(Glyph.LOCK, 20.dp)
                }
            }
            if (!narration.isNullOrBlank()) Label(narration, Type.quiet)
            Label(listOfNotNull(source.takeIf { edition == null }, availability).joinToString(", "), Type.quiet)
            if (location.isNotBlank()) Label(location, Type.quiet)
        }
        if (open != null) GlyphMark(Glyph.FORWARD, 26.dp)
    }
}

private fun pageLocation(book: LibraryBook) = listOfNotNull(book.pageChapter?.let(::shortChapter), percent(book.textProgress)).joinToString(" · ")
private fun audioLocation(audio: Audio) = listOfNotNull(audio.chapter?.let(::shortChapter),
    audio.at?.takeIf { it >= 1 }?.let(::elapsed)).joinToString(", ").ifBlank { "Not started" }

internal fun elapsed(seconds: Double): String {
    val n = seconds.toLong().coerceAtLeast(0)
    val mins = (n / 60 % 60).toString().padStart(2, '0')
    val sec = (n % 60).toString().padStart(2, '0')
    return if (n < 3600) "$mins:$sec" else "${n/3600}:$mins:$sec"
}

private fun positions(book: LibraryBook, tied: Boolean): String {
    val page = pageLocation(book)
    val recording = book.audio ?: return page
    return if (tied) listOfNotNull(page, recording.at?.takeIf { it >= 1 }?.let(::elapsed)).joinToString(", ")
        else "Ebook · $page\nAudio · ${audioLocation(recording)}"
}

private fun diverged(book: LibraryBook, info: EditionUi) =
    info.tied != true && book.pageProgress > 0 && book.audio?.heard == true

internal fun launchAlong(
    book: LibraryBook, info: EditionUi, ui: ShelfUi,
    setup: () -> Unit = { ui.onAlongSetup?.invoke(book.bookId) }, ask: () -> Unit,
) {
    if (info.conflict == null && info.places == Places.APART && ui.onEditions != null)
        return ui.onEditions.invoke(book.bookId)
    val prepare = info.preparation
    if (prepare != null && ui.onPrepareAlong != null && info.canListen && info.conflict == null &&
        (info.ready != true || !prepare.request.proven(book) || !prepare.online && book.audio?.here != true))
        return ui.onPrepareAlong.invoke(book.bookId, prepare.request)
    if (info.conflict != null || info.ready != true || !info.canListen || info.places == null ||
        info.places == Places.APART || ui.onReadAlong == null) return setup()
    // Tapping Read Along chooses both formats for this session, even with Ask me.
    // A choice of starting place still belongs to the reader.
    if (diverged(book, info) || !info.startAtCurrent) ask()
    else ui.onReadAlong.invoke(book.bookId, AlongStart.CURRENT)
}

@Composable
internal fun AlongSheet(book: LibraryBook, info: EditionUi, dismiss: () -> Unit) {
    val ui = LocalShelfUi.current
    val play = ui.onReadAlong
    PageSheet("Read Along", dismiss) {
        if (info.conflict != null) TaskRow(info.conflict)
        else if (info.places == null || info.places == Places.APART || info.ready != true || !info.canListen || play == null) Label("Read Along is unavailable.")
        else {
            Label("Reading and listening will advance together during this session.", modifier = Modifier.padding(bottom = 16.dp))
            Label(positions(book, info.tied == true), Type.quiet, Modifier.padding(bottom = 12.dp))
            if (diverged(book, info) || !info.startAtCurrent) {
                if (!info.startAtPage && !info.startAtAudio) Label("No match at these places yet. Read or listen separately to continue.")
                if (info.startAtPage) TaskRow(ShelfTask("Start from the page", pageLocation(book)) { dismiss(); play(book.bookId, AlongStart.PAGE) })
                if (info.startAtAudio && book.audio != null) TaskRow(ShelfTask("Start from the audio", audioLocation(book.audio)) { dismiss(); play(book.bookId, AlongStart.AUDIO) })
            } else SrButton("Start", { dismiss(); play(book.bookId, AlongStart.CURRENT) }, primary = true)
        }
    }
}

@Composable
private fun RemotePanel(
    book: LibraryBook, info: EditionUi, job: RemoteAnalysisUi, download: AudioDownload?, online: Boolean,
    actions: BookActions, audioActions: AudioActions, close: () -> Unit,
) {
    // Retain the original closure. A refresh must never substitute a same-named action.
    var confirm by remember(info.sharedPair, job.actions.map { it.label to it.confirm }) { mutableStateOf<JobAction?>(null) }
    val pending = confirm
    if (pending != null) {
        PageSheet("${pending.label}?", { confirm = null }) {
            Label(book.title, Type.book, lines = 2, modifier = Modifier.padding(bottom = 16.dp))
            SrButton(pending.label, { confirm = null; pending.run() })
        }
    } else PageSheet("Read Along analysis", close) {
        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            EditionsArt(book, 106.dp)
            Column(Modifier.weight(1f).padding(start = 16.dp)) {
                Label(book.title, Type.book, lines = 2)
                Label("Pagehound", Type.body)
            }
        }
        val voice = book.audio
        Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                job.required == RequiredDownload.AUDIOBOOK && info.audioDownload && voice != null && !voice.here && !voice.local -> {
                    Label("Read Along can stream the audiobook. Download it for offline use.", Type.strong)
                    if (voice.onItsWay || voice.failed) DownloadPanel(voice, download, online, audioActions)
                    else SrButton("Get audiobook", { audioActions.onGet(voice.itemId) }, primary = true, glyph = Glyph.DOWNLOAD)
                }
                job.required == RequiredDownload.EBOOK && info.ebookDownload && book.hasText && !book.downloaded -> {
                    Label("Read Along gets the ebook automatically when you start.", Type.strong)
                    val step = book.step(online)
                    BookButton(step, { actions.onStep(book, step) })
                }
                else -> {
                    Label(listOfNotNull(job.status, job.percent?.let { "$it%" }).joinToString(" · "), Type.strong)
                    job.percent?.let { Waveform(it / 100.0, Modifier.height(54.dp)) }
                }
            }
        }
        if (job.detail != null) Label(job.detail)
        if (info.ready == true && job.status != "Ready") Label("Your current match is still available.", Type.body)
        if (job.lastChecked != null) Label(job.lastChecked, Type.quiet)
        FlowRow(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (action in job.actions) SrButton(action.label, {
                if (action.confirm) confirm = action else action.run()
            }, primary = action == job.actions.first() && !action.confirm)
        }
    }
}

@Composable
internal fun LeadBook(
    book: LibraryBook, online: Boolean, details: (() -> Unit)?, read: () -> Unit, listen: () -> Unit,
    reading: LibraryBook = book, setup: (() -> Unit)? = null, rate: (() -> Unit)? = null,
) = BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
    val pair = book.hasText && book.audio != null
    val showLocalPage = reading.bookId != book.bookId && book.audio?.latest != true
    val open = if (details == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "Book", onClick = details)
    val compact = maxWidth < 512.dp || LocalDensity.current.fontScale > 1.2f
    val width = when {
        compact && details != null && pair -> minOf(120.dp, maxWidth * .30f)
        compact -> minOf(132.dp, maxWidth * .34f)
        else -> minOf(264.dp, maxWidth * .405f)
    }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EditionsArt(book, width, open)
            Column(Modifier.weight(1f).padding(start = if (compact) 14.dp else 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.fillMaxWidth().heightIn(min = Dim.touch).then(open)) {
                    Label(book.title, if (compact) Type.book else Type.screen, lines = if (compact) 3 else 2)
                    Label(book.byline, Type.body, Modifier.padding(top = 4.dp), lines = 2)
                }
                if (!compact) {
                    if (rate != null) RatingLink(book.bookId, onOpen = rate) else PlaceSummary(if (showLocalPage) reading else book, textOnly = showLocalPage)
                    if (!pair) FormatActions(book, online, read, listen)
                }
            }
        }
        if (compact) {
            Spacer(Modifier.height(14.dp))
            if (rate != null) RatingLink(book.bookId, onOpen = rate) else PlaceSummary(if (showLocalPage) reading else book, textOnly = showLocalPage)
            if (!pair) FormatActions(book, online, read, listen)
        }
        if (pair) {
            val ui = LocalShelfUi.current
            val info = ui.edition(book.bookId)
            val audio = checkNotNull(book.audio)
            val openAlong: () -> Unit = setup ?: {
                if (ui.onAlongSetup != null) ui.onAlongSetup.invoke(book.bookId) else details?.invoke()
            }
            ModeBar(
                if (audio.latest || !book.downloaded && book.readingCopyId == null) ReadingMode.LISTEN else ReadingMode.READ,
                read, listen, { launchAlong(book, info, ui, openAlong, openAlong) },
                Modifier.padding(top = if (compact && details != null) 4.dp else 20.dp),
                ebook = book.ebookStatus(info, online),
                canListen = info.canListen && audio.step(online) != ListenStep.WAITING_FOR_WIFI,
            )
        }
    }
}

@Composable
private fun PlaceSummary(book: LibraryBook, textOnly: Boolean = false) {
    val audio = book.audio.takeUnless { textOnly }
    val now = LocalShelfUi.current.heard?.takeIf { it.itemId == audio?.itemId }
    val voice = audio != null && (audio.latest || !book.hasText || book.pageProgress == 0.0 && audio.heard)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        when {
            book.status == ReadStatus.FINISHED -> Label("Finished", Type.strong)
            book.status == ReadStatus.NOT_STARTED -> Label(seriesLine(book) ?: "Not started", Type.strong, lines = 1)
            voice -> {
                audio.chapter?.let { Label(shortChapter(it), Type.strong, lines = 1) }
                val progress = now?.progress ?: audio.progress
                BookWaveform(audio.itemId, progress, Modifier.padding(vertical = 6.dp).height(44.dp))
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    Label(percent(progress), Type.strong)
                    Label("${AudioRules.duration(audio.seconds - (now?.shown ?: audio.at ?: 0.0))} left", Type.quiet)
                }
            }
            else -> {
                book.pageChapter?.let { Label(shortChapter(it), Type.strong, lines = 1) }
                ProgressLine(book.textProgress, Modifier.fillMaxWidth().padding(vertical = 8.dp))
                Label(percent(book.textProgress), Type.quiet)
            }
        }
    }
}

internal enum class EbookStatus(val line: String?, val enabled: Boolean) {
    READY(null, true),
    MISSING("Ebook not downloaded", true),
    DOWNLOADING("Downloading ebook", false),
    WAITING("Ebook download waiting for Wi-Fi", false),
    FAILED("Ebook download failed", true),
    UNAVAILABLE("Ebook unavailable", false),
}

internal fun LibraryBook.ebookStatus(info: EditionUi, online: Boolean): EbookStatus {
    if (!downloaded && readingCopyId == null && !info.ebookDownload) return EbookStatus.UNAVAILABLE
    return when (step(online)) {
        BookStep.READ, BookStep.CONTINUE -> EbookStatus.READY
        BookStep.GET -> EbookStatus.MISSING
        BookStep.DOWNLOADING -> EbookStatus.DOWNLOADING
        BookStep.WAITING_FOR_WIFI -> EbookStatus.WAITING
        BookStep.TRY_AGAIN -> EbookStatus.FAILED
    }
}

@Composable
private fun FormatActions(book: LibraryBook, online: Boolean, read: () -> Unit, listen: () -> Unit) {
    val info = LocalShelfUi.current.filterEdition(book.bookId)
    val audio = book.audio?.takeIf { info.canListen }
    val text = book.hasText && (book.downloaded || book.readingCopyId != null || info.ebookDownload)
    val step = book.step(online)
    val lastAudio = audio != null && (!text || audio.latest || !book.downloaded && book.readingCopyId == null)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), Arrangement.spacedBy(14.dp)) {
        val button = Modifier.weight(1f).fillMaxHeight()
        if (text) when (step) {
            BookStep.READ, BookStep.CONTINUE -> SrButton("Read", read, button, primary = !lastAudio, margin = 8.dp, glyph = Glyph.BOOK)
            BookStep.GET -> SrButton("Get book", read, button, primary = !lastAudio, margin = 8.dp, glyph = Glyph.DOWNLOAD)
            BookStep.TRY_AGAIN -> SrButton("Try again", read, button, primary = !lastAudio, margin = 8.dp, glyph = Glyph.DOWNLOAD)
            else -> SrButton(if (step == BookStep.DOWNLOADING) "Downloading" else "Waiting for Wi-Fi", {}, button, enabled = false, margin = 8.dp)
        }
        if (audio != null) ListenButton(audio.step(online), listen, button, primary = lastAudio, margin = 8.dp)
    }
}

/** What a book has, in one line. Opens the page where it can be changed. */
@Composable
internal fun QuietRow(name: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Row(
    modifier.fillMaxWidth().height(Dim.touch).clickable(role = Role.Button, onClick = onClick),
    verticalAlignment = Alignment.CenterVertically,
) {
    Label(name, Type.strong)
    Label(value, Type.quiet, Modifier.weight(1f).padding(start = 14.dp, end = 8.dp), lines = 1)
    GlyphMark(Glyph.FORWARD, 26.dp)
}
