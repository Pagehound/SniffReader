package codes.noli.sniffreader.data

import androidx.room.withTransaction
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundLibrary
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.account.leadsHome
import codes.noli.sniffreader.data.folder.Folder
import codes.noli.sniffreader.data.folder.FolderLibrary
import codes.noli.sniffreader.data.folder.Opened
import codes.noli.sniffreader.data.account.serverAddresses
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.AudioMetaEntity
import codes.noli.sniffreader.data.local.AuthorLookupEntity
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.seriesUnsent
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.local.SyncMetaEntity
import codes.noli.sniffreader.data.remote.Catalog
import codes.noli.sniffreader.data.remote.CatalogEntry
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.SeriesFeed
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.BookCollection
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.DownloadRules
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Shelves
import codes.noli.sniffreader.domain.sortTitle
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Queues background work. WorkManager in the app, a recorder in tests. */
interface WorkQueue {
    suspend fun download(accountKey: String, bookId: Long)
    /** Returns once it's cancelled, so a download queued right after it starts. */
    suspend fun cancelDownload(accountKey: String, bookId: Long)
    suspend fun push(accountKey: String, bookId: Long)
    /** Sends her changes to collections and books, once there's a network. */
    suspend fun sendChanges(accountKey: String)
    /** Asks Open Library for what the server doesn't know. */
    fun lookUp(accountKey: String)
    // Audiobooks. They have a server of their own, also when her books are in a folder.
    /** Sends where she is in a recording. */
    suspend fun pushListening(accountKey: String, itemId: String)
    fun syncAudio()
    /** Gets the recordings that wait for it, one after the other. */
    suspend fun downloadAudio(accountKey: String)
    fun hourlySync()
    /** Whatever is for the Calibre server. */
    fun cancelBooks()
    /** Looks at the page and the audio of a book, and lets one follow the other. [soon]: right away, not once she has been still for a minute. [here]: it needs no network. */
    suspend fun together(accountKey: String, bookId: Long, soon: Boolean, here: Boolean, itemId: String)
    /** Listens to recordings beforehand, once the battery isn't low, or once it's charged. Not before [after] ms. */
    suspend fun ahead(accountKey: String, onCharger: Boolean, after: Long)
    /** Retire queued battery work when Off is selected. Active analysis observes power directly. */
    suspend fun cancelWaitingGentle()
    /** Everything for the audiobooks. */
    fun cancelAudio()
    fun cancelHourly()
    fun cancelAll()
}

/** The last four are a folder's: it can't be read, only some of it can, it's empty though there were books, or there's no room to look into a new file. */
enum class SyncResult { OK, OFFLINE, SIGN_IN_AGAIN, FAILED, SIGNED_OUT, UNREADABLE, PARTLY, EMPTY, NO_SPACE }

/** What opening a book came to. */
sealed interface OpenFile {
    class Ready(val file: File) : OpenFile
    /** It isn't here, or can't be read right now. */
    data object Missing : OpenFile
    data object NoSpace : OpenFile
}

/** Without a Calibre server there's nothing to get from one or to send to one. Lookups and audiobooks go elsewhere, and stay. */
class ServerAwareQueue(private val queue: WorkQueue, private val hasServer: suspend () -> Boolean) : WorkQueue by queue {
    override suspend fun download(accountKey: String, bookId: Long) { if (hasServer()) queue.download(accountKey, bookId) }
    override suspend fun push(accountKey: String, bookId: Long) { if (hasServer()) queue.push(accountKey, bookId) }
    override suspend fun sendChanges(accountKey: String) { if (hasServer()) queue.sendChanges(accountKey) }
}

/** What the line under "Library" says. */
sealed interface SyncLine {
    data object Checking : SyncLine
    data class Downloading(val current: Int, val total: Int) : SyncLine
    data object Offline : SyncLine
    data object PagehoundFailed : SyncLine
    data object SignInAgain : SyncLine
    data object NoSpace : SyncLine
    data class SomeFailed(val count: Int) : SyncLine
    /** The books are here, but the server didn't say where she is in all of them. */
    data object PlacesMissing : SyncLine
    data class UpToDate(val at: Long) : SyncLine
    data object NotYet : SyncLine

    // A folder's own.
    data class Adding(val current: Int, val total: Int) : SyncLine
    data object ChooseFolder : SyncLine
    data object FolderUnreadable : SyncLine
    data object FolderPartly : SyncLine
    /** No books in it, though there were some. */
    data object FolderEmpty : SyncLine
}

/** Reconnecting keeps the library binding but starts a new login. */
internal data class HostedIssue(val login: String, val result: SyncResult)

internal fun Session.SignedIn.syncLine(local: SyncLine, issue: HostedIssue?): SyncLine = when {
    pagehoundExpired -> SyncLine.SignInAgain
    issue == null || issue.login != pagehoundLogin -> local
    issue.result == SyncResult.SIGN_IN_AGAIN -> SyncLine.SignInAgain
    local == SyncLine.Checking || local == SyncLine.ChooseFolder || local == SyncLine.NoSpace || local is SyncLine.Adding -> local
    issue.result == SyncResult.OFFLINE -> SyncLine.Offline
    issue.result == SyncResult.FAILED -> SyncLine.PagehoundFailed
    else -> local
}

/** Null [books] means they're still loading from the database. */
data class Library(val books: List<LibraryBook>?, val seriesSortNames: Map<Long, String>, val line: SyncLine, val lastSuccessAt: Long?, val lastResult: String?,
    val collections: List<BookCollection> = emptyList(),
    /** She changed something the server doesn't have yet. */
    val unsent: Boolean = false,
    /** The file of a photo, by the author's name. */
    val photos: Map<String, String> = emptyMap(),
    /** The files in her folder that couldn't be read, by path. */
    val unreadable: List<String> = emptyList(),
    val audio: AudioLine = AudioLine(),
    /** She only listens. Then [line] is about the audiobooks' server. */
    val audioOnly: Boolean = false,
    val copies: ShelfCopies = ShelfCopies(),
    val binding: String? = null,
) {
    val titles by lazy { copies.titles(books.orEmpty()) }
    fun titleFor(id: Long) = titles.firstOrNull { it.bookId == (copies.parent[id] ?: id) }
}

/** How the Audiobookshelf server is doing. Home's line never speaks of it. */
data class AudioLine(val lastSuccessAt: Long? = null, val lastResult: String? = null,
    /** So many places it doesn't have yet. */
    val unsent: Int = 0)

class LibraryRepository(
    private val db: SniffDb,
    private val dao: LibraryDao,
    private val cwa: CwaClient,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
    private val covers: Covers,
    private val downloader: Downloader,
    private val progress: ProgressSync,
    private val collections: Collections,
    private val details: Details,
    private val lookups: Lookups,
    private val work: WorkQueue,
    private val settings: SettingsStore,
    private val folder: Folder,
    private val folderLibrary: FolderLibrary,
    private val recordings: Recordings,
    private val absAccounts: AbsAccountStore,
    private val audio: AudioDao,
    private val online: Flow<Boolean> = flowOf(true),
    scanner: codes.noli.sniffreader.data.folder.AudioScanner? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    var native: PagehoundLibrary? = null
    private val syncing = Mutex()
    private val switching = Mutex()
    private val cards = AudioFolders(accounts, audio, recordings, scanner, now)
    val audioFolder = cards.info
    private suspend fun hasAudio() = absAccounts.current() != null || accounts.audioFolder.first() != null
    private suspend fun release(uri: String) {
        if (accounts.current()?.tree?.uri != uri && accounts.audioFolder.first()?.uri != uri) folder.letGo(uri)
    }

    suspend fun checkAudioFolder(thorough: Boolean = false, regranted: String? = null) {
        if (regranted != null && accounts.audioFolder.first()?.uri != regranted) return
        finishSignOuts()
        cards.check(thorough, regranted)
    }

    suspend fun useAudioFolder(uri: String): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        switching.withLock {
            finishCleanup()
            val name = folder.keep(uri) ?: return@withLock false
            val previous = accounts.audioFolder.first()
            if (!accounts.nativeOnly && accounts.current() == null) erase()
            cards.changing {
                if (previous != null && previous.uri != uri) recordings.suspendFolder()
                accounts.chooseAudio(uri, name)
                if (accounts.current()?.tree?.uri == uri) lastAttemptAt = 0
                previous?.let { release(it.uri) }
            }
            true
        }
    }

    suspend fun removeAudioFolder() = withContext(Dispatchers.IO + NonCancellable) {
        switching.withLock {
            finishCleanup()
            if (accounts.audioFolder.first() != null) cards.changing {
                if (accounts.nativeOnly) recordings.removeFolder()
                accounts.forgetAudioFolder()
                cleanAudioFolder()
            }
        }
    }

    private suspend fun cleanAudioFolder() {
        val uri = accounts.retiringAudioFolder() ?: return
        if (accounts.current() == null && !accounts.nativeOnly) erase() else {
            if (!accounts.nativeOnly) recordings.removeFolder()
            cards.clear()
        }
        release(uri)
        accounts.audioFolderCleaned()
    }
    /** Her choice and its queued download change together. Held only for a moment, so her tap never waits for a sync. */
    private val choosing = Mutex()
    private val activity = MutableStateFlow(Activity.IDLE)
    private val hostedIssue = MutableStateFlow<HostedIssue?>(null)
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var attempts = 0

    private enum class Activity { IDLE, CHECKING, OFFLINE }
    private class NoLongerSignedIn : Exception()
    private class More(val unsent: Int, val photos: List<AuthorLookupEntity>, val audio: AudioMetaEntity?, val listening: Int)

    @OptIn(ExperimentalCoroutinesApi::class)
    val library: Flow<Library> = accounts.session.flatMapLatest { session ->
        val s = session as? Session.SignedIn ?: return@flatMapLatest flowOf(Library(null, emptyMap(), SyncLine.NotYet, null, null))
        val key = s.account.key
        var batch = 0
        val aliases = s.account.binding?.let { binding ->
            db.pagehound().observeCopyAliases(binding).map { EditionAliases.from(it) }.distinctUntilChanged()
        } ?: flowOf(EditionAliases())
        val shelf = combine(dao.observeLibrary(key), aliases, ::Pair)
        combine(shelf, combine(dao.observeSeries(key), dao.observeCollections(key), combine(dao.observeUnsent(key), dao.observePhotos(key), audio.observeMeta(key), audio.observeUnsent(key), ::More), ::Triple), dao.observeMeta(key), activity, online) { (rows, links), (series, inCollections, more), meta, act, connected ->
            val waiting = rows.count { it.book.downloadState == DownloadState.WAITING }
            val failed = rows.count { it.book.downloadState == DownloadState.FAILED }
            // Its saved place is unknown, so the book on Home may be the wrong one.
            val placeless = rows.count { it.book.downloadState == DownloadState.READY && it.hydrated != true }
            batch = if (waiting == 0) 0 else maxOf(batch, waiting)
            val line = when {
                s.expired -> SyncLine.SignInAgain
                act == Activity.OFFLINE || waiting > 0 && !connected -> SyncLine.Offline
                waiting > 0 && !files.hasSpace() -> SyncLine.NoSpace
                waiting > 0 -> SyncLine.Downloading(batch - waiting + 1, batch)
                act == Activity.CHECKING -> SyncLine.Checking
                failed > 0 -> SyncLine.SomeFailed(failed)
                placeless > 0 -> SyncLine.PlacesMissing
                meta?.lastSuccessAt != null -> SyncLine.UpToDate(meta.lastSuccessAt)
                else -> SyncLine.NotYet
            }
            val names = inCollections.filter { it.bookId != null }.groupBy({ it.bookId!! }, { it.name })
            val books = libraryBooks(rows, series, reachable = connected && more.audio?.lastResult == SyncResult.OK.name).map { b -> names[b.bookId]?.let { b.copy(collections = it) } ?: b }
            val byId = books.associateBy { it.bookId }
            val shelves = inCollections.groupBy { it.id }.map { (id, own) ->
                BookCollection(id, own.first().name, own.first().shared, own.mapNotNull { byId[it.bookId] }.sortedWith(Shelves.inShelf))
            }.sortedBy { it.name.lowercase() }
            Library(books, series.associate { it.seriesId to it.sortName }, line, meta?.lastSuccessAt, meta?.lastResult, shelves, more.unsent > 0, more.photos.associate { it.name to it.photo!! },
                audio = AudioLine(more.audio?.lastSuccessAt, more.audio?.lastResult, more.listening), copies = shelfCopies(books, rows, links), binding = s.account.binding)
        }.let { all -> s.account.tree?.let { tree -> all.forFolder(s, tree) } ?: if (s.account.hasBooks) all else all.forAudio() }
            .combine(hostedIssue) { library, issue -> library.copy(line = s.syncLine(library.line, issue)) }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** The same library, with a folder's own words for how it's doing. Nothing in it can be unsent. */
    private fun Flow<Library>.forFolder(s: Session.SignedIn, tree: Tree): Flow<Library> =
        combine(this, activity, folderLibrary.adding, dao.observeRefused(s.account.key, tree.uri)) { l, act, adding, refused ->
            val line = when {
                s.expired -> SyncLine.ChooseFolder
                adding != null -> SyncLine.Adding(adding.current, adding.total)
                act == Activity.CHECKING -> SyncLine.Checking
                act == Activity.OFFLINE -> if (files.hasSpace()) SyncLine.FolderUnreadable else SyncLine.NoSpace // Something unexpected.
                l.lastResult == SyncResult.UNREADABLE.name -> SyncLine.FolderUnreadable
                l.lastResult == SyncResult.PARTLY.name -> SyncLine.FolderPartly
                l.lastResult == SyncResult.EMPTY.name -> SyncLine.FolderEmpty
                l.lastResult == SyncResult.NO_SPACE.name -> SyncLine.NoSpace
                l.lastSuccessAt != null -> SyncLine.UpToDate(l.lastSuccessAt)
                else -> SyncLine.NotYet
            }
            l.copy(line = line, unsent = false, unreadable = refused)
        }

    /** With only audiobooks, use the server if connected, otherwise the folder check. */
    private fun Flow<Library>.forAudio(): Flow<Library> = combine(this, activity, absAccounts.session, audioFolder) { l, act, her, card ->
        val line = when {
            her == null && card != null -> card.line
            her?.refused == true -> SyncLine.SignInAgain
            act == Activity.CHECKING -> SyncLine.Checking
            act == Activity.OFFLINE -> SyncLine.Offline
            l.audio.lastSuccessAt != null -> SyncLine.UpToDate(l.audio.lastSuccessAt)
            else -> SyncLine.NotYet
        }
        l.copy(line = line, unsent = false, audioOnly = true, lastSuccessAt = if (her == null) card?.checked else l.audio.lastSuccessAt, lastResult = l.audio.lastResult)
    }

    // ---- account ----

    /**
     * Her books are in a folder. Another folder keeps everything she did; coming from a server starts afresh. False, and
     * nothing changes, when Android doesn't let us keep the permission. A check has to follow: [syncIfStale] waits for one
     * that's running, which stops by itself.
     */
    suspend fun useFolder(tree: String): Boolean = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            switching.withLock {
                finishCleanup()
                val name = folder.keep(tree) ?: return@withLock false
                val old = accounts.current()
                if (!accounts.nativeOnly && old?.isFolder != true) makeWayForBooks(old)
                folderLibrary.choose { accounts.useFolder(tree, name) }
                lastAttemptAt = 0
                old?.tree?.let { release(it.uri) }
                if (absAccounts.current() == null) work.cancelHourly()
                SrLog.i("account", "a folder was chosen")
                true
            }
        }
    }

    /** Checks the account, then replaces whatever was signed in. Throws [ServerException]; nothing changes then. */
    suspend fun signIn(server: String, username: String, password: String) = withContext(Dispatchers.IO) {
        check(!accounts.nativeOnly)
        val candidate = find(serverAddresses(server), username.trim(), password)
        // Not cancellable from here: half a switch is worse than a finished one.
        withContext(NonCancellable) {
            switching.withLock {
                finishCleanup()
                val old = accounts.current()
                if (old?.source != candidate.source) makeWayForBooks(old)
                accounts.save(candidate.server, candidate.username, candidate.password, candidate.origin)
                old?.tree?.let { release(it.uri) }
                collections.forgetLogin() // The password may be a new one.
            }
            SrLog.i("account", "signed in")
            work.hourlySync()
        }
    }

    /** An address she typed, and the one it told her to type instead. */
    @Volatile private var named: Pair<String, String>? = null

    /** The first address where a server answers. If none does, the first one says why. */
    private suspend fun find(addresses: List<String>, username: String, password: String): Account {
        var why: ServerException.Unreachable? = null
        for (a in addresses) {
            // The second one has no https and wasn't typed that way.
            why?.let { if (!leadsHome(a)) throw ServerException.Unreachable(it.why, onlyHttps = true) }
            val found = try { Account(cwa.entrance(a), username, password, "").also { cwa.check(it) } } catch (e: ServerException.Unreachable) { why = why ?: e; continue }
                catch (e: ServerException.Elsewhere) { named = a to e.address; throw e }
            return sameLibrary(a, found)
        }
        throw why ?: ServerException.BadAnswer("not a server address")
    }

    /**
     * Her server may have moved to https, and to another port or name with it. If the old address itself sends us there,
     * nothing of hers has to go. [asked] is the address that led to [found].
     */
    private suspend fun sameLibrary(asked: String, found: Account): Account {
        val old = accounts.current()?.takeIf { it.hasServer && it.username.equals(found.username, ignoreCase = true) && it.source != found.source } ?: return found
        if (found.server == old.server) return found.copy(origin = old.origin) // It moved some time ago.
        if (!old.server.startsWith("http://") || !found.server.startsWith("https://")) return found
        // What it said a moment ago counts. It might say nothing now, or something else.
        val leadsThere = asked == old.server || named == old.server to found.server ||
            found.server == try { cwa.entrance(old.server) } catch (e: ServerException.Elsewhere) { e.address } catch (_: ServerException) { null }
        return if (leadsThere) found.copy(origin = old.origin ?: old.server) else found
    }

    /** Out of the books. The audiobooks stay, if there are any. */
    suspend fun stopFolder() = withContext(Dispatchers.IO + NonCancellable) {
        switching.withLock {
            val a = accounts.current() ?: return@withLock
            val tree = a.tree ?: return@withLock
            syncing.withLock {
                if (folderLibrary.remove(a)) {
                    folderLibrary.choose { accounts.removeFolder(tree) }
                    release(tree.uri)
                }
            }
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO + NonCancellable) {
        check(!accounts.nativeOnly)
        switching.withLock {
            finishCleanup()
            val tree = accounts.current()?.tree
            if (hasAudio()) eraseBooks() else erase()
            tree?.let { release(it.uri) }
        }
        SrLog.i("account", "signed out")
    }

    /** Checks an Audiobookshelf account, and adds it. Throws [ServerException]; nothing changes then. A [sync] has to follow, or [Recordings.sync]. */
    suspend fun addAudiobooks(server: String, username: String, password: String) = withContext(Dispatchers.IO) {
        check(!accounts.nativeOnly)
        val candidate = recordings.check(server, username, password)
        withContext(NonCancellable) {
            switching.withLock {
                finishCleanup()
                val account = accounts.current()
                val old = absAccounts.current()
                when {
                    account == null -> erase() // Leftovers of a sign-out that was cut short aren't hers.
                    old != null && old.key != candidate.key -> if (account.hasBooks || accounts.audioFolder.first() != null) recordings.signOut() else erase()
                    else -> recordings.clean()
                }
                recordings.save(candidate)
                lastAttemptAt = 0
            }
        }
    }

    suspend fun removeAudiobooks() = withContext(Dispatchers.IO + NonCancellable) {
        check(!accounts.nativeOnly)
        switching.withLock {
        finishCleanup()
        if (accounts.current()?.hasBooks == true || accounts.audioFolder.first() != null) recordings.signOut() else erase()
    } }

    /** Before other books than [old]'s come in. The new account is only saved after this, never over the old one. */
    private suspend fun makeWayForBooks(old: Account?) = when {
        old == null -> erase() // There may still be leftovers from a sign-out that was cut short.
        !hasAudio() -> erase()
        old.hasBooks -> eraseBooks()
        else -> cleanBooks()
    }

    /** The books go and the audiobooks stay. As in [erase], the account goes first. */
    private suspend fun eraseBooks() {
        work.cancelBooks()
        accounts.clearBooks()
        progress.retireAll()
        collections.forgetLogin()
        cleanBooks()
    }

    /** What signing out of the books left behind. Again at the next start, if it was cut short. */
    private suspend fun cleanBooks() {
        if (!accounts.isCleaning()) return
        val key = accounts.current()?.key ?: return
        syncing.withLock {
            // Whatever still works with the books writes under the same key. So it has to be over first.
            collections.atRest { recordings.withoutBooks(key) { collections.forgetServer(key) } }
            files.deleteBooks()
            settings.resetAutoDownload()
            activity.value = Activity.IDLE
            lastAttemptAt = 0
        }
        if (absAccounts.current() != null) work.hourlySync() else work.cancelHourly()
        accounts.cleaned()
        SrLog.i("account", "the books are gone, the audiobooks stay")
    }

    /** A sign-out that was cut short is finished before anything else happens. */
    private suspend fun finishCleanup() {
        if (!accounts.nativeOnly) {
            cleanBooks()
            recordings.clean()
        }
        if (accounts.retiringAudioFolder() != null) cards.changing { cleanAudioFolder() }
    }

    private suspend fun finishSignOuts() {
        if (accounts.isCleaning() || absAccounts.isCleaning() || accounts.retiringAudioFolder() != null) {
            switching.withLock { finishCleanup() }
        }
    }

    /**
     * The account goes first: from then on every worker still running sees that it isn't current any more.
     * Waiting for the sync lock means no sync can write rows after the delete. If the app dies in between,
     * the next sign-in erases the rest.
     */
    private suspend fun erase() {
        work.cancelAll()
        recordings.leave() // The voice stops first, while its account is still there.
        accounts.clear()
        progress.retireAll()
        collections.forgetLogin()
        syncing.withLock {
            db.clearAllTables()
            files.wipeAll()
            cards.clear()
            settings.resetAutoDownload(); settings.resetAutoAudio()
            activity.value = Activity.IDLE
            lastAttemptAt = 0
        }
    }

    // ---- what's on the device ----

    /** The ebook's file, for its words only. It isn't opened by her. Null when it isn't on the device. */
    private suspend fun Account.inFolder(id: Long) =
        isFolder && (!nativeOnly || (id in 1L until PAGEHOUND_IDS && id in dao.folderIds(key)))

    suspend fun textOf(bookId: Long): File? = withContext(Dispatchers.IO) {
        val account = accounts.current()?.takeIf { dao.book(it.key, bookId)?.downloadState == DownloadState.READY } ?: return@withContext null
        if (!account.inFolder(bookId)) files.epub(account, bookId).takeIf { it.exists() } else (folderLibrary.open(account, bookId) as? Opened.Ready)?.file
    }

    /** Paired Read defers recency until it knows whether it is showing the saved page. */
    suspend fun openFile(bookId: Long, deferOpened: Boolean = false): OpenFile = withContext(Dispatchers.IO) {
        val account = accounts.current() ?: return@withContext OpenFile.Missing
        if (dao.book(account.key, bookId)?.downloadState != DownloadState.READY) return@withContext OpenFile.Missing
        val file = if (!account.inFolder(bookId)) files.epub(account, bookId).takeIf { it.exists() } else when (val o = folderLibrary.open(account, bookId)) {
            is Opened.Ready -> o.file
            // The next time she sees Home, it looks what has become of the file.
            Opened.Unreadable -> { lastAttemptAt = 0; null }
            Opened.NoSpace -> return@withContext OpenFile.NoSpace
        }
        if (!deferOpened && (file != null || !account.inFolder(bookId))) noteOpened(account, bookId)
        file?.let { OpenFile.Ready(it) } ?: OpenFile.Missing
    }

    /** Looking at a passage without moving must not make the old saved page newer. */
    internal suspend fun notePairedOpen(book: OpenBook) {
        if (book.listeningPage == null) noteOpened(book.account, book.bookId)
    }

    private suspend fun noteOpened(account: Account, bookId: Long) {
        quietly("book $bookId: opening it wasn't noted") { dao.setOpened(account.key, bookId, now()) }
    }

    /** The reader couldn't make anything of a folder book's copy. */
    suspend fun discardCopy(bookId: Long) { accounts.current()?.takeIf { it.inFolder(bookId) }?.let { folderLibrary.discard(it, bookId) } }

    /** The file is damaged. A new copy is fetched, and her place stays. */
    suspend fun downloadAgain(bookId: Long) = withContext(Dispatchers.IO + NonCancellable) {
        val account = server(bookId) ?: return@withContext
        files.deleteEpub(account, bookId)
        getBook(bookId)
    }

    /** Her place, finished mark and unsent progress all stay. It never comes back by itself. */
    suspend fun removeFromDevice(bookId: Long) = withContext(Dispatchers.IO + NonCancellable) {
        val account = server(bookId) ?: return@withContext
        downloader.fillLastSpineIndex(account.key, bookId)
        choosing.withLock {
            dao.setChoice(account.key, bookId, Choice.REMOVED, DownloadState.ABSENT)
            work.cancelDownload(account.key, bookId)
        }
        downloader.deleteAbsent(account, bookId)
    }

    suspend fun getBook(bookId: Long) = withContext(Dispatchers.IO + NonCancellable) {
        val account = server(bookId) ?: return@withContext
        choosing.withLock {
            dao.setChoice(account.key, bookId, Choice.WANTED, DownloadState.WAITING)
            work.download(account.key, bookId)
        }
    }

    /** After the Automatic downloads setting changed. Books already here are never removed by it. */
    suspend fun applyDownloadSetting() = withContext(Dispatchers.IO) {
        syncing.withLock { server()?.let { account -> queueDownloads(account, dao.books(account.key).filter { it.hasText }.map { it.bookId }.toSet()) } }
    }

    private suspend fun server(bookId: Long? = null): Account? = accounts.current()?.takeIf {
        it.hasServer || it.binding != null && native?.canDownload(bookId) == true
    }

    /** Asks the rules about every book without a file, and queues or leaves out each one. */
    private suspend fun queueDownloads(account: Account, ids: Set<Long>) {
        // One look at the books for both the rules and the changes. If she taps something after it, her tap wins.
        val books = dao.books(account.key).filter { it.hasText && (!account.nativeOnly || it.bookId >= PAGEHOUND_IDS) }
        val facts = dao.downloadFacts(account.key, books)
        val setting = settings.autoDownload()
        for (b in books.filter { it.bookId in ids }) {
            if (!accounts.isCurrent(account)) throw NoLongerSignedIn()
            if (b.downloadState == DownloadState.READY && files.epub(account, b.bookId).exists()) {
                downloader.fillLastSpineIndex(account.key, b.bookId)
                continue
            }
            if (DownloadRules.belongs(facts.first { it.bookId == b.bookId }, facts, setting)) choosing.withLock {
                if (dao.changeDownload(account.key, b.bookId, b.choice, b.downloadState, DownloadState.WAITING) > 0 && files.hasSpace()) work.download(account.key, b.bookId)
            } else {
                if (b.downloadState != DownloadState.ABSENT) choosing.withLock {
                    if (dao.changeDownload(account.key, b.bookId, b.choice, b.downloadState, DownloadState.ABSENT) > 0) work.cancelDownload(account.key, b.bookId)
                }
                // Its download was stopped at the last moment, or the app closed before the file was deleted.
                if (files.epub(account, b.bookId).exists()) downloader.deleteAbsent(account, b.bookId)
            }
        }
    }

    // ---- sync ----

    /** On resume: at most once a minute. Less often for a folder that takes long to list. */
    suspend fun syncIfStale() = syncIf { now() - lastAttemptAt >= maxOf(60_000L, if (isFolder()) folderLibrary.listing.let { if (it > 6_000) it * 10 else 0 } else 0) }

    suspend fun isFolder() = accounts.current()?.isFolder == true
    suspend fun hasBooks() = accounts.current()?.hasBooks == true

    /** When the network comes back. */
    suspend fun retryIfOffline() {
        val seen = attempts
        syncIf {
            val issue = hostedIssue.value
            attempts == seen && (activity.value == Activity.OFFLINE ||
                issue?.result == SyncResult.OFFLINE && issue.login == (accounts.session.first() as? Session.SignedIn)?.pagehoundLogin)
        }
    }

    /** Tapping the line. A second tap while a sync runs does nothing. */
    suspend fun syncNow() {
        if (activity.value == Activity.CHECKING) return
        val seen = attempts
        syncIf(asked = true) { attempts == seen }
    }

    /** Asked again once the lock is ours: another sync may have finished while we waited for it. */
    private suspend fun syncIf(asked: Boolean = false, wanted: suspend () -> Boolean) {
        if (wanted()) withContext(Dispatchers.IO) { finishSignOuts(); syncing.withLock { if (wanted()) syncLocked(asked) } }
    }

    /** Never throws, except when cancelled. */
    suspend fun sync(): SyncResult = withContext(Dispatchers.IO) { finishSignOuts(); syncing.withLock { syncLocked() } }

    /** The periodic worker never opens a removable card. */
    suspend fun syncHosted(binding: String): SyncResult = syncing.withLock { updateHosted(binding) }

    private suspend fun updateHosted(binding: String): SyncResult {
        val session = accounts.session.first() as? Session.SignedIn ?: return SyncResult.SIGNED_OUT
        if (session.account.binding != binding) return SyncResult.SIGNED_OUT
        val login = session.pagehoundLogin ?: return SyncResult.SIGNED_OUT
        val result = native?.sync(binding) ?: return SyncResult.SIGNED_OUT
        hostedIssue.value = when (result) {
            SyncResult.SIGN_IN_AGAIN, SyncResult.OFFLINE, SyncResult.FAILED -> HostedIssue(login, result)
            else -> null
        }
        if (result == SyncResult.OK) {
            server()?.takeIf { it.binding == binding }?.let { a ->
                queueDownloads(a, dao.books(a.key).filter { it.bookId >= PAGEHOUND_IDS }.map { it.bookId }.toSet())
            }
        }
        return result
    }

    /** [asked]: by her, with a tap. */
    private suspend fun syncLocked(asked: Boolean = false): SyncResult {
        val account = accounts.current() ?: return SyncResult.SIGNED_OUT
        val began = now()
        lastAttemptAt = began
        attempts++
        val before = activity.value
        activity.value = Activity.CHECKING
        var after = Activity.OFFLINE
        var result = SyncResult.FAILED
        var folderResult: SyncResult? = null
        try {
            result = when {
                account.nativeOnly -> {
                    if (account.isFolder) folderResult = folderLibrary.check(account, thorough = asked)
                    val remote = account.binding?.let { updateHosted(it) }
                    if (remote != null && remote != SyncResult.OK) remote else folderResult ?: SyncResult.OK
                }
                account.isFolder -> folderLibrary.check(account, thorough = asked)
                account.hasServer -> attempt(account)
                absAccounts.current() != null -> recordings.sync()
                else -> SyncResult.OK
            }
            // Folder work and its saved status depend on the folder check, even when Pagehound is offline.
            val checked = folderResult ?: result
            if ((checked == SyncResult.OK || checked == SyncResult.PARTLY) && lookups.wanted(account)) work.lookUp(account.key)
            if (accounts.isChosen(account)) {
                if (checked == SyncResult.OK) accounts.setWorking(account)
                val meta = dao.meta(account.key) ?: SyncMetaEntity(account.key)
                dao.upsertMeta(meta.copy(lastSuccessAt = if (checked == SyncResult.OK) now() else meta.lastSuccessAt, lastResult = checked.name))
            }
            // Pagehound errors already have their own recovery action, independent of a folder check.
            after = if (account.binding == null && (result == SyncResult.OFFLINE || result == SyncResult.FAILED))
                Activity.OFFLINE else Activity.IDLE
        } catch (e: CancellationException) {
            after = before // Not a failure. The line goes back to what it said, and the next resume may try again.
            lastAttemptAt = 0
            throw e
        } catch (e: Exception) {
            // A full disk, most likely. She keeps the books she has; the next sync tries again.
            SrLog.w("sync", "unexpected failure", e)
            result = SyncResult.FAILED
        } finally {
            // A folder that takes long: the pause begins when it's done. And another folder was chosen meanwhile: that one is next.
            if (account.isFolder && lastAttemptAt == began) lastAttemptAt = if (withContext(NonCancellable) { accounts.isChosen(account) }) now() else 0
            activity.value = after
        }
        if (account.isFolder && after == Activity.IDLE && (folderResult ?: result) == SyncResult.OK)
            quietly("the audiobooks weren't arranged") { recordings.arrange(account) }
        SrLog.i("sync", "finished: $result")
        return result
    }

    private suspend fun attempt(account: Account): SyncResult = try {
        SyncRun(account).run()
        SyncResult.OK
    } catch (e: ServerException.Unauthorized) {
        accounts.setExpired(account)
        SyncResult.SIGN_IN_AGAIN
    } catch (e: ServerException.Unreachable) {
        SrLog.w("sync", e.message.orEmpty())
        SyncResult.OFFLINE
    } catch (e: ServerException) {
        SrLog.w("sync", "failed: ${e.message}")
        SyncResult.FAILED
    } catch (e: NoLongerSignedIn) {
        SyncResult.SIGNED_OUT
    }

    /** One pass over the server. */
    private inner class SyncRun(private val account: Account) {
        /** Set when the connection drops partway. The remaining requests are skipped and the sync counts as offline. */
        @Volatile private var lost: ServerException.Unreachable? = null
        @Volatile private var coversLost = false
        private var ids = emptySet<Long>()

        suspend fun run() {
            progress.saveLeft(account) // Needs no server.
            // 1. Catalog. A failed page throws, so nothing below runs and nothing is deleted.
            val catalog = cwa.catalog(account)
            val before = dao.books(account.key).filter { it.hasText }
            if (catalog.entries.isEmpty() && before.isNotEmpty()) throw ServerException.BadAnswer("an empty library")
            db.withTransaction {
                // Read again inside the transaction: a download may have finished since.
                val rows = dao.books(account.key).associateBy { it.bookId }
                dao.upsertBooks(catalog.entries.map { merge(account, it, rows[it.bookId]) })
            }
            // An open book that's gone from the server stays in the database, but there's nothing left to ask about it.
            ids = catalog.entries.map { it.bookId }.toSet()

            // 2. Series, all or nothing.
            var seriesRead = false
            val started = now()
            step("series unchanged") { saveSeries(account, cwa.series(account)); seriesRead = true }
            readDetails()
            if (seriesRead && lost == null) details.settle(account, started)
            fetchCovers()
            step("finished books unchanged") { importFinished() }
            queueDownloads(account, ids) // 5. Even when the connection just dropped: WorkManager waits for the network.
            hydrate()
            resend()
            delete(catalog, before) // Before the collections: a recording that stays behind keeps its place in them.
            step("collections unchanged", quiet = true) { collections.sync(account) } // 7. After the books, so its books are known.
            // Series only if their lists were read just now, and only books whose number was.
            step("changed details not sent", quiet = true) { sendDetails(account, if (!seriesRead) emptySet() else dao.books(account.key).filter { (it.detailsAt ?: 0) >= started }.map { it.bookId }.toSet()) }
            recordings.arrange(account) // Its ebook may have just come. Needs no server.
            lost?.let { throw it }
        }

        /**
         * Runs one step. Server trouble other than a refused password is logged, and the old data stays. When it's
         * [quiet], losing the connection there doesn't count either: the library is up to date.
         */
        private suspend fun step(otherwise: String, quiet: Boolean = false, block: suspend () -> Unit) {
            if (lost != null) return
            // Signing out waits for the sync, so don't keep it waiting.
            if (!accounts.isCurrent(account)) throw NoLongerSignedIn()
            try {
                block()
            } catch (e: ServerException.Unauthorized) {
                throw e
            } catch (e: ServerException) {
                if (e is ServerException.Unreachable && !quiet) lost = e
                SrLog.w("sync", "$otherwise: ${e.message}")
            }
        }

        /** Four at a time: enough to be quick, gentle on a home server. */
        private suspend fun eachBook(otherwise: String, block: suspend (BookEntity) -> Unit) = coroutineScope {
            val gate = Semaphore(4)
            dao.books(account.key).filter { it.bookId in ids }.map { b ->
                async { gate.withPermit { step("book ${b.bookId}: $otherwise") { block(b) } } }
            }.awaitAll()
        }

        /** 3. Series numbers and tags, for new and moved books, for those she changed, and for every book once a day. */
        private suspend fun readDetails() = eachBook("no details") { b ->
            val at = b.detailsAt
            if (at != null && now() - at < DAY && !b.seriesUnsent) return@eachBook
            try {
                readBook(account, b)
            } finally {
                if (b.epubFile != null) downloader.fillSeriesNumber(account.key, b.bookId, File(b.epubFile))
            }
        }

        private suspend fun fetchCovers() = eachBook("no cover") { b ->
            if (coversLost || !covers.isDue(account, b, now())) return@eachBook
            try {
                covers.fetch(account, b.bookId, b.lastModified, now())
            } catch (e: ServerException.Unreachable) {
                // One bad cover mustn't stop the steps that matter. If the connection is really gone, the next step finds out.
                coversLost = true
                SrLog.w("sync", "book ${b.bookId}: no cover, leaving the rest for later: ${e.message}")
            } catch (e: IOException) {
                SrLog.w("sync", "book ${b.bookId}: cover not saved", e)
            }
        }

        /** 4. Books CWA says she finished. */
        private suspend fun importFinished() {
            // With something unsent, the list may be from before it arrives, so it can't say anything about that book.
            val revisions = dao.states(account.key).associate { it.bookId to if (it.dirty) -1 else it.localRevision }
            for (id in cwa.finishedBookIds(account)) progress.importFinished(account, id, revisions[id] ?: 0)
        }

        /** 6. */
        private suspend fun hydrate() {
            val hydrated = dao.states(account.key).filter { it.hydrated }.map { it.bookId }.toSet()
            eachBook("no progress yet") { b ->
                // Removed books too: what she read before removing one can only be sent after this.
                if (b.partialMd5 != null && b.downloadState != DownloadState.WAITING && b.bookId !in hydrated) progress.hydrate(account, b.bookId)
            }
        }

        /** Progress that never got out, for example because the queued job was lost. */
        private suspend fun resend() {
            for (s in dao.states(account.key)) if (s.dirty && s.conflictServer == null) work.push(account.key, s.bookId)
        }

        /** 9. Only when the whole catalog was read. A book that lost its EPUB on the server isn't gone. */
        private suspend fun delete(catalog: Catalog, before: List<BookEntity>) {
            if (!catalog.complete) return
            for (b in before) {
                if (b.bookId in ids || b.bookId in catalog.skippedIds || b.uuid in catalog.skippedUuids) continue
                if (!accounts.isCurrent(account)) throw NoLongerSignedIn()
                val deleted = recordings.arranged { progress.unlessOpen(account, b.bookId) { recordings.holding(account.key, listOf(b.bookId)) {
                    db.withTransaction {
                        // Its recording becomes a book of its own, unless the voice is reading it: then all of it waits.
                        recordings.partFrom(account.key, b.bookId).also { if (it) { dao.deleteBook(account.key, b.bookId); dao.deleteState(account.key, b.bookId); dao.dropBookLookup(account.key, b.bookId) } }
                    }
                } } }
                if (!deleted) continue
                SrLog.i("sync", "book ${b.bookId} is gone from the server")
                files.deleteBook(account, b.bookId)
            }
        }
    }

    /** What she changed about her collections and books. From its own worker, soon after the change. */
    suspend fun sendChanges(account: Account) {
        unlessStrange("collections") { collections.sync(account) }
        withContext(Dispatchers.IO) {
            syncing.withLock {
                if (!accounts.isCurrent(account)) return@withLock
                // An earlier change may have arrived, and only its answer got lost. A sync has just looked; this hasn't.
                val pending = dao.books(account.key).filter { it.hasText && it.seriesUnsent }.map { it.bookId }.toSet()
                sendDetails(account, unlessStrange("series") { readSeries(account, pending) }.orEmpty())
            }
        }
    }

    /** What the server says about a new series only shows in its lists, so those are read again right away. */
    private suspend fun sendDetails(account: Account, fresh: Set<Long>) {
        readSeries(account, details.send(account, fresh))
    }

    /** An answer that makes no sense holds up its own part only. Null then. */
    private suspend fun <T> unlessStrange(what: String, block: suspend () -> T): T? = try { block() } catch (e: ServerException.BadAnswer) { SrLog.w("changes", "$what: ${e.message}"); null } catch (e: ServerException.BadStatus) { SrLog.w("changes", "$what: ${e.message}"); null }

    /** The series lists, and then these books. Returns the books that could be read. */
    private suspend fun readSeries(account: Account, of: Set<Long>): Set<Long> {
        if (of.isEmpty()) return of
        val started = now()
        saveSeries(account, cwa.series(account))
        val read = dao.books(account.key).filter { b -> b.bookId in of && unlessStrange("book ${b.bookId}") { readBook(account, b) } != null }
        details.settle(account, started)
        return read.map { it.bookId }.toSet()
    }

    private suspend fun readBook(account: Account, b: BookEntity) {
        val d = cwa.details(account, b.uuid)
        val index = if (b.seriesId == null) null else d.seriesIndex ?: b.seriesIndex
        dao.setDetails(account.key, b.bookId, index, d.lastModified, d.tags.joinToString("\n") { it.replace('\n', ' ').trim() }, now())
    }

    private fun merge(account: Account, e: CatalogEntry, old: BookEntity?): BookEntity {
        val base = old ?: BookEntity(account.key, e.bookId, e.uuid, e.title, "", "", null, e.addedAt)
        return base.copy(uuid = e.uuid, title = e.title, sortTitle = sortTitle(e.title), authors = e.authors.joinToString("\n"),
            description = e.description, addedAt = e.addedAt)
    }

    private suspend fun saveSeries(account: Account, feeds: List<SeriesFeed>) {
        val seriesOf = feeds.flatMap { f -> f.bookIds.map { it to f.seriesId } }.toMap()
        db.withTransaction {
            dao.deleteSeries(account.key)
            dao.upsertSeries(feeds.map { SeriesEntity(account.key, it.seriesId, it.name, sortTitle(it.name)) })
            for (b in dao.books(account.key)) if (b.hasText) {
                val id = seriesOf[b.bookId]
                // A changed series makes the number stale too.
                if (id != b.seriesId) dao.upsertBooks(listOf(b.copy(seriesId = id, seriesIndex = null, detailsAt = null)))
            }
            recordings.rejoinSeries(account.key)
        }
    }

    private companion object { const val DAY = 24 * 60 * 60 * 1000L }
}
