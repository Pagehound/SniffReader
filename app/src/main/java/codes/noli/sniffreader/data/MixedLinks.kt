package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import codes.noli.sniffreader.data.pagehound.bool
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.data.pagehound.str
import codes.noli.sniffreader.domain.isFolderAudio
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A local display choice between two otherwise independent editions. The only shared action
 * is suspending follow for the hosted item. Keep the recording's own row hidden, so undo and
 * sign-out restore its original identity, collections and edits without copying either place.
 * All changes run in the caller's Room transaction.
 */
internal object MixedLinks {
    private fun pref(itemId: String) = "mixed:$itemId"

    fun isMixed(r: RecordingEntity) = r.bookId >= PAGEHOUND_IDS && r.itemId.isFolderAudio ||
        r.bookId in 1 until PAGEHOUND_IDS && hostedAudio(r.itemId) != null

    private fun hostedAudio(itemId: String) = itemId.takeIf { it.startsWith("ph:") }
        ?.substringAfter(':')?.toLongOrNull()?.takeIf { it <= -PAGEHOUND_IDS }

    private fun available(entry: PagehoundEntry): Boolean {
        val server = entry.confirmed
        val visible = entry.json
        return entry.active && server.str("pair").isEmpty() && visible.str("pair").isEmpty() &&
            server.str("generation").isNotEmpty() && visible.str("generation") == server.str("generation") &&
            visible.long("pairRevision") == server.long("pairRevision")
    }

    private fun suspended(entry: PagehoundEntry) = entry.confirmed.str("follow") == "apart" &&
        entry.json.str("follow") == "apart" && entry.confirmed.long("followRevision") > 0 &&
        entry.json.long("followRevision") == entry.confirmed.long("followRevision")

    enum class Result { JOINED, SUSPEND, REFUSED }

    /** A queued or conflicted change is never evidence that Pagehound has stopped following. */
    suspend fun select(db: SniffDb, account: Account, bookId: Long, r: RecordingEntity,
                       request: suspend (PagehoundEntry) -> Unit): Result {
        val binding = account.binding ?: return Result.REFUSED
        val native = db.pagehound()
        val key = account.key
        val id = if (r.itemId.isFolderAudio) bookId else hostedAudio(r.itemId) ?: return Result.REFUSED
        val e = native.byBook(binding, id) ?: return Result.REFUSED
        if (!available(e) || native.journal(binding) != null ||
            native.pending(binding).any { (it.item == e.item || it.other == e.item) && it.kind in setOf("follow", "join", "separate") })
            return Result.REFUSED
        val local = db.library()
        val old = local.book(key, r.bookId) ?: return Result.REFUSED
        if (old.hasText || old.downloadState == DownloadState.GONE) return Result.REFUSED
        if (r.itemId.isFolderAudio) {
            if (bookId < PAGEHOUND_IDS || old.bookId !in (-PAGEHOUND_IDS + 1) until 0L || old.uuid != r.itemId) return Result.REFUSED
        } else if (bookId !in local.folderIds(key) || e.audioId != r.itemId || r.bookId != e.bookId) return Result.REFUSED
        if (!suspended(e)) {
            request(e)
            return Result.SUSPEND
        }
        val marker = buildJsonObject {
            put("binding", binding)
            put("item", e.item)
            put("book", bookId)
            put("alone", r.bookId)
            put("generation", e.confirmed.str("generation"))
            put("pairRevision", e.confirmed.long("pairRevision"))
            put("followRevision", e.confirmed.long("followRevision"))
            if (id < 0) put("text", local.book(key, bookId)?.textMd5.orEmpty())
        }
        native.putLocal(LocalPreferences(key, pref(r.itemId), marker.toString()))
        db.audio().setBook(key, r.itemId, bookId, separated = false)
        db.audio().deleteTie(key, r.itemId)
        if (id < 0) moveHostedMembership(db, key, r.bookId, bookId)
        local.setDownloadState(key, r.bookId, DownloadState.GONE)
        return Result.JOINED
    }

    private suspend fun valid(db: SniffDb, r: RecordingEntity, marker: JsonObject, e: PagehoundEntry): Boolean {
        if (r.separated || !available(e) || !suspended(e) || marker.long("book") != r.bookId ||
            marker.str("binding") != e.binding || marker.str("item") != e.item ||
            marker.str("generation") != e.confirmed.str("generation") ||
            marker.long("pairRevision") != e.confirmed.long("pairRevision") ||
            marker.long("followRevision") != e.confirmed.long("followRevision")) return false
        if (r.itemId.isFolderAudio) return e.bookId == r.bookId
        val book = db.library().book(r.accountKey, r.bookId) ?: return false
        return e.audioId == r.itemId && marker.long("alone") == e.bookId && book.hasText &&
            book.downloadState != DownloadState.GONE && book.textMd5.orEmpty() == marker.str("text")
    }

    suspend fun allowed(db: SniffDb, account: Account, r: RecordingEntity): Boolean {
        val binding = account.binding ?: return false
        if (r.accountKey != account.key || !isMixed(r)) return false
        val native = db.pagehound()
        val marker = native.local(account.key, pref(r.itemId))?.json ?: return false
        val entry = native.entry(binding, marker.str("item")) ?: return false
        val current = db.audio().recording(account.key, r.itemId) ?: return false
        return current.bookId == r.bookId && current.files == r.files && current.analysisRevision == r.analysisRevision &&
            current.audio == DownloadState.READY && entry.confirmed.bool("canDownload") && valid(db, current, marker, entry)
    }

    /** Before each projection, including an empty one at sign-out, release invalid local choices.
     * A shared pair always takes precedence, and can never inherit this device's proof or tie. */
    suspend fun reconcile(db: SniffDb, account: Account, entries: List<PagehoundEntry>): Map<String, Long> {
        val mixed = db.audio().recordings(account.key).filter(::isMixed)
        if (mixed.isEmpty()) return emptyMap()
        val byItem = entries.associateBy { it.item }
        val display = mutableMapOf<String, Long>()
        for (r in mixed) {
            val marker = db.pagehound().local(account.key, pref(r.itemId))?.json ?: continue
            val e = byItem[marker.str("item")]
            if (e == null || account.binding != e.binding || !valid(db, r, marker, e)) detach(db, r)
            else if (e.bookId < 0) display[e.item] = r.bookId
        }
        return display
    }

    suspend fun detach(db: SniffDb, r: RecordingEntity): Long? {
        val key = r.accountKey
        val marker = db.pagehound().local(key, pref(r.itemId))?.json ?: return null
        val id = marker.long("alone")
        val old = db.library().book(key, id) ?: return null
        if (id >= 0 || old.hasText || marker.long("book") != r.bookId) return null
        if (r.itemId.isFolderAudio) {
            if (old.uuid != r.itemId || id <= -PAGEHOUND_IDS) return null
        } else {
            if (hostedAudio(r.itemId) != id) return null
            moveHostedMembership(db, key, r.bookId, id)
        }
        db.audio().setBook(key, r.itemId, id, separated = r.itemId.isFolderAudio)
        db.audio().deleteTie(key, r.itemId)
        db.library().setDownloadState(key, id, DownloadState.ABSENT)
        db.pagehound().removeLocal(key, pref(r.itemId))
        return id
    }

    /** The hosted collection grid is keyed by display book. Only its negative collection IDs move. */
    private suspend fun moveHostedMembership(db: SniffDb, key: String, from: Long, to: Long) {
        for (row in db.audio().collectionsOf(key, from)) if (row.collectionId < 0) {
            db.library().putCollectionBook(row.copy(bookId = to))
            db.library().dropCollectionBook(row.collectionId, from)
        }
    }
}
