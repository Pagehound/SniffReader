package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.KeyedMutex
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Shape
import codes.noli.sniffreader.domain.Sound
import codes.noli.sniffreader.domain.WaveformRef
import codes.noli.sniffreader.domain.Waveforms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * How loud each recording is, as measured by the server. One file per recording and version, and the same check for
 * what's read from it as for a reply. Without one there's an even line, so nothing here is ever reported.
 */
class NativeWaveforms(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
) : Waveforms {
    companion object {
        private const val LIMIT = 1024L * 1024L
        private val GENERATION = Regex("[0-9a-f]{64}")

        /** Null until the server has measured it, and always on an older one. */
        fun ref(itemId: String, edition: JsonObject, online: Boolean = true, synced: Long? = null): WaveformRef? {
            val path = edition.str("waveform").ifBlank { return null }
            val generation = edition.str("generation").takeIf(GENERATION::matches) ?: return null
            return WaveformRef(itemId, generation, path, online, synced)
        }

        internal fun levels(reply: JsonObject, generation: String): ByteArray {
            val text = reply.text("levels")
            if (reply.integer("version") != 1L || reply.text("generation") != generation || text.length % 4 != 0) invalidReply()
            val levels = try { Base64.getDecoder().decode(text) } catch (_: IllegalArgumentException) { invalidReply() }
            if (levels.isEmpty() || levels.size.toLong() != reply.integer("count")) invalidReply()
            return levels
        }
    }

    override val shapes = MutableStateFlow(emptyMap<String, Shape>())
    private val locks = KeyedMutex()
    private val passes = Mutex()
    /** What the server refused or got wrong. Only a visible book asks for the same version again. */
    private val refused = ConcurrentHashMap<String, String>()
    private val WaveformRef.version get() = "$generation $path"

    override suspend fun load(ref: WaveformRef) {
        if (shapes.value[ref.itemId]?.generation == ref.generation) return
        withContext(Dispatchers.IO) {
            try {
                locks.withLock(ref.itemId) {
                    if (shapes.value[ref.itemId]?.generation == ref.generation) return@withLock
                    val a = accounts.current() ?: return@withLock
                    val s = client.current()?.takeIf { it.binding == a.binding } ?: return@withLock
                    val entry = live(s, ref) ?: return@withLock
                    val saved = read(files.waveform(a, entry.bookId, ref.generation), ref.generation)
                    // An expired login can still show what's here.
                    if (saved != null) publish(a, s, ref, saved) { it?.binding == s.binding }
                    else if (ref.online && !s.expired) fetch(a, s, entry.bookId, ref)
                }
            } catch (_: IOException) {
                // The next sync or connection tries again.
            }
        }
    }

    /** Every downloaded recording takes its waveform along, and so does one she's in the middle of: it's on Home, with or
     * without a connection. One request after the other, in the background. */
    suspend fun keep() = withContext(Dispatchers.IO) {
        // A second caller waits and looks again: its download may be newer than the list of the first.
        passes.withLock {
            val a = accounts.current() ?: return@withLock
            val s = client.current()?.takeIf { it.binding == a.binding && !it.expired } ?: return@withLock
            val wanted = (db.audio().recordings(a.key).filter { it.audio == DownloadState.READY }.map { it.itemId } +
                db.audio().states(a.key).filter { it.status == ReadStatus.READING }.map { it.itemId }).toSet()
            for (entry in db.pagehound().entries(s.binding)) {
                if (entry.kind != "audio" || entry.audioId !in wanted) continue
                val ref = ref(entry.audioId, entry.confirmed) ?: continue
                // Not whether it's in memory: that may have been shown without room to save it.
                val file = files.waveform(a, entry.bookId, ref.generation)
                if (refused[ref.itemId] == ref.version || file.isFile) continue
                if (!files.hasSpace() || !s.allows(client.current())) return@withLock
                try {
                    // The player may have just fetched it, and the shelf may have changed since the list was read.
                    locks.withLock(ref.itemId) { if (!file.isFile && live(s, ref) != null) fetch(a, s, entry.bookId, ref) }
                } catch (e: IOException) {
                    if ((e as? PagehoundError)?.code !in setOf(0, 403, 404)) return@withLock
                    refused[ref.itemId] = ref.version
                }
            }
        }
    }

    /** Called while the catalog changes, for a recording that's gone or has been replaced. */
    fun remove(account: Account, bookId: Long) {
        files.deleteWaveforms(account, bookId)
        shapes.update { it - "ph:$bookId" }
        refused.remove("ph:$bookId")
    }

    private suspend fun live(s: PagehoundSession, ref: WaveformRef): PagehoundEntry? {
        val id = ref.itemId.removePrefix("ph:").toLongOrNull() ?: return null
        if (db.pagehound().journal(s.binding) != null) return null
        return db.pagehound().byBook(s.binding, id)?.takeIf { e ->
            e.kind == "audio" && ref(e.audioId, e.confirmed)?.version == ref.version
        }
    }

    private fun read(file: File, generation: String): Shape? {
        if (!file.isFile) return null
        return try {
            if (file.length() > LIMIT) invalidReply()
            Shape(generation, Sound.bars(levels(jsonObject(file.readText()), generation)))
        } catch (_: PagehoundError) {
            file.delete()
            null
        }
    }

    private suspend fun fetch(a: Account, s: PagehoundSession, bookId: Long, ref: WaveformRef) {
        val reply = client.request(s, ref.path)
        val shape = Shape(ref.generation, Sound.bars(levels(reply, ref.generation)))
        val file = files.waveform(a, bookId, ref.generation)
        val part = File(file.path + ".part")
        try {
            // On a full device it's still shown.
            val saved = files.hasSpace() && try { part.writeText(reply.toString()); true } catch (_: IOException) { false }
            publish(a, s, ref, shape) { now ->
                s.allows(now).also { if (it && saved && part.renameTo(file)) files.deleteWaveforms(a, bookId, keep = file) }
            }
        } finally {
            part.delete()
        }
    }

    /** The edition may have been withdrawn or replaced, or she may have signed out, since this began. */
    private suspend fun publish(
        a: Account, s: PagehoundSession, ref: WaveformRef, shape: Shape, allowed: (PagehoundSession?) -> Boolean,
    ) = db.withTransaction {
        if (accounts.isSameLibrary(a) && live(s, ref) != null && allowed(client.current()))
            shapes.update { it + (ref.itemId to shape) }
    }
}
