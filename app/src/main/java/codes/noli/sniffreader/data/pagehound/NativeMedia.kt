package codes.noli.sniffreader.data.pagehound

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.room.withTransaction
import codes.noli.sniffreader.data.DownloadResult
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.epub.EpubValidator
import codes.noli.sniffreader.data.epub.Opf
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.remote.await
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Only a current catalog mapping can turn a local media identity into a signed request. */
@OptIn(UnstableApi::class)
class NativeMedia(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
) {
    // Even an application-wide HTTP cache must not keep a streaming-only response.
    private val http by lazy { client.signedIn.newBuilder().cache(null).build() }

    companion object {
        internal fun receiptKey(itemId: String) = "verifiedAudio:$itemId"
        private val HASH = Regex("[0-9a-f]{64}")
        private fun sha256() = MessageDigest.getInstance("SHA-256")

        /** Same block boundaries as Pagehound's catalog and the folder scanner, including short reads. */
        fun digest(size: Long, input: InputStream): String = digest(size, input) {}

        internal fun digest(size: Long, input: InputStream, check: () -> Unit): String {
            val source = DataInputStream(input)
            val root = sha256().apply { update("$size:".toByteArray()) }
            val block = sha256()
            val bytes = ByteArray(512 * 1024)
            var left = size
            while (left > 0) {
                check()
                val count = minOf(left, bytes.size.toLong()).toInt()
                source.readFully(bytes, 0, count)
                block.update(bytes, 0, count)
                root.update(block.digest().toHexString().toByteArray())
                left -= count
            }
            if (source.read() != -1) throw IOException("Media length changed")
            return root.digest().toHexString()
        }

        fun digest(file: File): String = file.inputStream().use { digest(file.length(), it) }
        fun generation(hashes: List<String>): String = sha256().digest(hashes.joinToString("|").toByteArray()).toHexString()

        private fun tracks(entry: PagehoundEntry, item: JsonObject): List<JsonObject> {
            val tracks = item.objects("tracks")
            if (item.str("kind") != entry.kind || item.str("id") != entry.item || tracks.isEmpty() ||
                tracks.any { !HASH.matches(it.str("sha256")) || it.long("bytes") <= 0 || it.str("path").isBlank() } ||
                generation(tracks.map { it.str("sha256") }) != item.str("generation")) invalidReply()
            return tracks
        }

        /** The playlist and disk keys never contain a network address or credentials. */
        fun files(entry: PagehoundEntry): String = AudioText.files(playlist(entry, entry.confirmed))

        private fun playlist(entry: PagehoundEntry, item: JsonObject): List<AudioFile> {
            val generation = item.str("generation")
            return tracks(entry, item).mapIndexed { index, t ->
                val seconds = t.num("seconds")
                if (seconds <= 0.0) invalidReply()
                AudioFile("${entry.binding}.$index.$generation.${t.str("sha256")}", seconds, t.long("bytes"), 0.0)
            }
        }

        internal fun key(itemId: String, file: AudioFile) = "pagehound:${file.ino.substringBefore('.')}|$itemId|${file.ino}|${file.size}"
    }

    /** An upgrade or sign-out journal also fences work that was already queued before the transition. */
    private suspend fun currentSession() = client.current()?.takeIf { db.pagehound().journal(it.binding) == null }

    internal suspend fun audioGrant(accountKey: String): PagehoundSession? =
        currentSession()?.takeIf { it.download && accounts.current()?.key == accountKey }

    /** One snapshot for the automatic download planner. Check again before transferring an individual track. */
    internal suspend fun downloadable(accountKey: String): Set<String> {
        val session = audioGrant(accountKey) ?: return emptySet()
        return db.pagehound().entries(session.binding).asSequence().filter { it.kind == "audio" && it.confirmed.bool("canDownload") }
            .map { it.audioId }.toSet()
    }

    private suspend fun recording(s: PagehoundSession, itemId: String): PagehoundEntry? {
        val id = itemId.removePrefix("ph:").toLongOrNull() ?: return null
        return db.pagehound().byBook(s.binding, id)?.takeIf { it.kind == "audio" && it.audioId == itemId }
    }

    internal suspend fun allowed(r: RecordingEntity): Boolean {
        val session = audioGrant(r.accountKey) ?: return false
        val entry = recording(session, r.itemId) ?: return false
        val item = entry.confirmed
        return item.bool("canDownload") && AudioText.files(playlist(entry, item)) == r.files
    }

    /** Publish the verified cache stamp with READY. A stream can then keep its map and consent
     * without trusting a partial download or reading the recording a second time. */
    internal suspend fun finish(r: RecordingEntity, state: DownloadState, verifiedStamp: String?): Boolean = db.withTransaction {
        val audio = db.audio()
        val session = audioGrant(r.accountKey) ?: return@withTransaction false
        if (state == DownloadState.READY && verifiedStamp.isNullOrBlank()) return@withTransaction false
        if (!allowed(r) || audio.recording(r.accountKey, r.itemId)?.files != r.files) return@withTransaction false
        if (audio.changeAudio(r.accountKey, r.itemId, DownloadState.WAITING, state) == 0) return@withTransaction false
        val key = receiptKey(r.itemId)
        if (state == DownloadState.READY) {
            db.pagehound().putLocal(LocalPreferences(session.binding, key, buildJsonObject { put("stamp", verifiedStamp) }.toString()))
        } else db.pagehound().removeLocal(session.binding, key)
        true
    }

    /** Resolve again on every open, including cache hits and seeks on an existing playlist. */
    internal suspend fun audio(spec: DataSpec): Track {
        val session = currentSession() ?: throw PagehoundError(401)
        val itemId = spec.uri.lastPathSegment ?: throw PagehoundError(404)
        val entry = recording(session, itemId) ?: throw PagehoundError(404)
        val item = entry.confirmed
        val index = playlist(entry, item).indexOfFirst { key(itemId, it) == spec.key }
        val part = item.objects("tracks").getOrNull(index) ?: throw PagehoundError(404)
        return Track(session, part, session.download && item.bool("canDownload"))
    }

    internal inner class Track(private val session: PagehoundSession, json: JsonObject, val download: Boolean) {
        private val path = json.str("path")
        val size = json.long("bytes")
        val hash = json.str("sha256")
        private val tag = "\"$hash\""
        @Volatile private var canceled = false
        @Volatile private var call: okhttp3.Call? = null

        fun cancel() {
            canceled = true
            call?.cancel()
        }

        fun request(start: Long, length: Long, save: Boolean): okhttp3.Call {
            if (session.expired) throw PagehoundError(401)
            if (save && !download) throw PagehoundError(403)
            // Keep the server's opaque item and one-based track path. Only the access mode changes.
            val suffix = when {
                path.startsWith("/v1/playback/") -> path.removePrefix("/v1/playback/")
                path.startsWith("/v1/files/") -> path.removePrefix("/v1/files/")
                else -> invalidReply()
            }
            val route = if (save) "/v1/files/" else "/v1/playback/"
            val request = Request.Builder().url(client.url(session, route + suffix))
                .tag(PagehoundSession::class.java, session)
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-store")
            if (start != 0L || length != size) {
                request.header("Range", "bytes=$start-${start + length - 1}").header("If-Range", tag)
            }
            return http.newCall(request.build()).also {
                call = it
                if (canceled) it.cancel()
            }
        }

        /** A server ignoring a range must never append an entire file to a saved prefix. */
        fun check(response: Response, start: Long, length: Long) {
            val partial = start != 0L || length != size
            if (!response.isSuccessful) throw PagehoundError(response.code)
            if (response.header("ETag") != tag || response.body.contentLength() != length ||
                response.code != (if (partial) 206 else 200) ||
                partial && response.header("Content-Range") != "bytes $start-${start + length - 1}/$size") {
                throw IOException("Pagehound media changed")
            }
        }

        /** Media3 calls on its loader thread. Keep the opaque URI even when serving a cache miss. */
        fun upstream(save: Boolean = false) = DataSource.Factory {
            object : BaseDataSource(true) {
                private var response: Response? = null
                private var uri: Uri? = null
                private var remaining = 0L

                override fun open(dataSpec: DataSpec): Long {
                    transferInitializing(dataSpec)
                    val start = dataSpec.position
                    if (start > size) throw EOFException()
                    remaining = size - start
                    if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
                    if (remaining > 0) {
                        val result = request(start, remaining, save).execute()
                        try { check(result, start, remaining) } catch (e: IOException) { result.close(); throw e }
                        response = result
                    }
                    uri = dataSpec.uri
                    transferStarted(dataSpec)
                    return remaining
                }

                override fun getUri() = uri
                override fun getResponseHeaders() = response?.headers?.toMultimap().orEmpty()

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length == 0) return 0
                    if (remaining == 0L) return C.RESULT_END_OF_INPUT
                    val n = response!!.body.byteStream().read(buffer, offset, minOf(remaining, length.toLong()).toInt())
                    if (n < 0) throw EOFException()
                    remaining -= n
                    bytesTransferred(n)
                    return n
                }

                override fun close() {
                    response?.close()
                    response = null
                    if (uri != null) { uri = null; transferEnded() }
                }
            }
        }
    }

    /** A partial is private to the stable local edition. Validate the entire result, including any saved prefix. */
    internal suspend fun epub(
        account: Account, book: BookEntity, validator: EpubValidator, lastAttempt: Boolean, wanted: suspend () -> Boolean,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val session = currentSession()?.takeIf { it.download } ?: return@withContext DownloadResult.DROPPED
        val id = book.bookId
        val dao = db.library()
        val entry = db.pagehound().byBook(session.binding, id)?.takeIf { it.kind == "epub" } ?: return@withContext DownloadResult.DROPPED
        val item = entry.confirmed
        if (!item.bool("canDownload")) return@withContext DownloadResult.DROPPED
        val target = files.epub(account, id)
        val part = files.part(account, id)
        if (book.downloadState == DownloadState.READY && target.isFile) return@withContext DownloadResult.READY
        if (book.downloadState != DownloadState.WAITING || session.expired) return@withContext DownloadResult.DROPPED

        suspend fun sameEdition(): Boolean {
            val active = currentSession() ?: return false
            if (!active.download || active.binding != session.binding || !accounts.isCurrent(account)) return false
            val now = db.pagehound().byBook(session.binding, id) ?: return false
            val confirmed = now.confirmed
            return now.item == entry.item && confirmed.bool("canDownload") && confirmed.str("generation") == item.str("generation")
        }
        suspend fun current() = sameEdition() && client.current()?.login == session.login &&
            dao.book(account.key, id)?.downloadState == DownloadState.WAITING
        suspend fun failed(): DownloadResult = db.withTransaction {
            if (!current()) return@withTransaction DownloadResult.DROPPED
            dao.endDownload(account.key, id, DownloadState.FAILED)
            DownloadResult.FAILED
        }

        try {
            if (!current() || !wanted()) return@withContext DownloadResult.DROPPED
            val track = Track(session, tracks(entry, item).singleOrNull() ?: invalidReply(), download = true)
            val staged = if (target.length() == track.size && digest(target) == track.hash) target else part
            if (staged == part) {
                if (part.length() > track.size) part.delete()
                if (part.length() < track.size) {
                    if (!files.hasSpace()) return@withContext DownloadResult.RETRY
                    receive(track, part, ::current)
                }
                if (part.length() != track.size || digest(part) != track.hash) {
                    part.delete()
                    throw IOException("The ebook did not match its catalog digest")
                }
            }
            if (!validator.opens(staged)) {
                staged.delete()
                return@withContext failed()
            }
            val md5 = partialMd5(staged)
            val spine = runCatching { Opf.read(staged).spine.size }.getOrNull()
            if (!wanted()) return@withContext DownloadResult.DROPPED
            db.withTransaction {
                if (!current()) return@withTransaction DownloadResult.DROPPED
                if (staged == part && !part.renameTo(target)) throw IOException("Could not install ebook")
                dao.setFile(account.key, id, target.path, md5, spine)
                dao.endDownload(account.key, id, DownloadState.READY)
                DownloadResult.READY
            }
        } catch (e: IOException) {
            when {
                !current() || e is PagehoundError && e.code == 401 -> DownloadResult.DROPPED
                e is PagehoundError && e.code in listOf(0, 403, 404) -> { part.delete(); failed() }
                lastAttempt && files.hasSpace() -> failed()
                else -> DownloadResult.RETRY
            }
        } finally {
            if (part.exists()) withContext(NonCancellable) {
                if (!sameEdition() || dao.book(account.key, id)?.downloadState !in setOf(DownloadState.WAITING, DownloadState.FAILED)) part.delete()
            }
        }
    }

    private suspend fun receive(track: Track, part: File, current: suspend () -> Boolean) {
        val saved = part.length()
        track.request(saved, track.size - saved, save = true).await().use { response ->
            val start = if (response.code == 200) 0L else saved
            track.check(response, start, track.size - start)
            if (!current()) throw IOException("Download canceled")
            val source = response.body.byteStream()
            FileOutputStream(part, start > 0).use { out ->
                val buffer = ByteArray(64 * 1024)
                var untilCheck = 1024 * 1024
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = source.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    untilCheck -= n
                    if (untilCheck <= 0) {
                        if (!files.hasSpace() || !current()) throw IOException("Download stopped")
                        untilCheck = 1024 * 1024
                    }
                }
            }
        }
    }
}
