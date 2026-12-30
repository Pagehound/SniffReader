package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.AudioFolderInfo
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.pagehound.privateLibrariesEnabled
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.pagehound.ImportChoice
import codes.noli.sniffreader.data.pagehound.ProgressChoice
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.RetainedPlaces
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.noli.sniffreader.data.RunningAnalysis
import codes.noli.sniffreader.domain.Analysis
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.account.AbsSession
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AudioNote
import codes.noli.sniffreader.domain.BookFormat
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.Genres
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.PageNote
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SearchIndex
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.Shelf
import codes.noli.sniffreader.domain.Shelves
import codes.noli.sniffreader.domain.Where
import codes.noli.sniffreader.domain.step
import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.reader.ReaderViewModel
import codes.noli.sniffreader.reader.isHostedPair
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

data class MainActions(
    val onConnect: (server: String, username: String, password: String) -> Unit = { _, _, _ -> },
    val onSignInAgain: () -> Unit = {},
    /** Opens Android's folder picker. */
    val onChooseFolder: () -> Unit = {},
    val onCancelSignIn: () -> Unit = {},
    val onSync: () -> Unit = {},
    val onSave: (Settings) -> Unit = {},
    val onSignOut: () -> Unit = {},
    val onExportLogs: () -> Unit = {},
    /** False when there's no browser. */
    val onPrivacy: () -> Boolean = { true },
    val onRead: (bookId: Long) -> Unit = {},
    /** Opens the ebook, and the voice reads from it. */
    val onReadAloud: (bookId: Long) -> Unit = {},
    val onGetBook: (bookId: Long) -> Unit = {},
    val onProgress: suspend (ProgressChoice) -> Boolean = { false },
    val onRemove: (bookId: Long) -> Unit = {},
    val collections: CollectionActions = CollectionActions(),
    val details: DetailActions = DetailActions(),
    val audio: AudioActions = AudioActions(),
    val onConfirmImport: () -> Unit = {},
    val onImportChoice: (String, ImportChoice) -> Unit = { _, _ -> },
    val onPick: (Boolean, Boolean) -> Unit = { _, _ -> },
    val onStopFolder: () -> Unit = {},
    val onAlong: (Long, AlongStart, String?) -> Unit = { _, _, _ -> },
    val onReadPair: (book: Long, item: String, fromPlayer: Boolean) -> Unit = { id, _, _ -> onRead(id) },
    val onPrepareReset: suspend (ProgressChoice) -> ProgressChoice? = { it },
)

/** What the player and the Audiobookshelf account are doing. [open]: the player's page was asked for from outside, for the book with this id. */
data class AudioState(val playing: Playing? = null, val account: AbsSession? = null, val signIn: SignInState = SignInState(), /** Opens the device's own page about sleeping. Null where it leaves a player alone. */ val onPower: (() -> Unit)? = null, val free: () -> Long = { 0 }, /** Where she had listened before the audio followed the page. */ val wayBack: suspend (bookId: Long) -> AudioNote? = { null }, val open: Long? = null, val onOpened: () -> Unit = {}, val onSignInAgain: () -> Unit = {}, val onCancelSignIn: () -> Unit = {}, /** Where her page was before the voice finished the book. */ val pageBefore: suspend (bookId: Long) -> PageNote? = { null },
    val analysis: (String, Long, Boolean) -> Flow<Analysis?> = { _, _, _ -> flowOf(null) },
    val running: RunningAnalysis? = null,
    val openAnalysis: String? = null,
    val onAnalysisOpened: () -> Unit = {},
    val downloading: Flow<AudioDownload?> = flowOf(null),
    val savedAudio: suspend (String, String) -> AudioDownload? = { _, _ -> null },
    val folder: AudioFolderInfo? = null,
    val folderNote: FolderNote? = null,
    val finishedPlayer: Long? = null,
    val onFinishHandled: () -> Unit = {},
    val openAlong: Long? = null,
    val onAlongOpened: () -> Unit = {},
    val openLibrary: Boolean = false,
    val onLibraryOpened: () -> Unit = {},
)

/** Decides which screen shows. Home is always at the bottom; Back goes up one. */
@Composable
fun MainScreen(state: MainState, signIn: SignInState, version: String, refreshAvailable: Boolean, actions: MainActions, folderNote: FolderNote? = null, audio: AudioState = AudioState(), app: AppContainer? = null,
    retainedPlaces: RetainedPlaces? = app?.hosted?.retainedPlaces) {
    var tab by rememberSaveable { mutableStateOf(HomeTab.HOME) }
    val typed = key(state.hosted?.binding) { rememberTextFieldState() }
    /** "settings", "search", "series Throne of Flint", "book 12", "author Homer", "genre Fantasy": what's open above Home. */
    // Settings is safe to keep open while changing readers. Drop book, search and review routes.
    var inSettings by rememberSaveable { mutableStateOf(false) }
    var open by key(state.hosted?.binding) {
        rememberSaveable { mutableStateOf(if (inSettings) listOf("settings") else emptyList()) }
    }
    SideEffect { inSettings = open.lastOrNull() == "settings" }
    val session = state.session
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (signIn.review != null) {
        ImportReview(signIn, actions)
        return
    }
    if (signIn.again || signIn.open) {
        BackHandler { if (signIn.stage == SignInStage.IDLE) actions.onCancelSignIn() }
        SignInScreen(signIn, actions.onConnect, actions.onCancelSignIn)
        return
    }
    if (session !is Session.SignedIn) {
        LaunchedEffect(Unit) { open = emptyList(); tab = HomeTab.HOME }
        if (choosing) {
            BackHandler { choosing = false }
            FolderSetupScreen(folderNote ?: audio.folderNote, actions.onPick) { choosing = false }
        } else StartScreen(actions.onSignInAgain) { choosing = true }
        return
    }
    LaunchedEffect(Unit) { choosing = false }
    val hasBooks = session.account.hasBooks
    val ph = state.hosted
    val owner = ph?.takeIf { !it.expired && session.account.legacy && session.account.binding == it.binding && retainedPlaces != null }
    val folder = session.account.tree
    val books = state.library.books.orEmpty()
    var shelf by rememberSaveable(session.account.key, ph?.binding) { mutableStateOf(Shelf.ALL) }
    var place by rememberSaveable(session.account.key, ph?.binding) { mutableStateOf(Where.ANYWHERE) }
    if (state.library.books?.none { it.away } == true && place == Where.ELSEWHERE) SideEffect { place = Where.ANYWHERE }
    var audience by rememberSaveable(session.account.key, ph?.binding) { mutableStateOf(LibraryScope.ALL) }
    var selection by remember(ph?.login) { mutableStateOf<List<HostedFormat>?>(null) }
    var sharingSeries by remember(ph?.login) { mutableStateOf(false) }
    val source = rememberSaveable(session.account.key, ph?.binding) { mutableStateOf<String?>(null) }
    val branch = rememberSaveable(session.account.key, ph?.binding) { mutableStateOf<String?>(null) }
    val format = rememberSaveable(session.account.key, ph?.binding) { mutableStateOf(BookFormat.ALL) }
    var refining by rememberSaveable(open) { mutableStateOf(false) }
    val back = { open = open.dropLast(1) }
    val homePanel = rememberSaveable(session.account.key, ph?.binding) { mutableStateOf(HomePanel.CLOSED) }
    fun library() {
        homePanel.value = HomePanel.CLOSED
        refining = false
        open = emptyList()
        tab = HomeTab.BOOKS
    }
    LaunchedEffect(audio.openLibrary) {
        if (audio.openLibrary) {
            library()
            audio.onLibraryOpened()
        }
    }
    BackHandler(enabled = open.isNotEmpty()) {
        if (open.last() == "listen ${audio.playing?.bookId}" && audio.playing?.ended == true) actions.audio.onClose()
        back()
    }
    // From a book in a series back to that series, not one page deeper each time.
    fun go(page: String) { open = if (page in open) open.take(open.indexOf(page) + 1) else open + page }
    fun read(book: LibraryBook, step: BookStep, fromPlayer: Boolean = false) {
        when {
            step != BookStep.READ && step != BookStep.CONTINUE -> actions.onGetBook(book.bookId)
            book.readingCopyId != null -> actions.onRead(book.readingCopyId)
            book.audio != null -> actions.onReadPair(book.bookId, book.audio.itemId, fromPlayer)
            else -> actions.onRead(book.bookId)
        }
    }
    fun hear(b: LibraryBook) {
        if (b.audio?.local == true && !b.audio.here) go("audio ${b.bookId}")
        else { actions.audio.onListen(b.bookId); go("listen ${b.bookId}") }
    }
    fun toVoice(id: Long) { go("listen $id") }
    val scope = rememberCoroutineScope()
    val bridge = if (app == null) LocalShelfUi.current else rememberShelfUi(app, review = { go("review") }, openBook = { go("book $it") })
    val capable = ph != null && ph.privateLibrariesEnabled
    // One minute hand for the player's strip and the book's own card.
    val voice = audio.playing?.let { rememberVoice(it, state.settings.listening.speed) }
    val ui = bridge.copy(
        heard = voice?.takeIf { it.on },
        scope = if (capable) audience else LibraryScope.ALL,
        onScope = if (capable) ({ audience = it }) else null,
        branchLabel = branch.value?.let { bridge.sharedLibraries[it] ?: "Unavailable" },
        clearBranch = { branch.value = null },
        privateUsage = ph?.uploadOptions?.takeIf { it.enabled }?.usage(),
        onUpload = if (app != null && ph?.expired == false &&
            (!ph.uploadOptions?.destinations.isNullOrEmpty() || bridge.publicationPending))
            ({ selection = emptyList(); go("publish") }) else null,
        onShare = if (app != null && capable && !ph.expired && state.online)
            ({ items, series -> selection = items; sharingSeries = series; go("publish") }) else null,
        onConnect = actions.onSignInAgain,
        onReview = if (ph == null || bridge.pending == 0 && bridge.onReview == null) null else ({ go("review") }),
        onCheckFolder = if (folder != null || audio.folder != null) actions.onSync else null,
        onSignInAgain = if (ph != null && (ph.expired || state.library.line == SyncLine.SignInAgain)) actions.onSignInAgain else null,
        onReadAlong = { id, start -> actions.onAlong(id, start, bridge.edition(id).alongStamp) },
        onAlongSetup = { go("along $it") },
        onAudio = { go("audio $it") },
        onActivity = { go("activity") },
        onEditions = { go("editions $it") },
        onNewCollection = { actions.collections.onCreate(it, null) },
        onOpenMark = { id, markId ->
            if (app != null) scope.launch {
                val mark = app.positions.bookmarks(id).find { it.id == markId } ?: return@launch
                app.voice.silence()
                if (app.positions.go(mark)) {
                    if (mark.itemId == null) actions.onRead(id)
                    else if (app.voice.openPaused(id, mark.itemId)) toVoice(id)
                }
            }
        },
    )
    val signOut = {
        if (app == null) actions.onSignOut()
        else scope.launch {
            if (app.hosted.signOut(discard = false)) open = emptyList() else go("discard")
        }
        Unit
    }
    val fromHome = tab == HomeTab.HOME && open.firstOrNull() != "search"
    val browsingScope = if (fromHome) LibraryScope.ALL else ui.scope
    val browsingBranch = branch.value.takeUnless { fromHome }
    val scoped = remember(state.library, browsingScope, browsingBranch, ui.filterEdition, ui.sharedLibraries) {
        state.library.scoped(ui.copy(scope = browsingScope), browsingBranch)
    }
    val filtered = shelf != Shelf.ALL || format.value != BookFormat.ALL
    val titles = remember(scoped, ui.filterEdition, fromHome, source.value, place, shelf, format.value) {
        if (fromHome) scoped.titles
        else scoped.filteredTitles(ui, source.value, place, shelf, format.value)
    }
    val series = remember(titles, state.library.seriesSortNames) { SeriesRules.shelves(titles, state.library.seriesSortNames) }
    val pages = BookActions(
        onBack = back,
        onFilters = if (fromHome) null else ({ refining = true }),
        filtered = filtered,
        onBook = { open = open + "book ${it.bookId}" },
        // By name: a series she made gets another id once the server knows it.
        onSeries = { id -> series.firstOrNull { it.seriesId == id }?.let { go("series ${it.name}") } },
        onAuthor = { go("author $it") },
        onCollections = { go("collections-of ${it.bookId}") },
        onDetails = { go("details ${it.bookId}") },
        onStep = { book, step -> read(book, step) },
        onProgress = actions.onProgress,
        onPrepareReset = actions.onPrepareReset,
        onRemove = if (folder != null && ph == null) null else ({ actions.onRemove(it.bookId) }),
        onListen = ::hear,
        onAudio = { go("audio ${it.bookId}") },
    )
    // Read-along can open above the full player. Drop that route only on an acknowledged finish.
    LaunchedEffect(audio.finishedPlayer) {
        val id = audio.finishedPlayer ?: return@LaunchedEffect
        if (audio.open == null) open = open.filterNot { it == "listen $id" }
        audio.onFinishHandled()
    }
    LaunchedEffect(audio.open, state.library.books != null) {
        val id = audio.open; val all = state.library.books
        if (id == null || all == null) return@LaunchedEffect
        val book = all.firstOrNull { it.bookId == id }
        when {
            book?.audio?.local == true && !book.audio.here -> go("audio $id")
            else -> open = open.filter { !it.startsWith("listen ") } + "listen $id"
        }
        audio.onOpened()
    }
    LaunchedEffect(audio.openAlong, state.library.books != null) {
        val id = audio.openAlong ?: return@LaunchedEffect
        val all = state.library.books ?: return@LaunchedEffect
        if (all.any { it.bookId == id && it.hasText && it.audio != null }) go("along $id")
        audio.onAlongOpened()
    }
    LaunchedEffect(audio.openAnalysis, state.library.books != null) {
        val item = audio.openAnalysis ?: return@LaunchedEffect
        val all = state.library.books ?: return@LaunchedEffect
        all.firstOrNull { it.hasText && it.audio?.itemId == item }?.let { go(if (item.startsWith("ph:")) "book ${it.bookId}" else "audio ${it.bookId}") }
        audio.onAnalysisOpened()
    }
    LaunchedEffect(audio.playing?.bookId, audio.playing?.ended) {
        audio.playing?.takeIf { it.ended }?.let { toVoice(it.bookId) }
    }
    /** The page of a genre stays open when she renames it. */
    val renamed = remember { mutableStateMapOf<String, String>() }
    val top = open.lastOrNull()
    val which = top?.substringAfter(' ', "")

    val shown = if (top?.substringBefore(' ') in listOf("audio", "book", "editions", "along")) books.firstOrNull { it.bookId.toString() == which }?.let(state.library.copies::display) else null
    val waiting = shown?.audio?.takeIf { it.onItsWay || it.failed }
    val active = if (top == null || top == "activity" || waiting != null) audio.downloading.collectAsStateWithLifecycle(null).value
        ?.takeIf { it.accountKey == session.account.key } else null
    val download = when {
        waiting == null -> null
        waiting.onItsWay && active?.itemId == waiting.itemId -> active
        else -> {
            // A worker can start and be interrupted while the app is in the background. Recount on return.
            val saved = remember(session.account.key, waiting.itemId, waiting.size, waiting.failed) {
                flow { emit(audio.savedAudio(session.account.key, waiting.itemId)) }
            }
            saved.collectAsStateWithLifecycle(null).value?.takeIf { it.itemId == waiting.itemId && it.accountKey == session.account.key }
        }
    }

    val pair = shown?.takeIf { state.settings.listening.places != Places.APART && it.hasText && it.downloaded && it.audio?.here == true }
    val analysis = if (pair == null) null else {
        val reading = pair.status == ReadStatus.READING || pair.audio?.status == ReadStatus.READING
        val progress = remember(session.account.key, pair.bookId, reading) { audio.analysis(session.account.key, pair.bookId, reading) }
        progress.collectAsStateWithLifecycle(null).value?.takeIf { it.target.itemId == pair.audio?.itemId && it.target.bookId == pair.bookId && it.target.accountKey == session.account.key }
    }
    val running = audio.running?.takeIf { run ->
        val t = run.analysis.target
        t.accountKey == session.account.key && state.settings.listening.places != Places.APART &&
            books.any { it.bookId == t.bookId && it.audio?.itemId == t.itemId }
    }

    // Every page below the open one keeps its place in its list. A closed one starts afresh next time.
    val places = key(state.hosted?.binding) { rememberSaveableStateHolder() }
    // A genre without its name, which she may change while the page is open.
    val live = listOf(HOME) + open.mapIndexed { i, page -> if (page.startsWith("genre ")) "$i genre" else "$i $page" }
    var kept by rememberSaveable { mutableStateOf(live) }
    LaunchedEffect(live) { (kept - live.toSet()).forEach(places::removeState); kept = live }
    // Keep the other book's pause button reachable while it is actually playing.
    val strip = audio.playing?.takeIf {
        !it.ended && (top != "listen ${it.bookId}") &&
            (it.on || top?.startsWith("listen ") != true && (shown == null || shown.bookId == it.bookId))
    }
    @Composable fun playerStrip() {
        if (strip != null) VoiceStrip(strip, state.settings.listening.speed,
            { if (!strip.on && strip.question != null) toVoice(strip.bookId) else actions.audio.onToggle() }, actions.audio.onClose, checkNotNull(voice)) { toVoice(strip.bookId) }
    }
    AlongHost(ui, { id -> books.firstOrNull { it.bookId == id } }, top) {
    Column(Modifier.fillMaxSize()) { Box(Modifier.weight(1f)) {
    BehindSheet(refining) { places.SaveableStateProvider(live.last()) {
        val found = when (top?.substringBefore(' ')) {
            null, "activity" -> HomeScreen(state.library, state.settings, tab, shelf, place, HomeActions(
                onSync = actions.onSync,
                onSettings = { open = open + "settings" },
                onSignInAgain = actions.onSignInAgain,
                onChooseFolder = if (!hasBooks && audio.account == null) actions.audio.onChooseFolder else actions.onChooseFolder,
                onTab = { tab = it },
                onSort = { actions.onSave(state.settings.copy(bookSort = it)) },
                onShelf = { shelf = it },
                onPlace = { place = it },
                onRead = { read(it, BookStep.READ) },
                onListen = pages.onListen,
                onBook = pages.onBook,
                onSeries = { go("series ${it.name}") },
                onAuthor = { go("author ${it.name}") },
                onGenre = { go("genre ${it.name}") },
                onCollection = { go("collection ${it.id}") },
                onSearch = { typed.clearText(); open = open + "search" },
                onAudio = { go("audio $it") },
            ), state.now, folder != null, state.online, running, active, if (strip != null) ({ playerStrip() }) else null, source, branch, format,
                // Opened from the player, it goes back there.
                if (top == null) homePanel else remember { ActivityOnly { open = open.filterNot { it == "activity" } } })
            "listen" -> books.firstOrNull { it.bookId.toString() == which && it.audio != null }?.let { b ->
                val playing = audio.playing?.takeIf { it.bookId == b.bookId }
                if (playing?.ended == true) ReaderViewModel.afterBook(state.library.titleFor(b.bookId) ?: b, state.library.titles, state.online).let { after ->
                    fun leave() { actions.audio.onClose(); back() }
                    val hosted = isHostedPair(b.bookId, b.audio)
                    val previous = if (hosted) ui.edition(b.bookId).previousPage?.open else null
                    val hers by produceState<PageNote?>(null, b.bookId, hosted) {
                        value = if (hosted) null else audio.pageBefore(b.bookId)
                    }
                    FinishedScreen(b.title, after.series, after.next, after.missing, FinishedActions(
                        onNext = { after.next?.let { n -> val next = books.first { it.bookId == n.bookId }; leave(); if (n.listen != null) pages.onListen(next) else pages.onStep(next, n.step) } },
                        onLibrary = { actions.audio.onClose(); library() },
                        onRemove = if (folder == null && b.removable && ui.edition(b.bookId).ebookSource != "Previous library")
                            ({ leave(); actions.onRemove(b.bookId) }) else null,
                        ebookOnly = b.audio?.local == true,
                        onBack = if (hosted) previous?.let { restore ->
                            "Back to your page" to { leave(); restore() }
                        } else hers?.let { "Back to your page" to { leave(); actions.audio.onPageBack(b.bookId) } },
                    ), bookId = b.bookId, listened = true)
                } else ListenScreen(b, b.audio!!, playing, state.settings.listening, actions.audio, ::library, actions.audio.onVolume(0), online = state.online, folder = audio.folder,
                    onRead = { read(b, b.step(state.online), fromPlayer = true) })
            }
            "audio" -> shown?.takeIf { it.audio != null }?.let { AudiobookScreen(it, it.audio!!, state.online, actions.audio, back, state.settings.listening.places, produceState<AudioNote?>(null, it) { value = audio.wayBack(it.bookId) }.value, analysis, download, audio.folder) }
            "publish" -> if (app == null || ph == null || selection == null || ph.expired) null else key(ph.login) {
                PublicationScreen(app, ph, selection.orEmpty(), sharingSeries, ui.scope, branch.value, state.online, back) { id ->
                    back()
                    if (id != null) go("book $id")
                }
            }
            "review" -> ph?.let { s -> app?.let { PendingReview(it, s.binding, back) } }
            "places" -> owner?.let { s -> key(s.login) { RetainedReview(s, checkNotNull(retainedPlaces), back) } }
            "discard" -> app?.let { DiscardReview(it, back) { open = emptyList() } }
            "search" -> SearchScreen(typed, remember(titles, series, state.library.photos) { SearchIndex(titles, series, Shelves.authors(titles, series, state.library.photos)) }, pages)
            "author" -> Shelves.authors(titles, series).firstOrNull { it.name == which }?.let { AuthorScreen(it, pages) }
            "collection" -> scoped.filteredCollections(ui, source.value, place, shelf, format.value)
                .firstOrNull { it.id.toString() == which }?.let { c ->
                CollectionScreen(c, state.library.collections.filter { !it.shared && it.id != c.id }.map { it.name }, actions.collections, pages)
            }
            "collections-of" -> books.firstOrNull { it.bookId.toString() == which }?.let { BookCollectionsScreen(it, state.library.collections.filter { c -> (c.id < 0) == (kotlin.math.abs(it.bookId) >= PAGEHOUND_IDS) }, actions.collections, back) }
            "genre" -> {
                val genres = Shelves.genres(titles)
                val names = generateSequence(which) { renamed[it] }.take(20).toList()
                names.firstNotNullOfOrNull { n -> genres.firstOrNull { it.name == n } }?.let { g ->
                    val others = genres.map { it.name } - g.name
                    GenreScreen(g, others, actions.details.copy(onRenameGenre = { from, to, ids -> renamed[from] = Genres.tidy(to, others); actions.details.onRenameGenre(from, to, ids) }), pages)
                    // The new name has arrived: from here on this page is the page of that one.
                    if (g.name != which) LaunchedEffect(top, g.name) { open = open.dropLast(1) + "genre ${g.name}"; renamed.clear() }
                }
            }
            "details" -> books.firstOrNull { it.bookId.toString() == which }?.let { book ->
                val otherTitles = state.library.titles.filterNot { it.bookId == (state.library.copies.parent[book.bookId] ?: book.bookId) }
                val allSeries = remember(otherTitles, book, state.library.seriesSortNames) {
                    SeriesRules.shelves(otherTitles + book, state.library.seriesSortNames)
                }
                val info = ui.filterEdition(book.bookId)
                val audience = (if (book.hasText) info.ebook else info.recording)?.revision
                // A move invalidates both an open editor and taps still waiting for the database.
                key(book.bookId, audience) {
                    val edits = audience?.let { actions.details.forAudience?.invoke(it) } ?: actions.details
                    DetailsScreen(book, books, allSeries, edits, back)
                }
            }
            "settings", "audiobooks" -> SettingsScreen(SettingsInfo(ph?.server.orEmpty(), ph?.username.orEmpty(), version, lastSync(state, folder != null && ph == null), refreshAvailable, ui.pending > 0, folder?.name, state.library.unreadable,
                audioOnly = !hasBooks, audioFolder = audio.folder, audioNote = audio.folderNote,
                onPower = audio.onPower, audioSize = { books.sumOf { it.audio?.takeUnless { track -> track.local }?.size ?: 0L } },
                freeSpace = audio.free),
                state.settings, actions.onSave, onBack = back, onSignOut = signOut, onExportLogs = actions.onExportLogs, onChooseFolder = actions.onChooseFolder,
                onPrivacy = actions.onPrivacy, audioActions = actions.audio, onConnect = actions.onSignInAgain,
                onSync = actions.onSync, onStopFolder = actions.onStopFolder,
                onReviewPlaces = if (owner != null) ({ go("places") }) else null)
            "book", "editions", "along" -> shown?.let { BookScreen(it, state.online, pages, together = ui.edition(it.bookId).tied == true, analysis = analysis, download = download, showEditions = top.startsWith("editions "),
                audioActions = actions.audio, showAlong = top.startsWith("along "),
                copies = books.filter { copy -> scoped.copies.parent[copy.bookId] == it.bookId }) }
            "series" -> series.firstOrNull { it.name.equals(which, ignoreCase = true) }?.let { shelf ->
                val shareable = if (ui.onShare == null) emptyList() else remember(state.library, ui.filterEdition, shelf.name) {
                    state.library.shareableSeries(shelf.name, ui)
                }
                SeriesScreen(shelf, state.online, pages, shareable)
            }
            else -> null
        }
        if (found == null && state.library.books != null) {
            val stillHere = filtered && scoped.titles.any { book -> when (top?.substringBefore(' ')) {
                "genre" -> which in book.genres
                "series" -> book.seriesName.equals(which, ignoreCase = true)
                "author" -> which in book.authors
                else -> false
            } }
            if (stillHere) Column {
                ScreenHeader(which.orEmpty(), back) { pages.Filters() }
                Label("No matches", modifier = Modifier.padding(Dim.margin))
            } else LaunchedEffect(open) { back() } // It's gone from the server.
        }
    } }
    if (refining) LibraryFilters(state.library, format, shelf, { shelf = it }) { refining = false }
    }
        if (top != null && top != "activity") playerStrip()
    }
    }
}

private const val HOME = "home"

/** Home with its Activity sheet open. Closing the sheet leaves that page. */
private class ActivityOnly(private val close: () -> Unit) : MutableState<HomePanel> {
    override var value get() = HomePanel.ACTIVITY
        set(panel) { if (panel != HomePanel.ACTIVITY) close() }
    override fun component1() = value
    override fun component2(): (HomePanel) -> Unit = { value = it }
}

private fun time(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))

private fun lastSync(state: MainState, folder: Boolean): String {
    val at = state.library.lastSuccessAt ?: return if (folder) "Not checked yet" else "Not synced yet"
    return (if (folder) "Last checked " else "Last synced ") + time(at) + if (state.library.lastResult == "OK") "" else ". The latest try didn't work."
}
