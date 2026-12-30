package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.domain.BookCollection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Pagehound stores membership by edition. Room's collection grid needs one row per visible book. */
internal class NativeCollections(private val db: SniffDb, private val client: PagehoundClient) {
    private val native = db.pagehound()
    private val library = db.library()
    lateinit var store: PagehoundStore

    // Never reconstruct confirmed membership or its revision from a collapsed, optimistically edited grid.
    private suspend fun cache(s: PagehoundSession) = native.local(s.binding, "collections")?.json ?: buildJsonObject {}

    suspend fun display(account: Account, s: PagehoundSession): Map<String, Long> {
        val targets = db.audio().recordings(account.key).associate { it.itemId to it.bookId }
        return native.entries(s.binding).associate { e ->
            e.item to if (e.kind == "audio") targets[e.audioId] ?: e.bookId else e.bookId
        }
    }

    suspend fun project(account: Account, s: PagehoundSession, display: Map<String, Long>, rows: List<JsonObject>?) {
        val cache = cache(s)
        val confirmed = rows ?: cache.objects("collections")
        val visible = shelves(confirmed, native.pending(s.binding))
        val prior = cache.obj("ids") ?: buildJsonObject {}
        val confirmedById = cache.objects("collections").associateBy { it.str("id") }
        for (item in prior.keys - visible.keys) drop(account, prior.long(item))
        val ids = mutableMapOf<String, Long>()
        for ((item, shelf) in visible) {
            // Retire a local key as soon as the remote collection goes away, even if its id is later reused.
            val last = confirmedById[item]
            val replaced = last != null && (last.bool("shared") != shelf.shared || last.long("revision") > shelf.revision)
            if (replaced) drop(account, prior.long(item))
            val key = prior.long(item).takeIf { it < 0 && !replaced } ?: (UUID.randomUUID().mostSignificantBits or Long.MIN_VALUE)
            ids[item] = key
            val existing = library.collection(key)
            if (existing != null && (existing.accountKey != account.key || existing.serverId != key)) invalidReply()
            // A negative serverId keeps a hosted shelf out of the legacy unsent count.
            val row = CollectionEntity(key, account.key, shelf.name, key, shelf.name, shared = shelf.shared)
            if (existing == null) library.insertCollection(row)
            else if (existing != row) library.updateCollection(row)
            val books = shelf.members.mapNotNullTo(mutableSetOf(), display::get)
            val old = library.collectionBooks(key).mapTo(mutableSetOf()) { it.bookId }
            for (book in old - books) library.dropCollectionBook(key, book)
            for (book in books - old) library.putCollectionBook(CollectionBookEntity(key, book, Unsent.NONE))
        }
        val next = buildJsonObject {
            put("collections", JsonArray(confirmed))
            put("ids", buildJsonObject { ids.forEach { (item, id) -> put(item, id) } })
        }
        if (cache != next) native.putLocal(LocalPreferences(s.binding, "collections", next.toString()))
    }

    private suspend fun drop(account: Account, key: Long) {
        if (key >= 0 || library.collection(key)?.accountKey != account.key) return
        library.dropCollectionBooks(key)
        library.dropCollection(key)
    }

    suspend fun clear(account: Account, s: PagehoundSession) {
        val ids = cache(s).obj("ids")
        if (ids != null) for (item in ids.keys) drop(account, ids.long(item))
        native.removeLocal(s.binding, "collections")
    }

    suspend fun create(account: Account, s: PagehoundSession, name: String, bookId: Long?) =
        change(account, s, null, "create", name, bookId)

    suspend fun rename(account: Account, s: PagehoundSession, id: Long, name: String) =
        change(account, s, id, "rename", name) != null

    suspend fun delete(account: Account, s: PagehoundSession, id: Long) =
        change(account, s, id, "delete") != null

    suspend fun setBook(account: Account, s: PagehoundSession, id: Long, bookId: Long, inside: Boolean) =
        change(account, s, id, if (inside) "add" else "remove", bookId = bookId) != null

    private suspend fun change(
        account: Account, s: PagehoundSession, key: Long?, action: String,
        name: String? = null, bookId: Long? = null,
    ): Long? = db.catalogEdit(null) {
        if (account.binding != s.binding || !s.allows(client.current()) ||
            native.snapshot(s.binding) == null || native.journal(s.binding) != null) return@catalogEdit null
        val cached = cache(s)
        val pending = native.pending(s.binding)
        val all = shelves(cached.objects("collections"), pending)
        val item = if (key == null) UUID.randomUUID().toString() else {
            val row = library.collection(key) ?: return@catalogEdit null
            if (key >= 0 || row.serverId != key || row.accountKey != account.key || row.shared || row.deleted) return@catalogEdit null
            val ids = cached.obj("ids") ?: return@catalogEdit null
            ids.keys.singleOrNull { ids.long(it) == key } ?: return@catalogEdit null
        }
        val shelf = all[item]
        if (key != null && (shelf == null || shelf.shared)) return@catalogEdit null
        if (pending.any {
                it.kind == "collection" && it.item == item && (it.error != null || it.body.long("base") != shelf?.revision)
            }) return@catalogEdit null
        val tidy = name?.let { BookCollection.tidy(it) }
        if (tidy != null && (tidy.isEmpty() || all.values.any { !it.shared && it.name.equals(tidy, true) })) return@catalogEdit null
        val display = display(account, s)
        val members = if (bookId == null) emptyList() else {
            val book = library.book(account.key, bookId) ?: return@catalogEdit null
            val e = native.byBook(s.binding, bookId) ?: return@catalogEdit null
            if (book.downloadState == DownloadState.GONE || book.uuid != e.item ||
                book.lastModified != e.confirmed.str("generation")) return@catalogEdit null
            val here = shelf?.members?.filter { display[it] == bookId }.orEmpty()
            if ((action == "remove") != here.isNotEmpty()) return@catalogEdit null
            if (action == "remove") here else listOf(e.item)
        }
        suspend fun enqueue(kind: String, member: String? = null) {
            val fields = buildJsonObject {
                put("action", kind)
                put("generation", s.generation.toString())
                if (member != null) put("member", member) else if (tidy != null) put("name", tidy)
            }
            store.enqueue(s.binding, item, "collection", fields, shelf?.revision ?: 0)
        }
        if (action == "create" || bookId == null) enqueue(action)
        for (member in members) enqueue(if (action == "remove") "remove" else "add", member)
        project(account, s, display, null)
        key ?: cache(s).obj("ids")?.long(item)?.takeIf { it < 0 }
    }
}

/** Let a rejected enqueue roll back its whole direct action, including create-and-add. */
internal suspend fun <T> SniffDb.catalogEdit(failed: T, block: suspend () -> T): T =
    try { withTransaction(block) } catch (_: PagehoundError) { failed }

private class NativeCollectionShelf(
    var name: String, val shared: Boolean, val revision: Long,
    val members: MutableSet<String> = linkedSetOf(),
)

private fun shelves(confirmed: List<JsonObject>, pending: List<PagehoundChange>): Map<String, NativeCollectionShelf> {
    val shelves = mutableMapOf<String, NativeCollectionShelf>()
    for (row in confirmed) {
        val items = row["items"] as? JsonArray ?: invalidReply()
        val shared = row["shared"]
        if (items.any { it !is JsonPrimitive || !it.isString || it.content.isBlank() } ||
            shared != JsonPrimitive(true) && shared != JsonPrimitive(false)) invalidReply()
        val shelf = NativeCollectionShelf(row.text("name"), row.bool("shared"), row.integer("revision"), row.strings("items").toMutableSet())
        if (shelves.put(row.text("id"), shelf) != null) invalidReply()
    }
    val held = mutableSetOf<String>()
    for (change in pending) if (change.kind == "collection") {
        if (change.error != null) held.add(change.item)
        if (change.item in held) continue
        val body = change.body
        val shelf = shelves[change.item]
        if (shelf?.shared == true) continue
        when (body.str("action")) {
            "create" -> if (shelf == null) shelves[change.item] = NativeCollectionShelf(body.text("name"), false, 0)
            "rename" -> shelf?.name = body.text("name")
            "delete" -> shelves.remove(change.item)
            "add" -> shelf?.members?.add(body.text("member"))
            "remove" -> shelf?.members?.remove(body.text("member"))
        }
    }
    return shelves
}

/** Keep the exact membership even after the Room grid has grouped a pair. */
internal fun memberships(cache: JsonObject?, pending: List<PagehoundChange>): Map<String, Set<Long>> {
    val ids = cache?.obj("ids") ?: return emptyMap()
    val result = mutableMapOf<String, MutableSet<Long>>()
    for ((key, shelf) in shelves(cache.objects("collections"), pending)) {
        for (item in shelf.members) result.getOrPut(item) { mutableSetOf() }.add(ids.long(key))
    }
    return result
}

/** A receipt must survive a connection loss before the next catalog, including an offline create followed by an add. */
internal suspend fun PagehoundDao.acknowledgeCollection(op: PagehoundChange, receipt: JsonObject) {
    if (op.kind != "collection") return
    val cached = local(op.binding, "collections") ?: return
    val confirmed = cached.json.objects("collections")
    val prior = confirmed.find { it.str("id") == op.item }
    if (prior?.bool("shared") == true || (prior?.long("revision") ?: 0L) != op.body.long("base")) return
    val shelf = shelves(listOfNotNull(prior), listOf(op))[op.item]
    val rows = confirmed.filterNot { it.str("id") == op.item }.toMutableList()
    if (shelf != null) rows.add(buildJsonObject {
        put("id", op.item)
        put("name", shelf.name)
        put("shared", shelf.shared)
        put("revision", receipt.integer("revision"))
        put("items", JsonArray(shelf.members.map { JsonPrimitive(it) }))
    })
    putLocal(cached.copy(data = cached.json.patch { put("collections", JsonArray(rows)) }.toString()))
}
