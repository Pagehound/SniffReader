package codes.noli.sniffreader.data.pagehound

import android.graphics.BitmapFactory
import androidx.room.withTransaction
import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.local.SniffDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val MAX_COVER = 8L * 1024 * 1024

/** Square art belongs to the library even if a folder change moves the ebook directory. */
internal fun LibraryFiles.catalogCover(account: Account, id: Long, version: String) =
    if (id < 0) audioCover(account, "ph:$id", version.hashCode().toLong()) else cover(account, id, version)

internal fun LibraryFiles.removeCatalogCovers(account: Account, id: Long, keep: File? = null) {
    if (id > 0) return deleteCovers(account, id, keep)
    val directory = audioCover(account, "ph:$id", 0).parentFile ?: return
    directory.listFiles { file -> file.name.startsWith("audio-ph:$id-") && file != keep }?.forEach { it.delete() }
}

/** Refresh after commit. An offline image, a bad cover or a full disk cannot roll back the shelf. */
internal suspend fun refreshCovers(
    db: SniffDb, client: PagehoundClient, files: LibraryFiles, covers: Covers,
    account: Account, s: PagehoundSession,
) = withContext(Dispatchers.IO) {
    val entries = db.pagehound().entries(s.binding)
    val books = db.library().books(account.key).associateBy { it.bookId }
    suspend fun fetch(e: PagehoundEntry) {
        val data = e.json
        val path = data.str("cover").ifBlank { return }
        val generation = data.str("generation")
        val revision = data.str("audienceRevision").let { if (it.isEmpty()) "" else "/$it" }
        val file = files.catalogCover(account, e.bookId, "$generation$revision/$path")
        if (file.path == books[e.bookId]?.coverFile && file.isFile) return
        if (!files.hasSpace() || !s.allows(client.current())) return
        if (!file.isFile) {
            val bytes = client.get(s, path).use { r ->
                if (!r.isSuccessful || r.body.contentLength() > MAX_COVER || r.body.source().request(MAX_COVER + 1)) return
                r.body.bytes()
            }
            // Covers.save subsamples by width. Reject an invalid or extremely tall source before decoding.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight !in 1..(bounds.outWidth.toLong() * 8)) return
            if (covers.save(file, bytes) == null) return
        }
        db.withTransaction {
            val live = db.pagehound().byBook(s.binding, e.bookId)?.json
            if (live == null || live.str("cover") != path || live.str("generation") != generation ||
                live["audienceRevision"] != data["audienceRevision"] ||
                !s.allows(client.current()) || db.library().book(account.key, e.bookId) == null) {
                file.delete()
                return@withTransaction
            }
            db.library().setCover(account.key, e.bookId, file.path)
            if (e.kind == "audio") db.audio().setCover(account.key, e.audioId, file.path, db.audio().recording(account.key, e.audioId)?.updatedAt ?: 0)
            files.removeCatalogCovers(account, e.bookId, keep = file)
        }
    }
    // A fixed number of decoders also bounds the number of full image buffers in memory.
    coroutineScope {
        repeat(3) { worker ->
            launch {
                for (i in worker until entries.size step 3) {
                    try {
                        fetch(entries[i])
                    } catch (e: IOException) {
                        if (e !is PagehoundError || e.code == 401) break
                    }
                }
            }
        }
    }
}
