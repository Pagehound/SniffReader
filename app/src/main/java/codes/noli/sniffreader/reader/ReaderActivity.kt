package codes.noli.sniffreader.reader

import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.listen.VoiceTrouble
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.commitNow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import codes.noli.sniffreader.R
import codes.noli.sniffreader.SniffReaderApp
import codes.noli.sniffreader.eink.pageStep
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.TextSettings
import codes.noli.sniffreader.MainActivity
import codes.noli.sniffreader.domain.Following
import codes.noli.sniffreader.domain.shortChapter
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.ui.ContentsRow
import codes.noli.sniffreader.ui.ContentsScreen
import codes.noli.sniffreader.ui.BehindSheet
import codes.noli.sniffreader.ui.BookmarkSheet
import codes.noli.sniffreader.ui.FinishedActions
import codes.noli.sniffreader.ui.FinishedScreen
import codes.noli.sniffreader.ui.Dim
import codes.noli.sniffreader.ui.Label
import codes.noli.sniffreader.ui.ListeningQuestion
import codes.noli.sniffreader.ui.LocalPageKeys
import codes.noli.sniffreader.ui.LocalPageTurned
import codes.noli.sniffreader.ui.LocalShelfUi
import codes.noli.sniffreader.ui.AlongHost
import codes.noli.sniffreader.ui.MarkCapture
import codes.noli.sniffreader.ui.PageLine
import codes.noli.sniffreader.ui.PlaceQuestion
import codes.noli.sniffreader.ui.ReaderBottomBar
import codes.noli.sniffreader.ui.ReaderFooter
import codes.noli.sniffreader.ui.ReaderGuide
import codes.noli.sniffreader.ui.ReaderMenuActions
import codes.noli.sniffreader.ui.AlongSheet
import codes.noli.sniffreader.ui.ReadingMode
import codes.noli.sniffreader.ui.launchAlong
import codes.noli.sniffreader.ui.ReaderProblem
import codes.noli.sniffreader.ui.ReaderStrip
import codes.noli.sniffreader.ui.ReaderTopBar
import codes.noli.sniffreader.ui.VoiceControls
import codes.noli.sniffreader.ui.VoiceLineActions
import codes.noli.sniffreader.ui.VoiceLines
import codes.noli.sniffreader.ui.VoicePanel
import codes.noli.sniffreader.ui.VoiceStrip
import codes.noli.sniffreader.ui.ReadingPlace
import codes.noli.sniffreader.ui.SrTheme
import codes.noli.sniffreader.ui.TextPanel
import codes.noli.sniffreader.ui.sheet
import codes.noli.sniffreader.ui.rememberShelfUi
import codes.noli.sniffreader.ui.Type
import codes.noli.sniffreader.ui.FOOTER
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator

/** Keep the whole menu in place under the sheet. Its buttons must leave the focus order together. */
@Composable
internal fun ReaderMenu(
    title: String, bookId: Long, actions: ReaderMenuActions, overlay: Overlay, show: (Overlay) -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    var capture by remember(bookId) { mutableStateOf<MarkCapture?>(null) }
    val marks = overlay == Overlay.MARKS
    Box(Modifier.fillMaxSize()) {
        BehindSheet(marks) {
            Column(Modifier.fillMaxSize()) {
                ReaderTopBar(title, actions, bookId) {
                    capture = it
                    show(Overlay.MARKS)
                }
                body()
            }
        }
        if (marks) BookmarkSheet(bookId, capture) {
            capture = null
            show(Overlay.MENU)
        }
    }
}

/** One open book: Readium's page view at the bottom, a clear view that takes her taps, and our own menus on top. */
@OptIn(ExperimentalReadiumApi::class)
class ReaderActivity : FragmentActivity(), PageView {
    private val vm: ReaderViewModel by viewModels()
    private lateinit var pages: FragmentContainerView
    private var navigator: EpubNavigatorFragment? = null
    private var attaching: Job? = null
    private var exiting: Job? = null
    internal var reading by mutableStateOf<Reading?>(null)
        private set
    private val started = MutableStateFlow(false)
    private val pageKeys = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val deadViews = ArrayList<WebView>()

    private var openedAt = 0L
    private var turnedAt = 0L // Of a turn whose page hasn't moved yet, for the log.
    private var turning = false // She turned a page, and the screen hasn't been told yet.
    private var newChapter = false // That page starts another chapter.

    override fun onCreate(savedInstanceState: Bundle?) {
        openedAt = SystemClock.uptimeMillis()
        // The original intent survives process death. A read-along choice does not.
        if (savedInstanceState != null) {
            intent.removeExtra(ReaderViewModel.ALONG)
            intent.removeExtra(ReaderViewModel.FROM_PLAYER)
            intent.removeExtra(ReaderViewModel.RECORDING)
        }
        // After Android stopped the app there's an old page view to restore, without a book. A stand-in takes its place.
        supportFragmentManager.fragmentFactory = EpubNavigatorFragment.createDummyFactory()
        super.onCreate(savedInstanceState)
        supportFragmentManager.findFragmentByTag(PAGES)?.let { old -> supportFragmentManager.commitNow { remove(old) } }
        guardRenderer()
        setContentView(views())
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        // A rebuilt page has no snapshot from the old ribbon tap.
        if (vm.overlay.value == Overlay.MARKS) vm.overlay.value = Overlay.MENU
        if (vm.session.value != null) vm.reopen() // This screen was rebuilt around an open book.
        lifecycleScope.launch { vm.session.collectLatest { if (it != null) read(it) } }
        lifecycleScope.launch { vm.gone.first { it }; finish() }
        // The strip of the voice takes the footer's place, and 12 dp of the page's own margin. Without a footer the page is laid out again, and her words stay.
        lifecycleScope.launch { combine(vm.settings.filterNotNull(), vm.playing, vm.together) { s, p, both -> s.showFooter || p != null && !p.ended && both }.distinctUntilChanged().collectLatest { room -> if (hasRoomForFooter() != room) reading?.relayout { makeRoomForFooter(room) } ?: makeRoomForFooter(room) } }
        lifecycleScope.launch { vm.settings.filterNotNull().map { it.text }.distinctUntilChanged().collectLatest(::show) }
    }

    override fun onResume() {
        super.onResume()
        (application as SniffReaderApp).container.foregroundUse.signal()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        (application as SniffReaderApp).container.foregroundUse.signal()
    }

    override fun onStart() {
        super.onStart()
        started.value = true; vm.onScreen(true)
        if (vm.session.value?.open?.isRetired == true) vm.reopen()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) vm.endAlong()
        vm.voice.leaving()
        started.value = false; vm.onScreen(false)
        vm.stop()
    }

    /** Her text settings, on the open page. Her place on it stays. */
    private suspend fun show(text: TextSettings) {
        val n = navigator ?: return // It starts with them.
        reading?.relayout { n.submitPreferences(text.preferences()) } ?: n.submitPreferences(text.preferences())
        vm.eink.changed()
    }

    /** Until the next session, which comes when the page view or the open book has to be replaced. */
    private suspend fun read(session: Session): Unit = coroutineScope {
        navigator = null
        val r = Reading(session.file, session.open, this@ReaderActivity, this, started)
        reading = r
        vm.mayAsk = true
        keepPagesOffline() // Before the first page view. The first time it takes a while, so not before the title is there.
        r.start()
        launch { vm.voice.run(r) }
        launch { r.stage.collect { if (it == Reading.Stage.READING) logOpened(); if (it == Reading.Stage.FINISHED && r.completedHere) vm.readToTheEnd(); if (it == Reading.Stage.READING || it == Reading.Stage.FINISHED) vm.eink.changed() } }
        try { awaitCancellation() } finally { attaching?.cancel(); navigator = null }
    }

    // ---- the page view ----

    override fun go(locator: Locator) {
        val n = navigator
        if (n != null) { n.go(locator, animated = false); return }
        attaching?.cancel()
        // With the screen off, Android refuses new fragments.
        attaching = lifecycleScope.launch { lifecycle.withStarted { attach(locator) } }
    }

    private fun attach(locator: Locator) {
        val session = vm.session.value ?: return
        supportFragmentManager.fragmentFactory = EpubNavigatorFactory(session.file.publication).createFragmentFactory(
            initialLocator = locator,
            initialPreferences = (vm.settings.value ?: Settings()).text.preferences(),
            listener = object : EpubNavigatorFragment.Listener { override fun onExternalLinkActivated(url: org.readium.r2.shared.util.AbsoluteUrl) {} },
            paginationListener = object : EpubNavigatorFragment.PaginationListener {
                override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) {
                    val chapter = session.file.chapterOf(locator.href) ?: return
                    // At the very end of a chapter Readium counts one page too many.
                    if (session === vm.session.value) reported(PageReport(chapter, pageIndex.coerceAtMost(totalPages - 1).coerceAtLeast(0), totalPages.coerceAtLeast(1), locator))
                }
            },
            configuration = pageFonts(),
        )
        supportFragmentManager.commitNow { replace(pages.id, EpubNavigatorFragment::class.java, Bundle(), PAGES) }
        deadViews.forEach { runCatching { it.destroy() } }
        deadViews.clear()
        navigator = supportFragmentManager.findFragmentByTag(PAGES) as EpubNavigatorFragment
    }

    override fun turn(by: Int) { navigator?.let { if (by > 0) it.goForward(animated = false) else it.goBackward(animated = false) } }

    override suspend fun script(js: String): String? = navigator?.evaluateJavascript(js)

    private fun reported(r: PageReport) {
        val before = reading?.page?.value
        reading?.report(r)
        newChapter = newChapter || before != null && before.chapter != r.chapter
        pageMoved()
    }

    /** The new page is being drawn. Usually the first sign of that is the scroll, 100 ms before Readium's report. */
    private fun pageMoved() {
        if (newChapter) vm.eink.changed() else if (turning) vm.eink.turned(vm.settings.value?.refreshEvery ?: 1)
        turning = false; newChapter = false
    }

    private fun guardRenderer() = supportFragmentManager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            fun walk(view: View) {
                if (view is WebView && view.webViewClient !is RenderGuard) view.webViewClient = RenderGuard(view.webViewClient, vm::picture, ::rendererGone)
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(v)
        }
    }, true)

    private fun rendererGone(view: WebView) {
        val first = deadViews.isEmpty() // Every page view shares one process, so they all go at once.
        deadViews += view
        SrLog.w("reader", "the page renderer is gone; starting over with a new one")
        if (first) vm.reopen()
    }

    // ---- her ----

    /** Nothing covers the page. */
    private fun onPage() = vm.session.value != null && vm.overlay.value == Overlay.NONE && reading?.stage?.value == Reading.Stage.READING

    private fun turn(by: Int, at: Long) {
        if (vm.session.value == null) return // Only the title shows. That also keeps the guide for when it's really there.
        when (vm.overlay.value) {
            Overlay.NONE -> {
                turnedAt = at
                turning = true
                newChapter = reading?.page?.value?.let { if (by > 0) it.page >= it.pages - 1 else it.page == 0 } == true
                if (reading?.turn(by) == true) { vm.moved(); vm.mayAsk = false; vm.voice.sheTurned() } else { turning = false; newChapter = false; turnedAt = 0; if (vm.session.value?.open?.isRetired == true) vm.reopen() }
            }
            Overlay.CONTENTS, Overlay.MARKS -> pageKeys.tryEmit(by)
            else -> close()
        }
    }

    /** The clear waits for the new page, instead of cleaning the old one first. */
    private fun jump(to: Locator?) { if (to != null && reading?.jump(to) == true) { vm.moved(); vm.voice.sheJumped(); vm.overlay.value = Overlay.NONE; newChapter = true } }

    // The next book in a series can open without a result launcher.
    private fun library() {
        vm.endAlong()
        startActivity(MainActivity.library(this))
        finish()
    }

    /** The voice has a page of its own, with the library behind it. */
    private fun player(id: Long = vm.bookId) {
        vm.endAlong()
        startActivity(MainActivity.listen(this, id))
        finish()
    }
    private fun listen(id: Long) { vm.endAlong(); vm.listen(id); player(id) }
    private fun checkFolder() {
        val itemId = vm.audio.value?.itemId ?: return
        vm.voiceActions.onClose()
        startActivity(MainActivity.audiobook(this, itemId))
        finish()
    }
    private fun listen() {
        close()
        val a = vm.audio.value
        if (a?.local == true && !a.here) checkFolder()
        else if (vm.playing.value?.on == true) player()
        else listen(vm.bookId)
    }

    /** Back to the page. */
    private fun close() {
        if (vm.overlay.value == Overlay.GUIDE) vm.change { it.copy(guideSeen = true) }
        vm.overlay.value = Overlay.NONE
        vm.eink.changed(drawn = 120)
    }

    /** The side buttons turn pages. Both edges are taken, so no volume bar appears. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val by = event.pageStep(reader = true, ::onUserInteraction) ?: return super.dispatchKeyEvent(event)
        if (by == 0) return true
        val s = vm.settings.value; val on = if (s?.pageKeysReversed == true) -by else by
        // A paged bookmark or rating sheet owns the keys until it closes.
        if (pageKeys.subscriptionCount.value > 0) { pageKeys.tryEmit(on); return true }
        // While the voice reads, they can skip instead. That's in its settings.
        if (s != null && s.listening.buttonsSkip && vm.together.value && vm.playing.value?.on == true && vm.overlay.value in listOf(Overlay.NONE, Overlay.VOICE)) vm.voiceActions.onSkip(on * s.listening.skip)
        else turn(on, event.eventTime)
        return true
    }

    // ---- views ----

    private fun views(): View = FrameLayout(this).apply {
        setBackgroundColor(android.graphics.Color.WHITE)
        pages = FragmentContainerView(context).apply { id = R.id.pages }
        addView(pages)
        addView(InputLayer(context).apply { onTurn = { by, at -> if (onPage()) turn(by, at) }; onMenu = { if (onPage()) vm.overlay.value = Overlay.MENU } })
        addView(ComposeView(context).apply { setContent { SrOverlay() } })
        viewTreeObserver.addOnScrollChangedListener {
            if (turnedAt > 0) SrLog.perf("turn.scroll ms=${SystemClock.uptimeMillis() - turnedAt}")
            turnedAt = 0
            pageMoved()
        }
    }

    private fun hasRoomForFooter() = (pages.layoutParams as FrameLayout.LayoutParams).bottomMargin > 0

    private fun makeRoomForFooter(shown: Boolean) {
        pages.layoutParams = (pages.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = if (shown) (FOOTER.value * resources.displayMetrics.density).toInt() else 0 }
    }

    private fun logOpened() {
        if (openedAt > 0) SrLog.perf("open.firstPage ms=${SystemClock.uptimeMillis() - openedAt}")
        openedAt = 0
    }

    @Composable
    private fun SrOverlay() = SrTheme(paper = false) {
        val shelf = rememberShelfUi((application as SniffReaderApp).container,
            page = { id -> if (id == vm.bookId) reading?.visible() else null })
        val reader = shelf.copy(onReadAlong = { id, start ->
            if (id == vm.bookId) reading?.let { r ->
                close()
                vm.readAlong(start, shelf.edition(id), r)
            }
        }, onOpenMark = { id, mark ->
            if (id == vm.bookId && shelf.bookmarks(id).any { it.id == mark && it.available }) lifecycleScope.launch {
                if (!vm.openMark(mark) { player() }) vm.notice = "This bookmark is unavailable."
                close()
            }
        })
        val currentBook by vm.book.collectAsState()
        val currentOverlay by vm.overlay.collectAsState()
        CompositionLocalProvider(LocalPageKeys provides pageKeys, LocalPageTurned provides { vm.eink.turned(vm.settings.value?.refreshEvery ?: 1) }) {
            AlongHost(reader, { currentBook?.takeIf { b -> b.bookId == it } }, currentOverlay) {
                val title by vm.title.collectAsState()
                val broken by vm.broken.collectAsState()
                val r = reading
                val session = vm.session.collectAsState().value
                when {
                    broken != null -> ReaderProblem(title, broken, { vm.downloadAgain(); finish() }, ::library)
                    r == null || session == null -> Opening(title)
                    else -> OverPage(title, r, session)
                }
            }
        }
    }

    @Composable
    private fun OverPage(title: String, r: Reading, session: Session) {
        val stage by r.stage.collectAsState()
        val page by r.page.collectAsState()
        val overlay by vm.overlay.collectAsState()
        val question by session.open.question.collectAsState()
        val settings = vm.settings.collectAsState().value ?: return
        val file = session.file
        val entry by r.entry.collectAsState()
        val book = vm.book.collectAsState().value
        val audio = book?.audio
        val place = page?.let { ReadingPlace(entry?.let { e -> file.contents.getOrNull(e)?.title } ?: title, r.progress(it)) }
        val playing by vm.playing.collectAsState()
        val together by vm.together.collectAsState()
        val line by vm.voice.line.collectAsState()
        val following by vm.voice.following.collectAsState()
        val named by vm.voice.chapter.collectAsState()
        val folderProblem = together && playing?.trouble == VoiceTrouble.FOLDER
        val voice = playing?.takeIf { together && !it.ended && !folderProblem }
        val shelf = LocalShelfUi.current
        val edition = shelf.edition(vm.bookId)
        LaunchedEffect(overlay) {
            if (overlay == Overlay.MENU && audio != null && session.open.awaiting() != null) session.open.stop()
        }
        LaunchedEffect(r, stage, overlay == Overlay.GUIDE, edition.ready, edition.places, edition.canListen,
            edition.conflict != null, audio?.itemId, audio?.proof, playing?.itemId, playing?.at, together) {
            if (stage == Reading.Stage.READING) vm.checkAlong(edition, r)
        }
        val voiceChapter = if (following == Following.WITH) place?.chapter ?: named else named
        // The device goes to sleep after 5 minutes without a touch. Not while it reads this page to her.
        LaunchedEffect(voice?.on) { if (voice?.on == true) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        // A completion from this player, never a finished status arriving in a sync.
        val ended = playing?.takeIf { it.ended && together && settings.listening.finishes }
        if (ended != null) { Finished(title, ended); return }
        BackHandler(enabled = overlay != Overlay.NONE && overlay != Overlay.GUIDE && overlay != Overlay.MARKS) { close() }
        when (stage) {
            Reading.Stage.LOST -> { ReaderProblem(title, null, {}, ::library); return }
            Reading.Stage.FINISHED -> { Finished(title); return }
            // The page view may be showing the wrong page for a moment. She doesn't need to see that.
            Reading.Stage.LANDING -> if (overlay != Overlay.GUIDE) { Opening(title); return }
            Reading.Stage.READING -> {}
        }
        Box(Modifier.fillMaxSize()) {
            if (overlay != Overlay.MENU && overlay != Overlay.MARKS && overlay != Overlay.ALONG) {
                if (voice != null) {
                    val at = remember(page, voice.on, voice.itemId, voice.at.takeUnless { voice.on }) { if (voice.on) vm.liveSecond() else voice.at }
                    ReaderStrip(voice.copy(at = at), settings.listening.speed, vm.voiceActions.onToggle,
                        { vm.overlay.value = Overlay.VOICE }, Modifier.align(Alignment.BottomCenter), voiceChapter, onPlayer = { player() }, pageKey = at)
                }
                else if (settings.showFooter) ReaderFooter(place, Modifier.align(Alignment.BottomCenter))
            }
            when (overlay) {
                Overlay.NONE -> Column(Modifier.align(Alignment.BottomCenter).padding(bottom = if (voice != null) Dim.touch else if (settings.showFooter) FOOTER else 0.dp)) {
                    // One at a time: what another device says comes first.
                    val q = question?.takeIf { vm.asksPage }; val there = voice?.question?.takeIf { !voice.on && !vm.answered } // One question each time, unless she wants to listen.
                    if (q != null) PlaceQuestion(q.percentage, { vm.answer(true) }, { vm.answer(false); vm.eink.changed(drawn = 120) })
                    else if (there != null) ListeningQuestion(there, { vm.voiceActions.onAnswer(there, true) }, { vm.voiceActions.onAnswer(there, false) })
                    else if (folderProblem) VoiceLines(VoiceLine.NotFound(null, folder = true), place?.chapter, false,
                        VoiceLineActions(onFolder = ::checkFolder, onCancel = { vm.voice.cancel(); vm.voiceActions.onClose() }))
                    else if (vm.notice != null) PageLine(vm.notice.orEmpty(), "Dismiss" to { vm.notice = null })
                    else if (voice != null && following == Following.AWAY && line == VoiceLine.None) key(page) { Away() }
                    else VoiceLines(line, place?.chapter, false, VoiceLineActions(vm::answerVoice, vm.voice::back, vm.voice::comeBack, vm::listenHere, vm.voice::listenThere, vm.voice::cancel, ::checkFolder))
                }
                Overlay.VOICE -> Column {
                    TapToClose(Modifier.weight(1f))
                    if (voice == null) SideEffect(::close) else VoiceControls(voice, settings.listening, vm.voiceActions, onContents = { vm.overlay.value = Overlay.CONTENTS }, onPanel = { vm.overlay.value = Overlay.VOICE_PANEL }, chapter = voiceChapter)
                }
                Overlay.VOICE_PANEL -> Column {
                    TapToClose(Modifier.weight(1f))
                    if (voice == null) SideEffect(::close) else VoicePanel(settings.listening.speed, vm.voiceActions.onVolume(0), voice.stopAfter, voice.chapters.isNotEmpty(), vm.voiceActions, ::close)
                }
                Overlay.GUIDE -> ReaderGuide(::close)
                Overlay.ALONG -> if (book != null) {
                    val shown = session.open.listeningPage?.let {
                        book.copy(locator = it.locatorJson, pageProgress = it.totalProgression)
                    } ?: book
                    AlongSheet(shown, edition, ::close)
                } else SideEffect(::close)
                Overlay.MENU, Overlay.MARKS -> {
                    if (overlay == Overlay.MARKS) DisposableEffect(pages) {
                        val previous = pages.importantForAccessibility
                        pages.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        onDispose { pages.importantForAccessibility = previous }
                    }
                    val actions = ReaderMenuActions(::library, { vm.overlay.value = Overlay.TEXT }, { vm.overlay.value = Overlay.CONTENTS; vm.eink.changed(drawn = 120) },
                        { by -> page?.let { p -> jump(file.beside(entry, p.chapter, by)) } }, ::listen,
                        onRead = {
                            vm.endAlong()
                            audio?.let { vm.pause(it.itemId) }
                            close()
                        },
                        onAlong = {
                            if (together) close()
                            else if (book != null) launchAlong(book, edition, shelf, setup = {
                                startActivity(MainActivity.alongSetup(this@ReaderActivity, vm.bookId))
                                finish()
                            }) { vm.overlay.value = Overlay.ALONG }
                        })
                    ReaderMenu(title, vm.bookId, actions, overlay, { vm.overlay.value = it }) {
                        val other = vm.player.collectAsState().value?.takeIf { it.bookId != vm.bookId && it.on && !it.ended }
                        if (other != null) VoiceStrip(other, settings.listening.speed,
                            { vm.pause(other.itemId) }) { player(other.bookId) }
                        TapToClose(Modifier.weight(1f))
                        ReaderBottomBar(place, page?.let { file.beside(entry, it.chapter, -1) } != null, page?.let { file.beside(entry, it.chapter, 1) } != null, actions,
                            if (audio == null) null else if (together) ReadingMode.ALONG else ReadingMode.READ,
                            canListen = edition.canListen)
                    }
                }
                Overlay.TEXT -> Column {
                    TapToClose(Modifier.weight(1f))
                    TextPanel(settings.text, { change -> vm.change { it.copy(text = change(it.text)) } }, ::close)
                }
                Overlay.CONTENTS -> ContentsScreen(file.contents.mapIndexed { i, e -> ContentsRow(e.title, e.depth, i == entry) },
                    { jump(file.contents[it].locator) }, ::close, bookId = vm.bookId)
            }
        }
    }

    @Composable
    private fun Away() {
        val here by produceState(false) { value = vm.canListenHere() }
        val back by produceState(vm.voice.canReturn()) {
            while (true) { value = vm.voice.canReturn(); delay(700) }
        }
        when {
            here && back -> VoiceLines(VoiceLine.None, null, true, VoiceLineActions(onComeBack = vm.voice::comeBack, onListenHere = vm::listenHere))
            back -> PageLine("The voice is on another page.", "Go back to it" to vm.voice::comeBack)
            here -> PageLine("The voice is on another page.", "Listen from here" to vm::listenHere)
        }
    }

    @Composable
    private fun TapToClose(modifier: Modifier) = Spacer(modifier.fillMaxWidth().clickable(onClickLabel = "Back to the page", onClick = ::close))

    @Composable
    private fun Opening(title: String) = Column(Modifier.fillMaxSize().sheet().padding(horizontal = 56.dp), Arrangement.Center) {
        Label(title, Type.screen, lines = 3)
    }

    @Composable
    private fun Finished(title: String, ended: Playing? = null) {
        // MainScreen also presents a finished player. Consume only the one acknowledged here.
        fun leave(exit: () -> Unit) {
            if (isFinishing || exiting?.isActive == true) return
            exiting = lifecycleScope.launch {
                if (ended != null) {
                    if (!vm.dismissFinished(ended)) return@launch
                    setResult(RESULT_OK, Intent().putExtra(FINISHED_PLAYER, ended.bookId))
                }
                if (!isFinishing) exit()
            }
        }
        val heard = ended != null
        BackHandler(enabled = heard) { leave(::finish) }
        val after = vm.after.collectAsState().value ?: return Opening(title)
        val folder by vm.folder.collectAsState()
        val recording by vm.audio.collectAsState()
        val hosted = isHostedPair(vm.bookId, recording)
        val previous = if (heard && hosted) LocalShelfUi.current.edition(vm.bookId).restoreOpenPage else null
        val back by produceState<String?>(null, heard, hosted) {
            value = if (heard && !hosted) vm.wayBack() else null
        }
        val direct = heard || reading?.completedHere == true
        FinishedScreen(title, after.series, after.next, after.missing, FinishedActions(
            onNext = { after.next?.let {
                when {
                    it.listen != null -> leave { listen(it.bookId) }
                    ReaderViewModel.canRead(it.step) -> leave { finish(); start(this, it.bookId) }
                    else -> vm.getBook(it.bookId)
                }
            } },
            onLibrary = { leave(::library) },
            ebookOnly = recording?.local == true,
            onRemove = if (folder || LocalShelfUi.current.edition(vm.bookId).ebookSource == "Previous library") null
                else ({ leave { vm.removeFromDevice(); finish() } }),
            onBack = if (hosted) previous?.let { restore ->
                "Back to your page" to { vm.restoreFinished(restore) }
            } else back?.let { b -> (if (b.isEmpty()) "Back to your page" else "Back to ${shortChapter(b)}") to { vm.goBack() } },
        ), bookId = vm.bookId.takeIf { direct }, listened = heard)
    }

    companion object {
        private const val PAGES = "pages"
        internal const val FINISHED_PLAYER = "finishedPlayer"

        internal fun intent(context: Context, bookId: Long, listen: Boolean = false) =
            Intent(context, ReaderActivity::class.java).putExtra(ReaderViewModel.BOOK, bookId)
                .putExtra(ReaderViewModel.LISTEN, listen).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)

        fun start(context: Context, bookId: Long, listen: Boolean = false) =
            context.startActivity(intent(context, bookId, listen))
    }
}
