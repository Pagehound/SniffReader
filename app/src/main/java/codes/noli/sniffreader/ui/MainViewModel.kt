package codes.noli.sniffreader.ui

import codes.noli.sniffreader.domain.isFolderAudio
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import codes.noli.sniffreader.SniffReaderApp
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.account.AbsSession
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CoroutineExceptionHandler
import codes.noli.sniffreader.data.pagehound.ImportChoice
import codes.noli.sniffreader.data.pagehound.ProgressAction
import codes.noli.sniffreader.data.pagehound.ProgressCheckpoint
import codes.noli.sniffreader.data.pagehound.ProgressChoice
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import codes.noli.sniffreader.data.pagehound.obj
import codes.noli.sniffreader.data.pagehound.str
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import codes.noli.sniffreader.data.pagehound.bool
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** [now] is when this was put on screen; the sync line's "2 min ago" is counted from it. */
data class MainState(val session: Session, val library: Library, val settings: Settings, val now: Long, val online: Boolean = true, val hosted: PagehoundSession? = null)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as SniffReaderApp).container
    private val shownAt = MutableStateFlow(0)
    private val signInFlow = PagehoundSignIn(c.hosted, c.scope) {
        c.scope.launch { c.library.syncNow() }
    }
    private val session = flow {
        c.initialized.await()
        emitAll(c.accounts.session)
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val hosted = c.pagehound.session.flatMapLatest { ph ->
        if (ph == null) flowOf(null) else c.db.pagehound().observePending(ph.binding).map { changes ->
            val pending = changes.lastOrNull { it.kind == "finishPreference" }
            if (pending == null) ph else ph.copy(markRead = pending.body.bool("markRead"))
        }
    }
    override fun onCleared() { signInFlow.cancel() }


    /** Null while the first state is still being read from disk; the splash stays up until then. */
    val state: StateFlow<MainState?> = combine(session, c.library.library, c.settings.settings, shownAt, combine(c.online, hosted, ::Pair)) { user, library, settings, _, (online, hosted) ->
        val shown = if (hosted == null) settings else settings.copy(listening = settings.listening.copy(finishes = hosted.markRead))
        // The three flows can emit in any order while switching accounts.
        val binding = (user as? Session.SignedIn)?.account?.binding
        if (binding != library.binding || binding != hosted?.binding) null
        else MainState(user, library, shown, System.currentTimeMillis(), online, hosted)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val signIn = signInFlow.state
    val eink = c.eink
    val refreshAvailable = eink.active

    /** A failed save, on a full disk for example, is logged. It must not close the app. */
    private fun run(block: suspend () -> Unit) {
        viewModelScope.launch(CoroutineExceptionHandler { _, e -> SrLog.w("app", "an action failed", e) }) { block() }
    }

    fun connect(server: String, username: String, password: String) = run { _folderNote.value = null; signInFlow.submit(server, username, password) }
    fun signInAgain() { signInFlow.start(state.value?.hosted?.server.orEmpty(), state.value?.hosted?.username.orEmpty()) }
    fun confirm() = run { signIn.value.let { signInFlow.submit(it.server, it.username, "") } }
    fun choose(id: String, choice: ImportChoice) = signInFlow.choose(id, choice)
    fun stopFolder() = run { c.voice.silence(); c.library.stopFolder() }
    fun cancelSignIn() = signInFlow.cancel()

    private val _folderNote = MutableStateFlow<FolderNote?>(null)
    val folderNote: StateFlow<FolderNote?> = _folderNote
    fun noFolderPicker() { _folderNote.value = FolderNote.NO_PICKER }
    /** What she chose in Android's picker. Null: she came back without a folder. */
    var folderSelection = true to false
    fun picked(uri: String?) {
        val (text, audio) = folderSelection
        folderSelection = true to false
        if (text) useFolder(uri)
        if (audio) useAudioFolder(uri)
    }

    fun useFolder(tree: String?) = run {
        val works = tree != null && c.library.useFolder(tree)
        // In Settings nothing happens then: she keeps the folder she has.
        _folderNote.value = if (works || (state.value?.session as? Session.SignedIn)?.account?.hasBooks == true) null else FolderNote.NOT_CHOSEN
        if (works) {
            c.scope.launch { c.library.syncIfStale() }
            checkAudioFolder(regranted = tree)
        }
    }
    val audioFolder = c.library.audioFolder.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val audioFolderNote = MutableStateFlow<FolderNote?>(null)

    fun useAudioFolder(uri: String?) = run {
        if (uri != null && c.library.useAudioFolder(uri)) {
            audioFolderNote.value = null
            checkAudioFolder()
            c.scope.launch { if (c.accounts.current()?.tree?.uri == uri) c.library.syncIfStale() }
        } else audioFolderNote.value = if (uri == null && audioFolder.value != null) null else FolderNote.NOT_CHOSEN
    }

    private fun checkAudioFolder(thorough: Boolean = false, regranted: String? = null) {
        c.scope.launch {
            c.library.checkAudioFolder(thorough, regranted)
            c.ahead.look()
        }
    }

    fun sync() = run {
        if (!c.library.hasBooks() && audioAccount.value == null) checkAudioFolder(thorough = true)
        else c.library.syncNow()
    }
    fun save(settings: Settings) = run {
        val before = c.settings.autoDownload()
        val listening = c.settings.listening()
        val ph = state.value?.hosted
        if (ph == null) c.settings.save(settings) else {
            c.settings.save(settings.copy(listening = settings.listening.copy(finishes = listening.finishes)))
            if (settings.listening.finishes != ph.markRead && c.pagehound.current()?.binding == ph.binding)
                c.hosted.finishPreference(settings.listening.finishes)
        }
        if (settings.listening.places != listening.places) c.ahead.look()
        if (settings.listening.auto != listening.auto) c.sounds.apply(c.voice.now.value?.itemId)
        if (settings.autoDownload != before) c.library.applyDownloadSetting()
    }
    fun getBook(id: Long) = run { c.library.getBook(id) }
    /** Ebook and recording. */
    fun remove(id: Long) = run {
        state.value?.library?.books?.firstOrNull { it.bookId == id }?.audio?.let { if (!it.local && (it.here || it.onItsWay)) { c.voice.silence(it.itemId); c.sounds.remove(it.itemId) } }
        if (id > 0) c.library.removeFromDevice(id)
    }
    val collections = CollectionActions(
        onCreate = { name, bookId -> run { c.collections.create(name, bookId) } },
        onRename = { id, name -> run { c.collections.rename(id, name) } },
        onDelete = { id -> run { c.collections.delete(id) } },
        onSet = { id, bookId, inside -> run { c.collections.setBook(id, bookId, inside) } },
    )
    val details = detailActions(null).copy(forAudience = ::detailActions)
    private fun detailActions(audience: Long?) = DetailActions(
        onGenre = { bookId, genre, on -> run { c.details.setGenre(bookId, genre, on, audience) } },
        onRenameGenre = { from, to, ids -> run { c.details.renameGenre(from, to, ids) } },
        onDeleteGenre = { name, ids -> run { c.details.deleteGenre(name, ids) } },
        onSeries = { bookId, name, number -> run { c.details.setSeries(bookId, name, number, audience) } },
    )
    /** Freeze both positions before presenting a reset, including an ebook-only
     * reset while the paired recording is moving its page. */
    suspend fun prepareReset(choice: ProgressChoice): ProgressChoice? {
        if (choice.action != ProgressAction.RESET) return null
        var prepared: ProgressChoice? = null
        val ready = withPlayerPaused(choice, confirming = false) { prepared = it; true }
        return prepared.takeIf { ready }
    }

    suspend fun changeProgress(choice: ProgressChoice): Boolean =
        withPlayerPaused(choice, confirming = choice.action == ProgressAction.RESET, c.positions::changeProgress)

    private suspend fun withPlayerPaused(
        choice: ProgressChoice, confirming: Boolean, apply: suspend (ProgressChoice) -> Boolean,
    ): Boolean = codes.noli.sniffreader.data.quietly("progress wasn't saved") {
        val current = choice.current(c.positions.progressOptions(choice.shown.book)) ?: return@quietly false
        // Once the question has been shown, a new playback session must invalidate
        // it. A null expected revision refuses an active player without stopping it.
        val expected = current.shown.audio?.localRevision.takeUnless { confirming }
        val checkpoint = ProgressCheckpoint(current)
        c.voice.beforeProgress(current.shown.recording, expected, checkpoint) { revision ->
            if (revision != null && checkpoint.finishedNaturally) return@beforeProgress true
            val saved = if (revision == null) current else checkpoint.saved ?: return@beforeProgress false
            apply(saved)
        }
    } == true
    private suspend fun silence(bookId: Long) { if (c.voice.now.value?.bookId == bookId) c.voice.silence() }

    // ---- audiobooks ----

    val playing = c.voice.now
    val downloading = c.sounds.downloading
    suspend fun savedAudio(key: String, itemId: String) = c.sounds.saved(key, itemId)
    val analyzing = c.ahead.active
    val tracking = c.tracked.map { it.isNotEmpty() }
    fun analysis(key: String, bookId: Long, reading: Boolean) = c.analysis(key, bookId, reading)
    suspend fun firstAnalysisPrompt() = c.settings.firstAnalysisPrompt()
    val audioAccount: StateFlow<AbsSession?> = c.absAccounts.session.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    /** How much room there is, for the setting that would fill it. */
    fun room(): Long = c.free()
    suspend fun wayBack(bookId: Long) = c.together.wayBackForAudio(bookId)
    suspend fun pageBefore(bookId: Long) = c.together.wayBackForPage(bookId)
    /** Null where the device leaves a player alone while it sleeps. */
    val asleep = c.asleep.takeIf { it.choosable }
    val audio = AudioActions(
        onListen = c.voice::listen, onToggle = c.voice::toggle, onSkip = c.voice::skip, onChapter = c.voice::chapter, onGoTo = c.voice::goTo, onSpeed = c.voice::speed,
        onVolume = { if (it == 0) c.voice.volume() else c.voice.louder(it) }, onStopAfter = c.voice::stopAfter, onAnswer = c.voice::answer, onClose = c.voice::close,
        onGet = { run { c.sounds.get(it) } },
        onRemove = { if (!it.isFolderAudio) run { c.voice.silence(it); c.sounds.remove(it) } },
        onCheckFolder = { checkAudioFolder(thorough = true) },
        onStopFolder = { run { c.library.removeAudioFolder(); audioFolderNote.value = null } },
        onAnalysis = { target, action -> c.scope.launch { c.ahead.change(target, action) } },
        onSeparate = { run { c.recordings.separate(it) } },
        onGoBack = { run { silence(it); c.together.audioGoesBack(it) } },
        onPageBack = { run { silence(it); c.together.pageGoesBack(it) } },
        onSync = ::sync,
    )
    fun signOut() = run { c.hosted.signOut(discard = false) }

    /**
     * Runs while Home is in front. Boox turns Wi-Fi off during sleep and needs a few seconds to bring it back,
     * so wait for it instead of greeting her with "Offline" on every wake.
     */
    suspend fun whileVisible() = coroutineScope {
        c.initialized.await()
        shownAt.value++
        checkAudioFolder()
        launch { c.ahead.look() }
        launch {
            if (!c.library.isFolder() && c.pagehound.current() != null) withTimeoutOrNull(15_000) { c.online.first { it } }
            c.library.syncIfStale()
        }
        // Poll only when a visible user has an active job. Let WorkManager own background retries.
        launch {
            var interval = 30_000L
            while (isActive) {
                delay(interval)
                val s = c.pagehound.current() ?: continue
                val active = !s.expired && c.online.first() && c.db.pagehound().entries(s.binding).any {
                    it.json.obj("analysis")?.str("state") in setOf("requested", "queued", "running")
                }
                interval = if (active && c.library.syncHosted(s.binding) != codes.noli.sniffreader.data.SyncResult.OK)
                    (interval * 2).coerceAtMost(5 * 60_000L) else 30_000L
            }
        }
        c.online.collect { if (it) run { c.library.retryIfOffline() } }
    }
}
