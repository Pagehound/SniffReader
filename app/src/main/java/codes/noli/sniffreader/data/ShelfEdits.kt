package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.NativeCatalog
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundError
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reserved ids can't fall back to local edits, even after the mapping has gone away. */
internal val Long.needsBinding get() = this <= -PAGEHOUND_IDS || this >= PAGEHOUND_IDS

/** Read the current shelf, apply the tap and append any hosted operation in one Room transaction. */
internal class ShelfEdits(
    private val dao: LibraryDao,
    private val accounts: AccountStore,
    private val queueSend: suspend (String) -> Unit,
) {
    val changing = Mutex()
    private class Hosted(val db: SniffDb, val client: PagehoundClient, val catalog: NativeCatalog)
    private var pagehound: Hosted? = null

    fun native(db: SniffDb, client: PagehoundClient, catalog: NativeCatalog) {
        pagehound = Hosted(db, client, catalog)
    }

    inner class Change(val account: Account) {
        var send = !accounts.nativeOnly
            private set

        /** The catalog checks the live grants, target mapping, generation and outstanding revisions.
         * A non-null result means that a new operation was recorded. */
        suspend fun <T : Any> submit(action: suspend NativeCatalog.(PagehoundSession) -> T?): T? {
            val h = pagehound ?: return null
            val s = h.client.current()?.takeIf { it.binding == account.binding } ?: return null
            if (h.db.pagehound().snapshot(s.binding) == null) return null
            return h.catalog.action(s)?.also { send = true }
        }

        suspend fun modify(action: suspend NativeCatalog.(PagehoundSession) -> Boolean): Boolean =
            submit { s -> action(s).takeIf { it } } ?: false
    }

    suspend fun <T> change(block: suspend Change.() -> T): T? = withContext(Dispatchers.IO + NonCancellable) {
        val account = accounts.current() ?: return@withContext null
        val edit = Change(account)
        var result: T? = null
        try {
            changing.withLock {
                dao.together {
                    if (!accounts.isSameLibrary(account)) return@together
                    result = edit.block()
                    if (accounts.nativeOnly && !accounts.isSameLibrary(account)) throw PagehoundError(409)
                }
            }
        } catch (e: PagehoundError) {
            if (e.code !in listOf(401, 403, 404, 409)) throw e
            return@withContext null
        }
        if (edit.send) queueSend(account.key)
        result
    }
}
