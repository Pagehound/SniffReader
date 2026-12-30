package codes.noli.sniffreader

import android.app.Application
import android.content.Context
import android.os.StrictMode
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import codes.noli.sniffreader.data.Ahead
import codes.noli.sniffreader.data.AheadJobs
import codes.noli.sniffreader.data.AnalysisPower
import codes.noli.sniffreader.data.analysisProgress
import codes.noli.sniffreader.work.AnalysisNotice
import codes.noli.sniffreader.work.PagehoundNotice
import codes.noli.sniffreader.work.pluggedInFlow
import codes.noli.sniffreader.data.Collections
import codes.noli.sniffreader.data.Details
import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.Downloader
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.epub.ReadiumEpubReader
import codes.noli.sniffreader.data.folder.DocumentsFolder
import codes.noli.sniffreader.data.folder.FolderLibrary
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.LibraryRepository
import codes.noli.sniffreader.data.ProgressSync
import codes.noli.sniffreader.data.pagehound.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import codes.noli.sniffreader.data.SettingsStore
import codes.noli.sniffreader.data.ListeningSync
import codes.noli.sniffreader.data.Lookups
import codes.noli.sniffreader.data.Recordings
import codes.noli.sniffreader.data.WebLogins
import codes.noli.sniffreader.data.remote.OpenLibrary
import codes.noli.sniffreader.data.remote.PagePictures
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.KeystoreSecretBox
import codes.noli.sniffreader.data.epub.ReadiumValidator
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.CwaWeb
import codes.noli.sniffreader.data.remote.defaultHttpClient
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.eink.BooxEinkController
import codes.noli.sniffreader.listen.AudioStore
import codes.noli.sniffreader.listen.BooxAsleep
import codes.noli.sniffreader.listen.Ear
import codes.noli.sniffreader.listen.Voice
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.reader.BookTexts
import codes.noli.sniffreader.data.Together
import codes.noli.sniffreader.work.WorkManagerQueue
import codes.noli.sniffreader.work.isMetered
import codes.noli.sniffreader.work.onlineFlow
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private val Context.accountData by preferencesDataStore("account")
private val Context.settingsData by preferencesDataStore("settings")

class SniffReaderApp : Application() {
    val container by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        SrLog.start(File(filesDir, "logs"))
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectNetwork().detectDiskWrites().penaltyLog().build())
        }
    }
}

/** Everything the app shares, built once and by hand. */
class AppContainer(context: Context) {
    /** For work that has to outlive a screen, such as saving her last page. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> SrLog.w("app", "background work failed", e) })
    val online = onlineFlow(context)
    val db = Room.databaseBuilder(context, SniffDb::class.java, "library.db").build()
    private val http = defaultHttpClient()
    // v11 adapters are retained for offline decoding and compatibility tests. Even stale workers
    // cannot open a socket through any of them.
    private val retired = http.newBuilder().addInterceptor { throw java.io.IOException("Retired service") }.build()
    private val cwa = CwaClient(retired)
    private val box = KeystoreSecretBox()
    val pagehound = PagehoundClient(http, context.accountData, box)
    internal val foregroundUse = ForegroundUse(scope, pagehound::activation, pagehound::current, online, pagehound::reportActivity)
    val nativeStore = PagehoundStore(db, pagehound)
    internal val publishing = Publishing(db, pagehound)
    /** For the pages of a book, when she allows it. */
    val pictures = PagePictures(defaultHttpClient(), File(context.cacheDir, "pictures"))
    private val files = LibraryFiles(File(context.filesDir, "library"), pictures)
    fun free() = files.free()
    private val work = WorkManagerQueue(context) { pagehound.current()?.binding }
    val queue: WorkQueue = work

    val accounts = AccountStore(context.accountData, box, nativeOnly = true)
    val settings = SettingsStore(context.settingsData)
    val eink = BooxEinkController.create(context.applicationContext)
    private val web = CwaWeb(retired, WebLogins(context.settingsData))
    val progress = ProgressSync(db.library(), cwa, accounts, queue::push)
    val collections = Collections(db.library(), cwa, web, accounts, queue::sendChanges)
    val downloader = Downloader(db.library(), cwa, accounts, files, ReadiumValidator(context), progress, settings::autoDownload)
    val details = Details(db.library(), accounts, cwa, web, queue::sendChanges)
    val lookups = Lookups(db.library(), OpenLibrary(defaultHttpClient()), accounts, files, allowed = settings::openLibrary)
    private val covers = Covers(db.library(), cwa, files)
    private val folder = DocumentsFolder(context)

    // ---- audiobooks ----
    val absAccounts = AbsAccountStore(context.accountData, box, nativeOnly = true)
    private val abs = AbsClient(retired, absAccounts)
    val listening = ListeningSync(db.audio(), abs, accounts, absAccounts, progress, queue::pushListening, { settings.listening().finishes },
        moved = { key, r -> if (r.bookId > 0) queue.together(key, r.bookId, soon = true, here = r.audio == DownloadState.READY, itemId = r.itemId) }, together = { settings.listening().places != Places.APART })
    val sounds = AudioStore(context, File(context.filesDir, "audio"), db.audio(), abs, accounts, absAccounts, files, db.library(), queue) { settings.listening().auto }
    val asleep = BooxAsleep.create(context.applicationContext)
    val voice = Voice(context, scope, db.library(), db.audio(), accounts, absAccounts, listening, sounds, settings, asleep).also { v -> sounds.playing = { v.now.value?.itemId } }
    private val ear = Ear(context, scope, sounds, absAccounts)
    private val texts = BookTexts(context.applicationContext, scope) { id -> library.textOf(id) }
    /** How many readers are on the screen. From one book to the next it's two for a moment. A book behind a dark screen doesn't count. */
    val pagesShown = AtomicInteger()
    val media = NativeMedia(db, pagehound, accounts, files)
    val positions = NativePositions(db, pagehound, nativeStore, accounts, queue).also { it.texts = texts }
    internal val power = combine(pluggedInFlow(context), settings.settings) { plugged, s ->
        AnalysisPower(plugged, s.listening.analyzeOnBattery)
    }.distinctUntilChanged().shareIn(scope, SharingStarted.Eagerly, replay = 1)
    val maps = NativeMaps(db, pagehound, accounts, files, texts, sounds).also { m ->
        m.canInstall = { !isMetered(context) && pagesShown.get() == 0 && voice.now.value?.on != true && power.first().permitsVerification }
        m.canFollow = { !positions.hasConflict(it) }
        m.hasConsent = positions::hasConsent
    }
    val waveforms = NativeWaveforms(db, pagehound, accounts, files)
    val catalog = NativeCatalog(db, pagehound, files, media, positions).also {
        it.covers = covers
        it.removeMap = { a, id -> maps.remove(a, id) }
        it.removeWaveforms = waveforms::remove
        it.store = nativeStore
    }
    private val importer = LegacyImport(db, files, nativeStore).also {
        it.audioTrack = sounds::legacyTrack
        it.merge = positions::merge
    }
    val hosted = PagehoundLibrary(db, accounts, pagehound, nativeStore, catalog, importer, positions, sounds, voice, queue, ::queueMaps)
        .also { it.synced = { keeping = scope.launch { waveforms.keep() } } }
    /** For a worker: Android may stop the app as soon as that's over. */
    @Volatile var keeping: kotlinx.coroutines.Job? = null
        private set
    suspend fun queueMaps() {
        val s = pagehound.current()?.takeIf { !it.expired && it.download } ?: return
        val a = accounts.current()?.takeIf { it.binding == s.binding } ?: return
        if (maps.waiting(a, s).isNotEmpty()) work.verifyMaps(s.binding, power.first().allowOnBattery)
    }
    val together = Together(db.library(), db.audio(), accounts, progress, listening, ear, texts, { settings.listening().places }, queue::push, isReading = { pagesShown.get() > 0 }, isMetered = { isMetered(context) }).also { it.native = maps; listening.pageOf = it::pageOf }
    val ahead = AheadJobs(Ahead(db.library(), db.audio(), accounts, ear, texts, { settings.listening().places }, isBusy = { pagesShown.get() > 0 || voice.now.value?.on == true }, together = together).also { it.native = maps }, queue, accounts,
        power, settings::lastAhead, settings::setLastAhead)
    fun analysis(key: String, bookId: Long, reading: Boolean) =
        db.audio().analysisProgress(key, bookId, reading, ahead.active, power, voice.now.map { it?.on == true }.distinctUntilChanged())
    /** The page and the audio of a book, a moment or a minute from now. */
    suspend fun arrange(bookId: Long, soon: Boolean) {
        val key = accounts.current()?.key ?: return
        val r = db.audio().recordingOf(key, bookId)?.takeIf { bookId > 0 } ?: return
        queue.together(key, bookId, soon, here = r.audio == DownloadState.READY, itemId = r.itemId)
    }
    val recordings = Recordings(db, db.library(), db.audio(), abs, accounts, absAccounts, covers, files, progress, listening, sounds, voice, queue, settings::resetAutoAudio)

    val library = LibraryRepository(db, db.library(), cwa, accounts, files, covers, downloader, progress, collections, details, lookups,
        queue, settings, folder, FolderLibrary(db.library(), accounts, folder, files, covers, ReadiumEpubReader(context), progress, recordings::partFrom, recordings::parting, db = db), recordings, absAccounts, db.audio(), online, sounds.index.scanner(folder, covers))

    val activity = NativeActivity(db, pagehound, scope, online, hosted.lastSync::first, library::syncHosted)

    private val remoteNotice = PagehoundNotice(context)
    internal val tracked = remoteNotice.jobs(db, pagehound).shareIn(scope, SharingStarted.Lazily, replay = 1)

    val initialized = scope.async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
        work.retireLegacy()
        hosted.recover()
        if (pagehound.current() != null) work.hourlySync()
    }
    init {
        sounds.native = media
        downloader.native = media
        positions.maps = maps
        progress.native = positions
        listening.native = positions
        collections.native(db, pagehound, catalog)
        details.native(db, pagehound, catalog)
        recordings.store = nativeStore
        maps.mixedAllowed = recordings::mixedAllowed
        library.native = hosted
        initialized.start()
        scope.launch(Dispatchers.Main) {
            initialized.await()
            remoteNotice.watch(tracked, pagehound)
        }
        scope.launch(Dispatchers.Main.immediate) { AnalysisNotice(context).watch(ahead.active) }
        scope.launch { ahead.watchPower() }
        scope.launch {
            initialized.await()
            power.collect { queueMaps() }
        }
        // Whatever she listens to: is it the text of its ebook? And once the voice is silent, the page may have to follow.
        scope.launch { voice.now.map { it?.let { p -> Triple(p.itemId, p.bookId, p.on) } }.distinctUntilChanged().collect { p -> if (p != null) { arrange(p.second, soon = p.third); if (!p.third) ahead.look() } } }
    }
}
