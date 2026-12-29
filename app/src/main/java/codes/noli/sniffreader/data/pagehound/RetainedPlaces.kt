package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.SniffDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Revisit the original shelf under its confirmed owner. Never activate or discard a login here. */
class RetainedPlaces internal constructor(
    private val db: SniffDb,
    private val accounts: AccountStore,
    private val client: PagehoundClient,
    private val importer: LegacyImport,
    private val queue: WorkQueue,
    private val lock: Mutex,
    private val catalog: suspend (PagehoundSession) -> PagehoundCatalog,
    private val checkpoint: suspend () -> Unit,
) {
    private suspend fun owner(session: PagehoundSession): Account {
        val account = accounts.current()
        if (account?.legacy != true || account.binding != session.binding || session.expired ||
            !session.allows(client.current()) || !client.canReadLegacy(account.key, session) ||
            db.pagehound().journal(session.binding) != null) throw PagehoundError(401)
        return account
    }

    suspend fun preview(session: PagehoundSession): ImportPlan = withContext(Dispatchers.IO) {
        val account = owner(session)
        val snapshot = lock.withLock { catalog(session) }
        val plan = importer.preview(account, session, snapshot)
        if (owner(session) != account) throw PagehoundError(409)
        // A verified place may have been deliberately deferred. Only copy what she picks this time.
        plan.copy(rows = plan.rows.map {
            if (it.choice == ImportChoice.DEVICE) it.copy(choice = ImportChoice.LATER) else it
        })
    }

    suspend fun confirm(session: PagehoundSession, plan: ImportPlan) = withContext(Dispatchers.IO) {
        lock.withLock {
            val account = owner(session)
            if (plan.imports == 0 || !importer.validate(account, session, catalog(session), plan)) {
                throw PagehoundError(409)
            }
            checkpoint()
            // The live projection must still agree with both the review and the fresh catalog.
            // Importing uses one Room commit, independent of the first-connection journal.
            db.withTransaction {
                if (owner(session) != account) throw PagehoundError(409)
                importer.apply(account, session, plan, linkCopies = false)
            }
            queue.sendChanges(account.key)
        }
    }
}
