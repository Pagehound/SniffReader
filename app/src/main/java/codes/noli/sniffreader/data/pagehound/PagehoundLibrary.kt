package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.listen.AudioStore
import codes.noli.sniffreader.listen.Voice
import codes.noli.sniffreader.log.SrLog
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ConnectionReview(val session: PagehoundSession, val plan: ImportPlan?)

/** Serializes binding changes with sync. No partial catalog or preview may reach the live shelf. */
class PagehoundLibrary(
    private val db: SniffDb,
    private val accounts: AccountStore,
    private val client: PagehoundClient,
    private val store: PagehoundStore,
    private val catalog: NativeCatalog,
    private val importer: LegacyImport,
    private val positions: NativePositions,
    private val sounds: AudioStore,
    private val voice: Voice,
    private val queue: WorkQueue,
    private val queueMaps: suspend () -> Unit,
) {
    private val dao = db.pagehound()
    private val lock = Mutex()
    private val checked = MutableStateFlow<Long?>(null)
    val lastSync: Flow<Long?> get() = checked
    /** After the lock is free again, so signing out never waits for what this begins. */
    var synced: () -> Unit = {}
    // A full walk can expire between pages while an analysis advances. Fetch current
    // changes from the last committed catalog for both comparison and confirmation.
    val retainedPlaces = RetainedPlaces(db, accounts, client, importer, queue, lock, store::catalog) {
        voice.silence()
        positions.endAlong()
    }

    suspend fun preview(server: String, username: String, password: String): ConnectionReview =
        withContext(Dispatchers.IO) {
            val s = client.signIn(server, username, password)
            try {
                val a = accounts.current()
                val plan = if (a?.legacy == true && a.binding == null) {
                    importer.preview(a, s, client.catalog(s))
                } else null
                ConnectionReview(s, plan)
            } catch (e: Throwable) {
                client.discard(s)
                throw e
            }
        }

    suspend fun discard(review: ConnectionReview) = client.discard(review.session)

    suspend fun connect(review: ConnectionReview) = withContext(Dispatchers.IO) {
        lock.withLock {
            val (s, plan) = review
            val before = accounts.current()
            val first = client.current() == null
            if (first && before?.legacy == true && plan == null) throw PagehoundError(409)
            voice.silence()
            positions.endAlong()
            val snapshot = client.catalog(s)
            if (plan != null && (before == null || !first || !importer.validate(before, s, snapshot, plan))) {
                throw PagehoundError(409, "A saved place changed. Sign in again to review the latest places.")
            }
            withContext(NonCancellable) {
                if (first) dao.putJournal(PagehoundJournal(s.binding, CONNECTING, plan?.encode().orEmpty()))
                try {
                    client.activate(s)
                    val a = account(s)
                    install(a, s, snapshot, plan)
                    finishActivation(s)
                    sounds.tidy(a.key)
                } catch (e: Exception) {
                    // Until the Room commit, absolutely no new writing or automatic follow is allowed.
                    if (first && dao.journal(s.binding)?.stage == CONNECTING) {
                        client.signOut(s)
                        dao.removeJournal(s.binding)
                    }
                    throw e
                }
            }
        }
    }

    private suspend fun account(s: PagehoundSession): Account =
        accounts.current()?.takeIf { it.binding == s.binding } ?: throw PagehoundError(401)

    private suspend fun finishActivation(s: PagehoundSession) {
        accounts.retireLogins()
        dao.removeJournal(s.binding)
        queue.hourlySync()
        queue.sendChanges(account(s).key)
    }

    /** An interrupted activation before the projection commit returns to the unmodified offline shelf.
     * After commit, the outbox and its operation IDs already exist and must never be rebuilt. */
    suspend fun recover() = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = client.current()
            for (j in dao.journals()) {
                if (s?.binding != j.binding) {
                    dao.removeJournal(j.binding)
                    continue
                }
                when (j.stage) {
                    CONNECTING -> { client.signOut(s); dao.removeJournal(j.binding) }
                    COMMITTED -> finishActivation(s)
                    REMOVING -> purge(account(s), s)
                }
            }
            checked.value = client.current()?.let { dao.snapshot(it.binding)?.checkedAt }
            accounts.retireLogins()
        }
    }

    private suspend fun install(a: Account, s: PagehoundSession, snapshot: PagehoundCatalog, plan: ImportPlan?) {
        val current = snapshot.account ?: s
        val playing = voice.now.value?.itemId
        if (playing?.startsWith("ph:") == true) {
            val old = dao.entries(s.binding).find { it.audioId == playing }
            val incoming = snapshot.items.find { it.str("id") == old?.item }
            if (old == null || incoming == null ||
                old.confirmed.bool("canDownload") && (!current.download || "canDownload" in incoming && !incoming.bool("canDownload")) ||
                listOf("generation", "pair", "pairRevision").any { incoming[it] != old.confirmed[it] }) {
                voice.silence(playing)
                positions.endAlong()
            }
        }
        db.withTransaction {
            if (!s.allows(client.current()) || !accounts.isSameLibrary(a)) throw PagehoundError(401)
            store.install(current, snapshot) { catalog.project(a, current, it, snapshot.collections) }
            if (plan != null) importer.apply(a, current, plan)
            if (dao.journal(s.binding)?.stage == CONNECTING) {
                dao.putJournal(PagehoundJournal(s.binding, COMMITTED, ""))
            }
        }
        checked.value = dao.snapshot(s.binding)?.checkedAt
    }

    suspend fun sync(binding: String): SyncResult = withContext(Dispatchers.IO) {
        val result = lock.withLock {
            val s = client.current()?.takeIf { it.binding == binding } ?: return@withLock SyncResult.SIGNED_OUT
            if (s.expired) return@withLock SyncResult.SIGN_IN_AGAIN
            if (dao.journal(binding) != null) return@withLock SyncResult.PARTLY
            try {
                val a = account(s)
                val active = client.negotiate(s) ?: run {
                    SrLog.i("pagehound", "Library upgrade requires sign-in (403)")
                    return@withLock SyncResult.SIGN_IN_AGAIN
                }
                // Reauthorize queued actions before sending them, even after an offline audience change.
                suspend fun reconcile(): PagehoundSession {
                    val snapshot = store.catalog(active)
                    install(a, active, snapshot, null)
                    sounds.tidy(a.key)
                    return snapshot.account ?: active
                }
                var latest = reconcile()
                if (dao.pending(binding).any { it.error == null }) {
                    store.flush(latest)
                    latest = reconcile()
                }
                catalog.refreshArt(a, latest)
                if (latest.download) queueMaps()
                SyncResult.OK
            } catch (e: CancellationException) {
                throw e
            } catch (e: PagehoundError) {
                SrLog.w("pagehound", "Library sync failed (${e.code})")
                if (e.code == 401) SyncResult.SIGN_IN_AGAIN else SyncResult.FAILED
            } catch (_: IOException) {
                SyncResult.OFFLINE
            } catch (e: Exception) {
                SrLog.w("pagehound", "could not update library", e)
                SyncResult.FAILED
            }
        }
        if (result == SyncResult.OK) synced()
        result
    }

    internal suspend fun removePreviousEpub(account: Account, shown: BookEntity): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val progress = positions.reader ?: return@withLock false
                try {
                    progress.unlessOpen(account, shown.bookId) {
                        accounts.isCurrent(account) && withContext(NonCancellable) {
                            importer.removePreviousEpub(account, shown)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
        }

    suspend fun canDownload(bookId: Long? = null): Boolean {
        val s = client.current()?.takeIf { it.download && !it.expired } ?: return false
        return bookId == null || bookId >= PAGEHOUND_IDS && dao.byBook(s.binding, bookId)?.json?.bool("canDownload") == true
    }

    /** Ratings, pair preferences and job controls apply to the exact edition on the screen. */
    suspend fun change(
        bookId: Long, audio: Boolean, kind: String, fields: JsonObject, shown: SharedPair? = null,
    ): Boolean {
        val a = accounts.current() ?: return false
        val recording = if (audio) db.audio().recordingOf(a.key, bookId) ?: return false else null
        val id = recording?.itemId?.removePrefix("ph:")?.toLongOrNull() ?: bookId
        val hosted = if (audio) recording!!.itemId.startsWith("ph:") else bookId >= PAGEHOUND_IDS
        if (!hosted) {
            if (kind !in setOf("rating", "follow", "bookmark", "unbookmark")) return false
            store.local(a.key, recording?.itemId ?: "ebook:$bookId", kind, fields)
            return true
        }
        val s = client.current()?.takeIf { it.binding == a.binding } ?: return false
        if (kind in setOf("join", "separate")) {
            voice.silence()
            positions.endAlong()
        }
        val saved = db.withTransaction {
            if (!accounts.isSameLibrary(a) || dao.journal(s.binding) != null) return@withTransaction false
            val entry = dao.byBook(s.binding, id) ?: return@withTransaction false
            if (kind == "analysis" || kind == "separate") {
                if (s.expired || shown == null || !shown.current(dao, entry)) return@withTransaction false
                if (kind == "separate") {
                    if ((!shown.personal && (!s.manage || !shown.canManage)) || fields.str("other") != shown.audio) return@withTransaction false
                } else {
                    if (fields.str("job") != shown.job) return@withTransaction false
                    val manage = s.analyze && shown.canAnalyze
                    val allowed = when (fields.str("action")) {
                        "cancel" -> shown.job.isNotBlank() && shown.state in cancellableStates && (shown.canCancel ?: manage)
                        "start", "again" -> manage || !shown.personal
                        else -> manage
                    }
                    if (!allowed) return@withTransaction false
                }
            }
            if (kind == "join") {
                val mate = dao.entry(s.binding, fields.str("other")) ?: return@withTransaction false
                if ("otherBase" in fields && fields.long("otherBase") != mate.json.long("pairRevision") ||
                    "otherGeneration" in fields && fields.str("otherGeneration") != mate.json.str("generation")) return@withTransaction false
                if (s.expired || fields.long("audienceRevision") != entry.json.long("audienceRevision") ||
                    fields.long("otherAudienceRevision") != mate.json.long("audienceRevision")) return@withTransaction false
                if (entry.json.str("visibility") != "private" && mate.json.str("visibility") != "private" &&
                    (!s.manage || !entry.json.bool("canManage") || !mate.json.bool("canManage"))) return@withTransaction false
            }
            if ("generation" in fields && fields.str("generation") != entry.json.str("generation")) return@withTransaction false
            if ("pairRevision" in fields && fields.long("pairRevision") != entry.json.long("pairRevision")) return@withTransaction false
            store.enqueue(s.binding, entry.item, kind, fields, base = shown?.jobRevision.takeIf { kind == "analysis" })
            if (kind in setOf("join", "separate", "metadata")) catalog.reproject(a, s)
            true
        }
        if (saved) queue.sendChanges(a.key)
        return saved
    }

    /** A review decision cannot overwrite a newer candidate received while the sheet was open. */
    suspend fun resolve(edit: PagehoundChange, shown: JsonObject?, here: Boolean) {
        val s = client.current()?.takeIf { it.binding == edit.binding } ?: throw PagehoundError(401)
        val a = account(s)
        db.withTransaction {
            if (dao.change(edit.binding, edit.id) != edit || dao.entry(edit.binding, edit.item)?.confirmed != shown ||
                dao.journal(s.binding) != null) throw PagehoundError(409)
            store.resolve(s.binding, edit.id, here)
            if (edit.kind in setOf("collection", "metadata", "join", "separate")) catalog.reproject(a, s)
            if (edit.kind == "import") dao.entry(s.binding, edit.item)?.let { positions.merge(a, s, it) }
            if (edit.kind == "progress") for (item in edit.targets)
                dao.entry(s.binding, item)?.let { positions.merge(a, s, it) }
        }
    }

    suspend fun finishPreference(markRead: Boolean) {
        val s = client.current() ?: return
        store.enqueue(s.binding, s.userId, "finishPreference", buildJsonObject { put("markRead", markRead) }, s.finishRevision)
        queue.sendChanges(account(s).key)
    }

    suspend fun signOut(discard: Boolean): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            val s = client.current() ?: return@withLock true
            voice.silence()
            positions.endAlong()
            val ready = db.withTransaction {
                if (!discard && dao.pending(s.binding).isNotEmpty()) return@withTransaction false
                dao.putJournal(PagehoundJournal(s.binding, REMOVING, ""))
                true
            }
            if (!ready) return@withLock false
            purge(account(s), s)
            true
        }
    }

    private suspend fun purge(a: Account, s: PagehoundSession) {
        queue.cancelBooks()
        queue.cancelAudio()
        queue.cancelHourly()
        sounds.clearNative(s.binding)
        db.withTransaction {
            catalog.clear(a, s)
            store.clear(s.binding)
        }
        client.signOut(s)
        accounts.retireLogins()
        checked.value = null
        dao.removeJournal(s.binding)
    }

    private companion object {
        const val CONNECTING = "connecting"
        const val COMMITTED = "committed"
        const val REMOVING = "removing"
    }
}
