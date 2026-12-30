package codes.noli.sniffreader.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.SecretBox
import codes.noli.sniffreader.data.epub.ReadiumValidator
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.defaultHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The real app minus WorkManager and the Android Keystore, on a real (temporary) database and disk. */
class Harness(val cwa: FakeCwa = FakeCwa(), private val http: okhttp3.OkHttpClient = defaultHttpClient(), sending: Sending = Sending(), scanner: codes.noli.sniffreader.data.folder.AudioScanner? = null, nativeOnly: Boolean = false) {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val db = Room.inMemoryDatabaseBuilder(context, SniffDb::class.java).build()
    val dao = HookedDao(db.library())
    val queue = RecordingQueue()
    val accountData = PreferenceDataStoreFactory.create(scope = scope) { File(root, "account.preferences_pb") }
    val accounts = AccountStore(accountData, PlainBox, nativeOnly)
    private val work = ServerAwareQueue(queue) { accounts.current()?.hasServer == true }
    var now = 1_800_000_000_000
    var freeBytes = Long.MAX_VALUE
    val online = MutableStateFlow(true)
    private val client = CwaClient(http)
    /** For a test in which room appears while it runs. */
    var whenAskedForRoom: (() -> Long)? = null
    val files = LibraryFiles(File(root, "library")) { whenAskedForRoom?.invoke() ?: freeBytes }
    val openLibrary = FakeOpenLibrary()
    val progress = ProgressSync(dao, client, accounts, work::push, sending) { now }
    private val settingsData = PreferenceDataStoreFactory.create(scope = scope) { File(root, "settings.preferences_pb") }
    val settings = SettingsStore(settingsData)
    val logins = WebLogins(settingsData) { now }
    /** The app was closed and started again: nothing in memory is left. */
    fun restarted() = Collections(dao, client, codes.noli.sniffreader.data.remote.CwaWeb(http, logins) { now }, accounts, work::sendChanges)
    private val web = codes.noli.sniffreader.data.remote.CwaWeb(http, logins) { now }
    val collections = Collections(dao, client, web, accounts, work::sendChanges)
    val downloader = Downloader(dao, client, accounts, files, ReadiumValidator(context), progress, settings::autoDownload)
    val details = Details(dao, accounts, client, web, work::sendChanges)
    val lookups = Lookups(dao, openLibrary.client(), accounts, files, pause = 0, allowed = settings::openLibrary) { now }
    val folder = FakeFolder(File(root, "folder"))
    /** How many files were looked into. */
    @Volatile var reads = 0
    /** Runs before each file is looked into. */
    @Volatile var beforeRead: suspend (Int) -> Unit = {}
    private val epubs = codes.noli.sniffreader.data.epub.ReadiumEpubReader(context)
    private val covers = Covers(dao, client, files)

    // ---- audiobooks ----
    val abs by lazy { FakeAbs() }
    val audio = db.audio()
    val absAccounts = codes.noli.sniffreader.data.account.AbsAccountStore(accountData, PlainBox, nativeOnly)
    val absClient = codes.noli.sniffreader.data.remote.AbsClient(http, absAccounts)
    val listening = ListeningSync(audio, absClient, accounts, absAccounts, progress, work::pushListening, { settings.listening().finishes }, { key, r -> work.together(key, r.bookId, soon = true, here = false, itemId = r.itemId) }, { settings.listening().places != codes.noli.sniffreader.domain.Places.APART }) { now }
    /** What the voice would be doing. */
    val voice = FakeVoice()
    val sounds = FakeSounds()
    val recordings = Recordings(db, dao, audio, absClient, accounts, absAccounts, covers, files, progress, listening, sounds, voice, work, settings::resetAutoAudio) { now }
    suspend fun addAudiobooks(user: String = "dev", password: String = "pw"): SyncResult { library.addAudiobooks(abs.url, user, password); return if (library.hasBooks()) recordings.sync() else library.sync() }
    suspend fun recording(itemId: String) = audio.recording(accounts.current()!!.key, itemId)!!
    /** She starts the voice and stops it again before it has said a word. What a [ListeningSync.heard] after that needs. */
    suspend fun begin(itemId: String): Long = listening.started(itemId, 1000.0)!!.state.localRevision.also { listening.playing = null }
    suspend fun heard(itemId: String) = listening.state(accounts.current()!!.key, itemId)

    val folderLibrary = codes.noli.sniffreader.data.folder.FolderLibrary(dao, accounts, folder, files, covers, { beforeRead(++reads); epubs.read(it) }, progress, recordings::partFrom, recordings::parting) { now }
    val library = LibraryRepository(db, dao, client, accounts, files, covers, downloader, progress, collections, details, lookups, work, settings, folder, folderLibrary, recordings, absAccounts, audio, online, scanner) { now }

    /** Does what WorkManager would: runs everything that's queued. */
    suspend fun runDownloads(): List<DownloadResult> = queue.takeDownloads().map { (key, id) -> downloader.download(key, id) }

    suspend fun signInAndSync(user: String = "dev", password: String = "pw") { library.signIn(cwa.url, user, password); library.sync() }

    val key get() = "${cwa.url.replaceFirst("http://", "https://")}|dev"
    fun close() { db.close(); scope.cancel(); cwa.server.close(); openLibrary.server.close(); if (abs.isUsed) abs.server.close() }
}

/** Lets a test step in at an exact moment. Each hook runs once, except [beforeSave]. */
class HookedDao(private val dao: LibraryDao) : LibraryDao by dao {
    /** Runs before every save of a reading state. Throw for a full disk. */
    @Volatile var beforeSave: suspend () -> Unit = {}
    @Volatile var afterSave: (suspend () -> Unit)? = null
    @Volatile var afterBooks: (suspend () -> Unit)? = null
    @Volatile var afterFacts: (suspend () -> Unit)? = null
    @Volatile var beforeLeaveOut: (suspend () -> Unit)? = null
    @Volatile var beforeEnd: (suspend () -> Unit)? = null
    /** Runs before every one of these, with how many there were. */
    @Volatile var beforeCollections: suspend (Int) -> Unit = {}
    @Volatile var beforeOwnGenres: suspend (Int) -> Unit = {}
    @Volatile var beforeCollectionBooks: suspend (Int) -> Unit = {}
    private val counts = IntArray(3)
    fun hooksOff() { beforeCollections = {}; beforeOwnGenres = {}; beforeCollectionBooks = {}; counts.fill(0) }

    override suspend fun collections(accountKey: String): List<codes.noli.sniffreader.data.local.CollectionEntity> { beforeCollections(++counts[0]); return dao.collections(accountKey) }
    override suspend fun setOwnGenres(accountKey: String, bookId: Long, own: String, before: String) { beforeOwnGenres(++counts[1]); dao.setOwnGenres(accountKey, bookId, own, before) }
    override suspend fun collectionBooks(id: Long): List<codes.noli.sniffreader.data.local.CollectionBookEntity> { beforeCollectionBooks(++counts[2]); return dao.collectionBooks(id) }
    override suspend fun saveState(state: ReadingStateEntity) { beforeSave(); dao.saveState(state); afterSave?.let { afterSave = null; it() } }
    override suspend fun books(accountKey: String) = dao.books(accountKey).also { afterBooks?.let { hook -> afterBooks = null; hook() } }
    override suspend fun downloadFacts(accountKey: String, books: List<BookEntity>) = dao.downloadFacts(accountKey, books).also { afterFacts?.let { hook -> afterFacts = null; hook() } }
    override suspend fun leaveOut(accountKey: String, bookId: Long): Int { beforeLeaveOut?.let { beforeLeaveOut = null; it() }; return dao.leaveOut(accountKey, bookId) }
    override suspend fun endDownload(accountKey: String, bookId: Long, to: DownloadState): Int { beforeEnd?.let { beforeEnd = null; it() }; return dao.endDownload(accountKey, bookId, to) }
}

object PlainBox : SecretBox {
    override fun seal(plain: String) = plain.reversed()
    override fun open(sealed: String) = sealed.reversed()
}

class RecordingQueue : WorkQueue {
    private val downloads = CopyOnWriteArrayList<Pair<String, Long>>()
    val pushes = CopyOnWriteArrayList<Pair<String, Long>>()
    var hourly = 0; var cancelled = 0
    var failure: Exception? = null
    override suspend fun download(accountKey: String, bookId: Long) { failure?.let { throw it }; downloads.addIfAbsent(accountKey to bookId) }
    override suspend fun cancelDownload(accountKey: String, bookId: Long) { downloads.remove(accountKey to bookId) }
    override suspend fun push(accountKey: String, bookId: Long) { pushes.addIfAbsent(accountKey to bookId) }
    val changes = CopyOnWriteArrayList<String>()
    override suspend fun sendChanges(accountKey: String) { changes += accountKey }
    override fun hourlySync() { hourly++ }
    val listening = CopyOnWriteArrayList<String>()
    override suspend fun pushListening(accountKey: String, itemId: String) { listening.addIfAbsent(itemId) }
    var audioSyncs = 0
    override fun syncAudio() { audioSyncs++ }
    var audio = 0
    override suspend fun downloadAudio(accountKey: String) { audio++ }
    var lookups = 0
    override fun lookUp(accountKey: String) { lookups++ }
    override fun cancelBooks() { cancelledBooks++ }
    var cancelledBooks = 0
    var cancelledAudio = 0; var cancelledHourly = 0
    val together = CopyOnWriteArrayList<Long>()
    override suspend fun together(accountKey: String, bookId: Long, soon: Boolean, here: Boolean, itemId: String) { together.addIfAbsent(bookId) }
    /** On a charger or not, and after how many ms. */
    val ahead = CopyOnWriteArrayList<Pair<Boolean, Long>>()
    override suspend fun ahead(accountKey: String, onCharger: Boolean, after: Long) { ahead += onCharger to after }
    override suspend fun cancelWaitingGentle() { ahead.removeIf { !it.first } }
    override fun cancelAudio() { cancelledAudio++ }
    override fun cancelHourly() { cancelledHourly++ }
    override fun cancelAll() { cancelled++ }
    fun takeDownloads() = downloads.toList().also { downloads.clear() }
}

class FakeVoice : Voices {
    @Volatile var on: String? = null
    val silenced = CopyOnWriteArrayList<String?>()
    /** Runs before each answer. */
    @Volatile var asked: () -> Unit = {}
    var looks = 0
    override fun isOn(itemId: String): Boolean { asked(); return on == itemId }
    override suspend fun silence(itemId: String?) { if (on != null && (itemId == null || on == itemId)) { silenced += on; on = null } }
}

class FakeSounds : Sounds {
    val changed = CopyOnWriteArrayList<String>()
    var wiped = 0
    override suspend fun changed(old: codes.noli.sniffreader.data.local.RecordingEntity) { changed += old.itemId }
    override suspend fun tidy(accountKey: String) {}
    override suspend fun wipe() { wiped++ }
}
