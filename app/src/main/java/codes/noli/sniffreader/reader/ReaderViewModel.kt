package codes.noli.sniffreader.reader

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import codes.noli.sniffreader.SniffReaderApp
import codes.noli.sniffreader.data.Followed
import codes.noli.sniffreader.data.OpenBook
import codes.noli.sniffreader.data.OpenFile
import codes.noli.sniffreader.data.Passage
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundChange
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import codes.noli.sniffreader.data.pagehound.bool
import codes.noli.sniffreader.data.quietly
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.step
import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.ui.AlongStart
import codes.noli.sniffreader.ui.AudioActions
import codes.noli.sniffreader.ui.EditionUi
import codes.noli.sniffreader.ui.NextBook
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import java.io.InputStream

/** What covers the page. */
enum class Overlay { NONE, GUIDE, MENU, MARKS, ALONG, TEXT, CONTENTS, VOICE, VOICE_PANEL }

internal fun isHostedPair(bookId: Long, audio: Audio?) = bookId >= PAGEHOUND_IDS && audio?.itemId?.startsWith("ph:") == true

/** Only a pair owned by Pagehound uses the account's finish choice, including an offline edit.
 * Folder and mixed pairs keep the device setting even when the reader is signed in. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun readerSettings(
    bookId: Long, device: Flow<Settings>, audio: Flow<Audio?>, account: Flow<PagehoundSession?>,
    pending: (String) -> Flow<List<PagehoundChange>>,
): Flow<Settings> {
    if (bookId < PAGEHOUND_IDS) return device
    val finishes = audio.map { isHostedPair(bookId, it) }.distinctUntilChanged().flatMapLatest { hosted ->
        if (!hosted) flowOf(null) else account.flatMapLatest { session ->
            if (session == null) flowOf(false) else pending(session.binding).map { changes ->
                changes.lastOrNull { it.kind == "finishPreference" }?.body?.bool("markRead") ?: session.markRead
            }
        }
    }
    return combine(device, finishes.distinctUntilChanged()) { settings, finish ->
        if (finish == null) settings else settings.copy(listening = settings.listening.copy(finishes = finish))
    }
}

/** The Finished screen's second half. */
data class AfterBook(val series: String?, val next: NextBook?, val missing: String?)

/** FILE: a downloaded one, which can be downloaded again. FOLDER: a file in her folder. */
enum class Trouble { FILE, FOLDER, SPACE }

/** A new one means: start over with the page view, from [open]'s target. */
class Session(val file: BookFile, val open: OpenBook)

/** The book file stays the same; the open book is replaced when the page view died or another screen had it. */
class Sessions(private val open: suspend () -> OpenBook?) {
    /** Set as soon as it's open, so it can always be closed. */
    var file: BookFile? = null
        @Synchronized set(value) { field = value; if (closed) value?.close() } // She left while it was being opened.
    private var closed = false
    @Synchronized fun close() { closed = true; file?.close() }

    private val _current = MutableStateFlow<Session?>(null)
    /** Null while there's nothing to read from. Then nothing she taps counts, and the title shows. */
    val current: StateFlow<Session?> = _current

    fun begin(open: OpenBook) { _current.value = file?.let { Session(it, open) } }

    /** False when the book is gone. Opening retires the old one at once, so that one goes first, before the wait for the server. */
    suspend fun reopen(): Boolean {
        _current.value = null
        return open()?.also(::begin) != null
    }
}

/** Owns the open book. The page view belongs to the activity, and may be replaced while the book stays open. */
class ReaderViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val c = (app as SniffReaderApp).container
    val bookId: Long = saved[BOOK] ?: 0

    /** One that isn't in the book, if she allows that. */
    fun picture(url: String, wait: Long): InputStream? = if (settings.value?.internetPictures == true) c.pictures.get(url, wait) else null

    private var requestedItem = saved.get<String>(RECORDING)
    private val fromPlayer = saved.remove<Boolean>(FROM_PLAYER) == true
    private var passage: Passage? = null
    private val sessions = Sessions { openReader() }

    private fun leavePassage() {
        saved.remove<String>(RECORDING)
        requestedItem = null
        passage = null
    }

    private suspend fun openReader(): OpenBook? = coroutineScope {
        val item = requestedItem
        // Overlap cold map preparation with EPUB opening. Only this coroutine can set the
        // initial target. A slower download warms the next open without moving this reader.
        val warming = if (item != null && bookId >= PAGEHOUND_IDS && item.startsWith("ph:")) async {
            quietly("book $bookId: timings unavailable") {
                if (c.online.first()) c.together.prepareReading(bookId, item, fromPlayer, c.scope)
            }
        } else null
        val book = c.progress.open(bookId, viewModelScope) ?: return@coroutineScope null
        try {
            warming?.await()
            if (item != null && requestedItem == item) {
                passage = quietly("book $bookId: opening at the saved page") {
                    c.together.openPassage(book, item, fromPlayer, passage) { c.voice.readingPoint(it, fromPlayer) }
                }
            }
            book
        } catch (e: Exception) {
            close(book)
            throw e
        }
    }
    val session: StateFlow<Session?> = sessions.current

    private val _broken = MutableStateFlow<Trouble?>(null)
    /** Why there's nothing to read. */
    val broken: StateFlow<Trouble?> = _broken
    private suspend fun inFolder() = bookId in 1L until PAGEHOUND_IDS &&
        c.accounts.current()?.let { it.isFolder && bookId in c.db.library().folderIds(it.key) } == true
    private suspend fun trouble() { _broken.value = if (inFolder()) Trouble.FOLDER else Trouble.FILE }

    private val _gone = MutableStateFlow(false)
    /** Nobody is signed in, or the book isn't in the library any more. */
    val gone: StateFlow<Boolean> = _gone

    val overlay = MutableStateFlow(Overlay.NONE)
    val eink = c.eink

    val folder = c.accounts.session.map { inFolder() }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private val library = c.library.library.shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)
    val book: StateFlow<LibraryBook?> = library.map { shelf ->
        shelf.books?.firstOrNull { it.bookId == bookId }
    }.onEach { current ->
        if (bookId >= PAGEHOUND_IDS && session.value != null && (current?.hasText != true || !current.downloaded)) {
            endAlong()
            _gone.value = true
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val title: StateFlow<String> = book.map { it?.title.orEmpty() }.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val audio: StateFlow<Audio?> = book.map { it?.audio }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val settings: StateFlow<Settings?> = readerSettings(bookId, c.settings.settings, audio, c.pagehound.session, c.db.pagehound()::observePending)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val after: StateFlow<AfterBook?> = combine(library, c.online) { shelf, online ->
        shelf.titleFor(bookId)?.let { afterBook(it, shelf.titles, online) }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init { launch { load() } }

    private fun launch(block: suspend () -> Unit) =
        viewModelScope.launch(CoroutineExceptionHandler { _, e -> SrLog.w("reader", "book $bookId: failed", e); viewModelScope.launch { trouble() } }) { block() }

    private suspend fun load() {
        val paired = requestedItem != null
        val path = when (val f = c.library.openFile(bookId, deferOpened = paired)) {
            is OpenFile.Ready -> f.file
            OpenFile.Missing -> return trouble()
            OpenFile.NoSpace -> { _broken.value = Trouble.SPACE; return }
        }
        // Read uses the paused recording's final checkpoint, even if preparing the map takes time.
        requestedItem?.let { c.voice.hush(it) }
        if (!c.settings.settings.first().guideSeen) overlay.value = Overlay.GUIDE
        coroutineScope {
            val open = async { openReader() }
            // Not cut off halfway: whoever opens the file has to close it, and that's [onCleared].
            val file = withContext(NonCancellable) { BookFile.open(getApplication(), path).also { sessions.file = it } }
            val o = open.await()
            when {
                file == null -> { c.library.discardCopy(bookId); trouble(); o?.let { close(it) } }
                o == null -> _gone.value = true
                else -> {
                    sessions.begin(o)
                    if (paired) c.library.notePairedOpen(o)
                    launchQuietly { c.arrange(bookId, soon = true) }
                }
            }
        }
    }

    /** The page view had to be replaced, or another screen had the book. The book itself stays open. */
    fun reopen() {
        if (sessions.file == null || reopening?.isActive == true) return // Still loading or broken, or on its way already.
        reopening = launch { if (!sessions.reopen()) _gone.value = true }
    }
    private var reopening: Job? = null

    fun listen(id: Long = bookId) = c.voice.listen(id)
    val player get() = c.voice.now
    fun pause(item: String) { launch { c.voice.hush(item) } }
    suspend fun dismissFinished(shown: Playing) = shown.bookId == bookId && c.voice.dismissFinished(shown)
    fun liveSecond() = c.voice.where()

    // ---- the voice, in this book ----

    /** Is the reader on the screen? */
    private val onScreen = MutableStateFlow(false)
    fun onScreen(isIt: Boolean) { if (onScreen.value == isIt) return; onScreen.value = isIt; c.pagesShown.addAndGet(if (isIt) 1 else -1); if (!isIt) c.scope.launch { if (playing.value?.on != true) c.arrange(bookId, soon = true); c.ahead.look() } }
    /** What the voice is doing, if it's this book. */
    val playing: StateFlow<Playing?> = c.voice.now.map { it?.takeIf { p -> p.bookId == bookId } }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    /** A live session is distinct from the preference for syncing saved places. */
    private val along = MutableStateFlow(false)
    val together: StateFlow<Boolean> = along
    private var shownPlaces = saved.remove<String>(ALONG_STAMP)
    private var request = saved.remove<String>(ALONG)?.let { value -> AlongStart.entries.find { it.name == value } }
    private var entering: Job? = null
    private var recording: String? = null
    private var preference: Places? = null
    var notice by mutableStateOf<String?>(null)
    private val hostedPair get() = isHostedPair(bookId, audio.value)

    /** A choice made on the page uses the same proof and consent checks as a library launch. */
    fun readAlong(start: AlongStart, info: EditionUi, reading: Reading) {
        if (along.value || entering?.isActive == true) return
        notice = null
        request = start
        shownPlaces = info.alongStamp
        checkAlong(info, reading)
    }

    /** Called after both the reader and the edition projection have loaded, and on access changes. */
    fun checkAlong(info: EditionUi, reading: Reading) {
        // Use one library snapshot. The derived audio flow can still be on the previous emission.
        val snapshot = book.value
        val current = snapshot?.audio
        if (along.value) {
            if (info.ready != true || !info.canListen || info.conflict != null || info.places != preference ||
                current?.proof != Proof.PROVEN || current.itemId != recording || c.voice.now.value?.itemId != recording) {
                endAlong()
            } else if (playing.value?.ended != true) launchQuietly {
                if (!c.positions.hasConsent(bookId)) withContext(Dispatchers.Main) {
                    // A completion receipt can arrive after the player reached the end.
                    // Keep Finished visible while it supplies the return action.
                    if (playing.value?.ended != true) endAlong()
                }
            }
            return
        }
        val choice = request ?: return
        if (info.places == null || info.ready == null || current == null || !onScreen.value || overlay.value == Overlay.GUIDE) return
        val preview = session.value?.open?.listeningPage
        val locator = preview?.locatorJson ?: snapshot.locator
        request = null
        entering = viewModelScope.launch(CoroutineExceptionHandler { _, e -> SrLog.w("reader", "Read Along unavailable", e) }) {
            var started = false
            try {
                val shown = reading.startPage(locator) ?: return@launch
                val player = c.voice.now.value?.takeIf { it.bookId == bookId }
                val hasAudio = current.status != ReadStatus.NOT_STARTED || (current.at ?: 0.0) > 0
                var from = info.startFrom(choice, snapshot.locator != null || snapshot.pageProgress > 0, hasAudio, player != null) ?: return@launch
                if (current.proof != Proof.PROVEN || player != null && player.itemId != current.itemId ||
                    !c.together.isProven(bookId) || c.positions.hasConflict(bookId)) return@launch
                val map = c.together.known(bookId)
                if (isHostedPair(bookId, current) && map?.mapped != true) return@launch
                val seek = if (from == AlongStart.PAGE && (map?.mapped == true || preview != null)) {
                    if (map == null) return@launch
                    val json = locator ?: return@launch
                    val (chapter, spot) = sessions.file?.spot(json) ?: return@launch
                    if (spot.quote.isNullOrBlank()) return@launch
                    val edges = reading.edges()?.takeIf { it.chapter == chapter } ?: return@launch
                    // A saved word can be partway down this page after reflow. Never seek
                    // across a page boundary, even when both words are in the same chapter.
                    val (word, visible) = c.together.words(bookId) { words ->
                        val range = words.words(chapter, edges.first, edges.last)
                        words.word(preview ?: Place(json, null, snapshot.pageProgress))?.takeIf { it in range }?.let { it to range }
                    } ?: return@launch
                    if (preview != null) from = map.previewStart(visible, player?.let { c.voice.where() } ?: current.at)
                    if (from == AlongStart.AUDIO) null else map.pageSecond(word, current.seconds) ?: return@launch
                } else null
                if (reading.startPage(locator) !== shown ||
                    !c.positions.beginAlong(bookId, shownPlaces, choice != AlongStart.CURRENT)) return@launch
                // With no listening place yet, start at zero and wait through any opening credits.
                if (map != null && (!map.current() || from == AlongStart.AUDIO && (hasAudio || player != null) &&
                        map.wordAt(player?.let { c.voice.where() } ?: current.at ?: 0.0) == null)) return@launch
                if (!c.voice.openPaused(bookId, current.itemId) || !c.positions.hasConsent(bookId)) return@launch
                if (from == AlongStart.PAGE && reading.startPage(locator) !== shown) return@launch
                if (seek != null) {
                    if (c.voice.where() != seek && !c.voice.seekFromPage(current.itemId, seek)) return@launch
                } else if (from == AlongStart.PAGE) {
                    if (player?.on == true) c.voice.hush()
                    if (c.together.audioFollows(bookId, asked = true) != Followed.DONE) return@launch
                }
                if (!onScreen.value || !c.positions.hasConsent(bookId)) return@launch
                // Read Along is an explicit request to play, including after switching to silent reading.
                if (player?.on != true || from == AlongStart.PAGE && seek == null) {
                    if (!c.voice.playAlong(current.itemId)) return@launch
                }
                leavePassage()
                recording = current.itemId
                preference = info.places
                voice.beginSession(map)
                along.value = true
                started = true
            } finally {
                if (!started) {
                    c.positions.endAlong()
                    if (isActive) notice = "Read Along is unavailable here. You can keep reading."
                }
            }
        }
    }

    fun endAlong() {
        request = null
        entering?.cancel()
        if (!along.value) return
        along.value = false
        c.positions.endAlong()
        recording = null
        voice.endSession()
    }

    /** A tap made while the match was being checked takes precedence over that old choice. */
    fun moved() {
        leavePassage()
        if (!along.value) {
            c.voice.turnedPage(bookId)
            endAlong()
        }
    }

    /** The manual page is a direct move. Seeking the voice requires a second, explicit tap. */
    fun listenHere() {
        val a = audio.value ?: return
        if (!along.value) return
        if (!hostedPair) return voice.listenHere {}
        viewModelScope.launch {
            val at = voice.pageSecond(a.seconds) ?: return@launch
            session.value?.open?.stop()
            if (along.value && c.positions.hasConsent(bookId) && voice.pageSecond(a.seconds) == at &&
                c.voice.seekFromPage(a.itemId, at)) {
                voice.skipped()
                voice.comeBack()
            }
        }
    }

    suspend fun canListenHere(): Boolean = audio.value?.let { voice.pageSecond(it.seconds) } != null

    /** Checkpoint both live surfaces before a direct jump. Never resume the old player over it. */
    suspend fun openMark(id: String, player: () -> Unit): Boolean = quietly("opening a bookmark failed") {
        val mark = c.positions.bookmarks(bookId).singleOrNull { it.id == id } ?: return@quietly false
        if (c.positions.hasConflict(bookId)) return@quietly false
        val item = mark.itemId
        if (item != null && audio.value?.let { it.itemId == item && (it.here || !it.local && c.online.first()) } != true) return@quietly false
        endAlong()
        session.value?.open?.stop()
        c.voice.silence()
        if (!c.positions.go(mark)) return@quietly false
        leavePassage()
        if (item == null) reopen() else {
            if (!c.voice.openPaused(bookId, item)) return@quietly false
            player()
        }
        true
    } == true

    val voiceActions = AudioActions(onToggle = { c.voice.toggle(); answered = false }, onSkip = { c.voice.skip(it); voice.skipped() }, onChapter = { c.voice.chapter(it); voice.skipped() }, onSpeed = c.voice::speed, onStopAfter = c.voice::stopAfter,
        onVolume = { if (it == 0) c.voice.volume() else c.voice.louder(it) }, onAnswer = { shown, there -> answered = true; c.voice.answer(shown, there); voice.skipped() }, onClose = { endAlong(); c.voice.close() })
    private val reading = lazy {
        ReaderVoice(bookId, c.together, object : BookVoice {
            override val on = playing.map { it?.on == true }
            override val isThere get() = playing.value != null
            override val isOn get() = playing.value?.on == true
            override val position get() = c.voice.where()
            override val speed get() = settings.value?.listening?.speed ?: 1f
            override fun listen() = c.voice.listen(bookId)
            override suspend fun hush() = c.voice.hush()
        }, c.scope + Dispatchers.Main, onScreen, together, { overlay.value in listOf(Overlay.GUIDE, Overlay.TEXT, Overlay.CONTENTS) || asksPage }, { eink.turned(settings.value?.refreshEvery ?: 1) }, settings.map { it?.listening?.marks == true }, { session.value?.open?.stop() },
            { json -> sessions.file?.spot(json)?.first?.let(::nameOf) }, ::nameOf, { answered || session.value?.open?.question?.value != null }, explicit = true)
    }
    val voice: ReaderVoice by reading
    /** She has answered a question about where she was, since she opened the book. The next one waits until she opens it again. */
    var answered by mutableStateOf(false); private set
    /** About the other device. It covers two lines, so not once she reads on. */
    var mayAsk by mutableStateOf(true)
    /** Is she asked about another device's page right now? Until she says, the voice leaves this one alone. One she never answered is asked again the next time, and holds up nothing until then. */
    val asksPage get() = mayAsk && !answered && session.value?.open?.question?.value != null
    /** The page or the audio, under the page. */
    fun answerVoice(there: Boolean) { answered = true; voice.answer(there) }
    private fun nameOf(chapter: Int) = sessions.file?.let { f -> (f.entriesIn(chapter).firstOrNull() ?: f.entryBefore(chapter))?.let { f.contents[it].title } }

    /** Where her page was before the voice finished the book, and the way back to it. */
    suspend fun wayBack(): String? = c.together.wayBackForPage(bookId)?.let { n -> n.place?.let { sessions.file?.spot(it.locatorJson)?.first?.let(::nameOf) } ?: "" }
    fun goBack() = launchQuietly { leavePassage(); c.voice.silence(); c.together.pageGoesBack(bookId) }

    /** Retire the old open reader before applying a paired server snapshot. Closing can
     * save a last direct turn. If it did, restore rejects the stale choice and we reopen
     * at the current place without overwriting either edit. */
    fun restoreFinished(restore: suspend () -> Boolean) {
        if (reopening?.isActive == true || !hostedPair || playing.value?.ended != true) return
        val open = session.value?.open ?: return
        endAlong()
        leavePassage()
        reopening = launch {
            c.voice.silence()
            open.close()
            val restored = restore()
            if (!sessions.reopen()) _gone.value = true
            else if (!restored) notice = "Your place changed. Check Activity before going back."
        }
    }

    /** She has turned the last page. */
    fun readToTheEnd() = launchQuietly { if (bookId < PAGEHOUND_IDS && audio.value?.local == true) c.together.readToTheEnd(bookId) }

    fun change(settings: (Settings) -> Settings) { launchQuietly { c.settings.update(settings) } }
    fun answer(yes: Boolean) { answered = true; if (reading.isInitialized()) { voice.pageAnswers(); if (yes) voice.leaves(far = true) }; session.value?.open?.let { open -> open.question.value?.let { shown -> c.scope.launch(Dispatchers.Main) { open.answer(shown, yes); if (reading.isInitialized()) voice.pageAnswered() } } } }
    fun stop() { session.value?.open?.let { c.scope.launch { it.stop() } } }
    fun downloadAgain() { c.scope.launch { c.library.downloadAgain(bookId) } }
    fun getBook(id: Long) { c.scope.launch { c.library.getBook(id) } }

    /** Her last page and the finish are saved first. */
    fun removeFromDevice() { c.scope.launch { session.value?.open?.close(); c.library.removeFromDevice(bookId) } }

    private fun launchQuietly(block: suspend () -> Unit) = c.scope.launch { block() }
    private fun close(open: OpenBook) { c.scope.launch { open.close() } }

    override fun onCleared() {
        endAlong()
        val open = session.value?.open
        if (reading.isInitialized()) voice.close()
        c.scope.launch { open?.close(); sessions.close(); c.arrange(bookId, soon = false) }
    }

    companion object {
        const val BOOK = "bookId"
        /** The voice begins as soon as the book is open. */
        const val LISTEN = "listen"
        const val RECORDING = "recording"
        const val FROM_PLAYER = "fromPlayer"
        const val ALONG = "along"
        const val ALONG_STAMP = "alongStamp"

        internal fun afterBook(book: LibraryBook, all: List<LibraryBook>, online: Boolean): AfterBook {
            val series = book.seriesName ?: return AfterBook(null, null, null)
            // The finish may not have reached the list yet.
            val books = all.filter { it.seriesId == book.seriesId }.map { if (it.bookId == book.bookId) it.copy(status = ReadStatus.FINISHED) else it }
            val next = SeriesRules.next(books)
            val missing = SeriesRules.missingAfter(book, books)
            return AfterBook(series,
                next?.let { n ->
                    val only = n.audio?.takeIf { !n.hasText }
                    NextBook(n.readingCopyId ?: n.bookId, n.title, n.seriesIndex?.let(SeriesRules::number), n.coverPath, n.step(online), only?.step(online), only?.let { "Audiobook, ${AudioRules.duration(it.seconds)}" })
                },
                missing?.takeIf { next != null || books.any { it.seriesIndex != null } }?.let { "Book $it of $series isn't in the library." })
        }

        fun canRead(step: BookStep) = step == BookStep.READ || step == BookStep.CONTINUE
    }
}
