package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.pagehound.NativeCatalog
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.remote.ChangeResult
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.CwaWeb
import codes.noli.sniffreader.data.remote.ServerCollection
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.BookCollection.Companion.tidy
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A private collection belongs to one source. Shared collections are always read-only. */
class Collections(
    private val dao: LibraryDao,
    private val cwa: CwaClient,
    private val web: CwaWeb,
    private val accounts: AccountStore,
    queueSend: suspend (accountKey: String) -> Unit,
) {
    /** One change to the tables at a time. Never held while waiting for the server. */
    private val edits = ShelfEdits(dao, accounts, queueSend)
    private val changing get() = edits.changing
    fun native(db: SniffDb, client: PagehoundClient, catalog: NativeCatalog) = edits.native(db, client, catalog)

    /** One conversation with the server at a time. */
    private val sending = Mutex()

    // ---- what she does ----

    /** From a book, create in its own source and include it atomically. From the shelf, prefer Pagehound. */
    suspend fun create(name: String, bookId: Long? = null): Long? = edits.change {
        val tidy = tidy(name).ifEmpty { return@change null }
        if (bookId?.needsBinding ?: (account.binding != null)) {
            return@change submit { s -> create(account, s, tidy, bookId) }
        }
        if (bookId != null && !visible(account, bookId)) return@change null
        val id = named(account, tidy)?.id ?: dao.insertCollection(CollectionEntity(accountKey = account.key, name = tidy))
        if (bookId != null) membership(account, id, bookId, true)
        id
    }

    suspend fun rename(id: Long, name: String): Boolean = edits.change {
        if (id < 0) return@change modify { s -> rename(account, s, id, name) }
        val c = mine(account, id) ?: return@change false
        val tidy = tidy(name)
        if (tidy.isEmpty() || named(account, tidy).let { it != null && it.id != id }) return@change false
        dao.updateCollection(c.copy(name = tidy))
        true
    } ?: false

    suspend fun delete(id: Long) {
        edits.change {
            if (id < 0) {
                modify { s -> delete(account, s, id) }
                return@change
            }
            val c = mine(account, id) ?: return@change
            if (!account.hasServer) {
                dao.dropCollectionBooks(id)
                dao.dropCollection(id)
            } else dao.updateCollection(c.copy(deleted = true))
        }
    }

    suspend fun setBook(id: Long, bookId: Long, inside: Boolean) {
        edits.change {
            if (id < 0) {
                if (bookId.needsBinding) modify { s -> setBook(account, s, id, bookId, inside) }
            } else if (!bookId.needsBinding && (!accounts.nativeOnly || visible(account, bookId))) {
                membership(account, id, bookId, inside)
            }
        }
    }

    private suspend fun visible(account: Account, bookId: Long) =
        dao.book(account.key, bookId)?.let { it.downloadState != DownloadState.GONE } == true

    private suspend fun membership(account: Account, id: Long, bookId: Long, inside: Boolean) {
        val c = mine(account, id) ?: return
        if (accounts.nativeOnly || bookId < 0) {
            if (inside) dao.putCollectionBook(CollectionBookEntity(id, bookId, Unsent.NONE))
            else dao.dropCollectionBook(id, bookId)
            return
        }
        val now = dao.collectionBook(id, bookId)?.unsent
        // A legacy change whose answer was lost may already be on the server.
        when {
            inside && now != Unsent.NONE -> dao.putCollectionBook(CollectionBookEntity(id, bookId, Unsent.ADD))
            !inside && now != null -> if (c.serverId == null) dao.dropCollectionBook(id, bookId) else dao.putCollectionBook(CollectionBookEntity(id, bookId, Unsent.REMOVE))
        }
    }

    private suspend fun named(account: Account, name: String) = dao.collections(account.key).firstOrNull { it.id > 0 && !it.shared && !it.deleted && it.name.equals(name, ignoreCase = true) }
    private suspend fun mine(account: Account, id: Long) = dao.collection(id)?.takeIf { it.id > 0 && it.accountKey == account.key && !it.shared && !it.deleted }

    /** The account or its password changed. */
    suspend fun forgetLogin() = web.forgetLogin()

    // ---- the server ----

    /** Reads the server's collections, sends what's waiting, and reads again if anything was sent. */
    suspend fun sync(account: Account) {
        if (accounts.nativeOnly || !account.hasServer) return
        sending.withLock {
            read(account)
            if (send(account)) read(account)
        }
    }

    private suspend fun read(account: Account) {
        val server = cwa.collections(account)
        changing.withLock { if (accounts.isCurrent(account)) dao.together { merge(account, server) } }
    }

    private suspend fun merge(account: Account, server: List<ServerCollection>) {
        val local = dao.collections(account.key).toMutableList()
        for (s in server) {
            val known = local.firstOrNull { it.serverId == s.id }
                // Made here and there: one that waits to be created, or whose answer got lost. The two become one.
                ?: local.firstOrNull { it.serverId == null && !s.shared && (it.askedName.equals(s.name, ignoreCase = true) || !it.deleted && it.name.equals(s.name, ignoreCase = true)) }
            if (known == null) { val id = dao.insertCollection(CollectionEntity(accountKey = account.key, name = s.name, serverId = s.id, serverName = s.name, shared = s.shared)); books(id, s); continue }
            local -= known
            // The server gives a deleted collection's number to the next new one. What she wanted for the old one isn't for this one.
            // A name she only typed here proves nothing: another device may have made one with that name.
            val same = known.serverId == null || known.shared == s.shared && s.name in listOf(known.serverName, known.askedName)
            val renamedHere = known.askedName != null || known.serverName != null && known.name != known.serverName
            dao.updateCollection(known.copy(serverId = s.id, serverName = s.name, askedName = null, shared = s.shared,
                name = if (same && renamedHere) known.name else s.name, deleted = same && known.deleted))
            books(known.id, s, forget = !same)
        }
        // Not on the server any more. The ones it never had are still waiting.
        for (gone in local) if (gone.serverId != null || gone.deleted) { dao.dropCollectionBooks(gone.id); dao.dropCollection(gone.id) }
    }

    private suspend fun books(id: Long, s: ServerCollection, forget: Boolean = false) {
        val there = s.bookIds.toSet()
        val here = dao.collectionBooks(id).associate { it.bookId to if (forget) Unsent.NONE else it.unsent }
        for ((bookId, unsent) in here) when {
            bookId < 0 -> if (forget) dao.dropCollectionBook(id, bookId) // Only audio. That the server doesn't list it says nothing.
            bookId in there -> if (unsent != Unsent.REMOVE) dao.putCollectionBook(CollectionBookEntity(id, bookId, Unsent.NONE))
            unsent != Unsent.ADD -> dao.dropCollectionBook(id, bookId)
        }
        for (bookId in there - here.keys) dao.putCollectionBook(CollectionBookEntity(id, bookId, Unsent.NONE))
    }

    /**
     * Right after [read]. Deletes go first and then renames, because they make names free that a new one may need.
     * Whatever the server refuses waits for the next time, and holds up nothing else. True when something was sent.
     */
    private suspend fun send(account: Account): Boolean {
        var sent = false
        /** Null when it wasn't sent, or got an answer we don't know. Without a connection or a web login there's no point in going on. */
        suspend fun ask(what: String, block: suspend () -> ChangeResult): ChangeResult? {
            if (!accounts.isCurrent(account)) return null
            sent = true
            val r = try { block() } catch (e: ServerException.BadAnswer) { SrLog.w("collections", "$what: ${e.message}"); null }
            return r.also { SrLog.i("collections", "$what: $r") }
        }
        suspend fun hers() = dao.collections(account.key).filter { !it.shared }
        suspend fun rename(c: CollectionEntity, to: String) = ask("rename ${c.id}") {
            update(c.id) { it.copy(askedName = to) } // Before asking: the answer may get lost.
            web.renameCollection(account, c.serverId!!, to).also { r ->
                if (r == ChangeResult.DONE) update(c.id) { it.copy(serverName = to, askedName = null) } else update(c.id) { it.copy(askedName = null) }
            }
        }

        val gone = hers().filter { it.deleted && it.serverId != null }
        for (c in gone) ask("delete ${c.id}") { web.deleteCollection(account, c.serverId!!); ChangeResult.DONE }
        // Only the list tells whether it worked. And a new one may get the number of a deleted one, so those have to be gone here first.
        if (gone.isNotEmpty()) read(account)

        val aside = HashSet<Long>()
        while (true) {
            val left = hers().filter { !it.deleted && it.serverId != null && it.name != it.serverName }
            if (left.count { rename(it, it.name) == ChangeResult.DONE } > 0) continue // That may have made a name free for another one.
            // Two that swap names wait for each other. One steps aside for a moment.
            val stuck = left.firstOrNull { c -> c.id !in aside && left.any { it.serverName.equals(c.name, true) && it.id != c.id } && left.any { it.name.equals(c.serverName, true) && it.id != c.id } } ?: break
            aside += stuck.id
            if (rename(stuck, "${stuck.name} ${stuck.id}") != ChangeResult.DONE) break
        }
        for (c in hers()) if (!c.deleted && c.serverId == null) ask("create ${c.id}") {
            update(c.id) { it.copy(askedName = c.name) }
            // "Already exists", though it wasn't there a moment ago: ours, asked for twice. Reading again finds it by name.
            val id = web.createCollection(account, c.name) ?: return@ask ChangeResult.REFUSED
            update(c.id) { it.copy(serverId = id, serverName = c.name, askedName = null) } // Before the books are sent.
            ChangeResult.DONE
        }
        for (c in hers()) if (!c.deleted && c.serverId != null) for (b in dao.collectionBooks(c.id)) if (b.bookId > 0) when (b.unsent) {
            Unsent.NONE -> {}
            Unsent.ADD -> ask("add ${b.bookId} to ${c.id}") { web.addToCollection(account, c.serverId, b.bookId).also { if (it != ChangeResult.REFUSED) added(b, it) } }
            Unsent.REMOVE -> ask("take ${b.bookId} from ${c.id}") { web.removeFromCollection(account, c.serverId, b.bookId).also { if (it != ChangeResult.REFUSED) removed(b) } }
        }
        return sent
    }

    /** The books' server is gone, and with it every number it gave. Hers stay if an audiobook is in them. Call in a transaction, [atRest]. */
    internal suspend fun forgetServer(accountKey: String) {
        if (accounts.nativeOnly) return
        for (c in dao.collections(accountKey)) {
            val stays = !c.shared && !c.deleted && dao.collectionBooks(c.id).any { it.unsent != Unsent.REMOVE }
            if (stays) { dao.updateCollection(c.copy(serverId = null, serverName = null, askedName = null)); for (b in dao.collectionBooks(c.id)) dao.putCollectionBook(b.copy(unsent = Unsent.NONE)) }
            else { dao.dropCollectionBooks(c.id); dao.dropCollection(c.id) }
        }
    }

    /** Waits until nothing is being sent any more, and keeps it that way: an answer that comes late would write the old server's numbers. */
    suspend fun <T> atRest(block: suspend () -> T): T = sending.withLock { changing.withLock { block() } }

    private suspend fun update(id: Long, how: (CollectionEntity) -> CollectionEntity) = changing.withLock { dao.collection(id)?.let { dao.updateCollection(how(it)) } }

    /** She may have changed her mind while the server was being told. Then the opposite has to be sent. */
    private suspend fun added(b: CollectionBookEntity, r: ChangeResult) = changing.withLock {
        val now = dao.collectionBook(b.collectionId, b.bookId)?.unsent
        when {
            r == ChangeResult.GONE -> dao.dropCollectionBook(b.collectionId, b.bookId) // The book isn't in the library any more.
            now == Unsent.ADD -> dao.putCollectionBook(b.copy(unsent = Unsent.NONE))
        }
    }

    private suspend fun removed(b: CollectionBookEntity) = changing.withLock {
        if (dao.collectionBook(b.collectionId, b.bookId)?.unsent == Unsent.REMOVE) dao.dropCollectionBook(b.collectionId, b.bookId)
    }
}
