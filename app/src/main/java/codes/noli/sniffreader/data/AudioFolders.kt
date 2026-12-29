package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.data.folder.AudioScanner
import codes.noli.sniffreader.data.folder.FolderIssue
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.domain.isFolderAudio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AudioFolderInfo(
    val name: String, val current: Int = 0, val total: Int = 0, val found: Int = 0,
    val skipped: Int = 0, val checked: Long? = null, val issue: FolderIssue? = null,
) {
    val line: SyncLine get() = when {
        current > 0 -> SyncLine.Adding(current, total)
        issue == FolderIssue.PERMISSION -> SyncLine.ChooseFolder
        issue == FolderIssue.UNREADABLE -> SyncLine.FolderUnreadable
        issue == FolderIssue.PARTIAL -> SyncLine.FolderPartly
        checked == null -> SyncLine.Checking
        found == 0 -> SyncLine.FolderEmpty
        else -> SyncLine.UpToDate(checked)
    }
}

/** A scan can outlive an activity. Changing or forgetting the folder interrupts it before retiring its grant. */
internal class AudioFolders(
    private val accounts: AccountStore, private val audio: AudioDao, private val recordings: Recordings,
    private val scanner: AudioScanner?, private val now: () -> Long,
) {
    private val one = Mutex()
    @Volatile private var checking: Job? = null
    private val result = MutableStateFlow<Pair<Tree, AudioFolderInfo>?>(null)
    val info = combine(accounts.audioFolder, result) { tree, state ->
        tree?.let { state?.takeIf { it.first == tree }?.second ?: AudioFolderInfo(tree.name) }
    }

    suspend fun changing(block: suspend () -> Unit) {
        checking?.cancel()
        one.withLock {
            block()
            result.value = null
        }
    }

    fun clear() = scanner?.clear()

    suspend fun check(thorough: Boolean, regranted: String? = null) = withContext(Dispatchers.IO) {
        if (scanner == null) return@withContext
        // A permission check started while Android's picker was open may still be finishing.
        // Queue the shared grant behind that check instead of discarding it as a duplicate.
        if (regranted != null) one.lock() else if (!one.tryLock()) return@withContext
        try {
            coroutineScope {
                checking = coroutineContext.job
                val tree = accounts.audioFolder.first() ?: return@coroutineScope
                if (regranted != null && tree.uri != regranted) return@coroutineScope
                val account = accounts.current() ?: return@coroutineScope
                val last = result.value?.takeIf { it.first == tree }?.second?.checked
                if (regranted == null && !thorough && last != null && now() - last in 0L until 60_000L) return@coroutineScope
                val files = audio.recordings(account.key).filter { it.itemId.isFolderAudio }.map { it.files }
                val start = AudioFolderInfo(tree.name)
                result.value = tree to start
                val scan = try {
                    scanner.scan(tree, files, thorough) { i, total -> result.value = tree to start.copy(current = i, total = total) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { AudioScan(issue = FolderIssue.UNREADABLE) }
                if (accounts.audioFolder.first() != tree || !accounts.isSameLibrary(account)) return@coroutineScope
                val applied = recordings.updateFolder(account, scan, tree)
                result.value = tree to if (applied && scan.current()) start.copy(found = scan.books.size, skipped = scan.skipped, checked = now(), issue = scan.issue)
                    else start.copy(checked = now(), issue = FolderIssue.UNREADABLE)
            }
        } finally { checking = null; one.unlock() }
    }
}
