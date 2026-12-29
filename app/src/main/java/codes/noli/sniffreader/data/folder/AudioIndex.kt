package codes.noli.sniffreader.data.folder

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.FolderAudio
import codes.noli.sniffreader.domain.FolderBook
import codes.noli.sniffreader.domain.FolderTrack
import codes.noli.sniffreader.domain.FoundFile
import codes.noli.sniffreader.domain.TrackTags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicLong
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/** A storage error must never become a negative match or a permanent failure of the speech decoder. */
class AudioUnavailable(val current: () -> Boolean = { true }) : IOException("Audiobook folder unavailable")

/** A track can be reopened from another copy while a decoder still owns its old descriptor.
 * The binding is valid until this particular manifest is replaced, or its source is retired. */
internal class ManifestBindings {
    private val active = mutableMapOf<String, Any>()

    @Synchronized fun bind(id: String): () -> Boolean {
        val token = active.getOrPut(id) { Any() }
        return { synchronized(this) { active[id] === token } }
    }

    @Synchronized fun replace(id: String, publish: () -> Unit) {
        publish()
        active.remove(id)
    }

    @Synchronized fun invalidate(current: () -> Boolean, remove: () -> Unit) {
        if (current()) remove()
    }

    @Synchronized fun retire() { active.clear() }
}

data class IndexedBook(val book: FolderBook, val cover: String? = null)
data class AudioScan(val books: List<IndexedBook> = emptyList(), val skipped: Int = 0, val issue: FolderIssue? = null,
                     val current: () -> Boolean = { true })
enum class FolderIssue { PERMISSION, UNREADABLE, PARTIAL }

internal fun storageIssue(error: Exception): FolderIssue? = when (error) {
    is SecurityException -> FolderIssue.PERMISSION
    is AudioUnavailable, is FileNotFoundException -> FolderIssue.UNREADABLE
    else -> null
}

interface AudioScanner {
    suspend fun scan(tree: Tree, previous: List<String>, thorough: Boolean, progress: (Int, Int) -> Unit): AudioScan
    fun clear()
}

/** One bounded pass per new file. A document's path is never part of its identity. */
@Serializable
internal data class TrackIndex(
    val uri: String, val time: Long?, val size: Long, val tags: TrackTags, val blocks: List<String>,
) {
    val id: String get() = MessageDigest.getInstance("SHA-256").digest(
        (size.toString() + ":" + blocks.joinToString("")).toByteArray()).toHexString()

    companion object {
        const val BLOCK = 512 * 1024
        suspend fun build(uri: String, time: Long?, tags: TrackTags, input: FileInputStream): TrackIndex {
            val size = input.channel.size()
            if (size <= 0 || tags.duration <= 0) throw IOException("Invalid audio file")
            val bytes = ByteArray(BLOCK)
            val digest = MessageDigest.getInstance("SHA-256")
            val hashes = mutableListOf<String>()
            var at = 0L
            while (at < size) {
                currentCoroutineContext().ensureActive()
                val n = input.block(bytes, at, size)
                digest.update(bytes, 0, n)
                hashes += digest.digest().toHexString()
                at += n
            }
            if (input.channel.size() != size) throw AudioUnavailable()
            return TrackIndex(uri, time, size, tags, hashes)
        }
    }
}

private fun FileInputStream.block(bytes: ByteArray, at: Long, size: Long): Int {
    val data = ByteBuffer.wrap(bytes, 0, minOf(size - at, bytes.size.toLong()).toInt())
    while (data.hasRemaining()) if (channel.read(data, at + data.position()) <= 0) throw AudioUnavailable()
    return data.position()
}

/** Random reads shared by the player and the speech model. Check a whole block before returning any of it. */
internal class CheckedTrack(private val index: TrackIndex, private val input: FileInputStream,
                            internal val current: () -> Boolean = { true },
                            private val invalidate: () -> Unit = {}) : Closeable {
    private val buffer = ByteArray(TrackIndex.BLOCK)
    private var loaded = -1
    val size get() = index.size

    fun read(at: Long, into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (at >= size) return -1
        val i = (at / buffer.size).toInt()
        if (i != loaded) {
            loaded = -1
            try {
                val n = input.block(buffer, i.toLong() * buffer.size, size)
                val digest = MessageDigest.getInstance("SHA-256").apply { update(buffer, 0, n) }
                if (digest.digest().toHexString() != index.blocks.getOrNull(i)) throw AudioUnavailable()
            } catch (_: Exception) {
                invalidate()
                throw AudioUnavailable(current)
            }
            loaded = i
        }
        val start = (at % buffer.size).toInt()
        val n = minOf(buffer.size - start, length, (size - at).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        buffer.copyInto(into, offset, start, start + n)
        return n
    }

    override fun close() = input.close()
}

/** Only opaque IDs leave the index. Manifests and thumbnails are private, audio stays on the card. */
class AudioIndex(private val context: Context) {
    private val root = File(context.filesDir, "folder-audio")
    private val resolver = context.contentResolver
    private val failures = AtomicLong()
    private val bindings = ManifestBindings()

    // Drop the failed identity's shortcut even when the provider kept the old size and timestamp.
    // A scan that already read it must not undo a later playback or decoder failure.
    private fun invalidate(id: String, current: () -> Boolean) = bindings.invalidate(current) {
        manifest(id).delete()
        failures.incrementAndGet()
    }
    private fun manifest(id: String) = File(root, "$id.json")
    private fun open(uri: String) = ParcelFileDescriptor.AutoCloseInputStream(
        resolver.openFileDescriptor(Uri.parse(uri), "r") ?: throw AudioUnavailable())

    private fun load(file: File): TrackIndex? = try {
        val index = Json.decodeFromString<TrackIndex>(file.readText())
        index.takeIf { file.nameWithoutExtension == it.id }
    } catch (_: Exception) { null }

    internal fun track(id: String): CheckedTrack {
        if (!ID.matches(id)) throw AudioUnavailable()
        val current = bindings.bind(id)
        val index = load(manifest(id)) ?: throw AudioUnavailable(current)
        try {
            val input = open(index.uri)
            try {
                if (input.channel.size() != index.size) throw AudioUnavailable()
                return CheckedTrack(index, input, current) { invalidate(id, current) }
            } catch (e: Exception) { input.close(); throw e }
        } catch (_: Exception) {
            invalidate(id, current)
            throw AudioUnavailable(current)
        }
    }

    private fun write(index: TrackIndex) {
        val file = manifest(index.id)
        val temp = File(root, file.name + ".part")
        try {
            temp.writeText(Json.encodeToString(index))
            bindings.replace(index.id) {
                if (!temp.renameTo(file)) throw IOException("Can't save audio index")
            }
        } finally { temp.delete() }
    }

    private inline fun <T> media(uri: String, read: (MediaMetadataRetriever) -> T): T {
        val retriever = MediaMetadataRetriever()
        try {
            open(uri).use { retriever.setDataSource(it.fd) }
            return read(retriever)
        } finally { retriever.release() }
    }

    private fun tags(uri: String) = media(uri) { m ->
        fun text(key: Int) = m.extractMetadata(key)?.trim()?.replace(Regex("""[\t\r\n]+"""), " ").orEmpty()
        fun number(key: Int) = text(key).substringBefore('/').toIntOrNull()
        // An unplayable file can still tell us which album would be incomplete.
        val duration = if (text(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
            text(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() else null
        TrackTags(duration ?: 0L,
            text(MediaMetadataRetriever.METADATA_KEY_TITLE),
            text(MediaMetadataRetriever.METADATA_KEY_AUTHOR).ifBlank { text(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST) }
                .ifBlank { text(MediaMetadataRetriever.METADATA_KEY_ARTIST) },
            text(MediaMetadataRetriever.METADATA_KEY_ALBUM), number(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
            number(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
            text(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER).substringAfter('/', "").toIntOrNull())
    }

    // Retain only the small headers between tracks. A large card's block lists needn't fit in memory together.
    private data class Cached(val id: String, val time: Long?, val size: Long, val tags: TrackTags)

    private suspend fun headers(): Map<String, Cached> {
        val entries = mutableMapOf<String, Cached>()
        for (file in root.listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.lastModified() }) {
            currentCoroutineContext().ensureActive()
            // The newest successful scan wins when a path was reused for different content.
            val m = load(file) ?: continue
            entries[m.uri] = Cached(file.nameWithoutExtension, m.time, m.size, m.tags)
        }
        return entries
    }

    private suspend fun index(tree: Tree, file: FoundFile, cached: Map<String, Cached>): FolderTrack {
        val uri = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree.uri), file.documentId).toString()
        cached[uri]?.takeIf { file.time != null && it.time == file.time && it.size == file.size }?.let {
            return FolderTrack(file.path, it.id, it.size, it.tags)
        }
        val metadata = tags(uri)
        if (metadata.duration <= 0 || file.size == 0L) return FolderTrack(file.path, tags = metadata)
        val result = open(uri).use { TrackIndex.build(uri, file.time, metadata, it) }
        if (file.size != null && file.size != result.size) throw AudioUnavailable()
        write(result)
        return FolderTrack(file.path, result.id, result.size, result.tags)
    }

    fun scanner(folder: DocumentsFolder, covers: Covers): AudioScanner = object : AudioScanner {
        override fun clear() {
            bindings.retire()
            if (root.exists() && !root.deleteRecursively()) throw IOException("Can't clear audio index")
        }

        override suspend fun scan(tree: Tree, previous: List<String>, thorough: Boolean, progress: (Int, Int) -> Unit): AudioScan {
            val generation = failures.get()
            val found = when (val l = folder.audiobooks(tree.uri)) {
                Listing.Gone -> return AudioScan(issue = FolderIssue.PERMISSION)
                Listing.Unreadable -> return AudioScan(issue = FolderIssue.UNREADABLE)
                is Listing.Found -> l
            }
            // A missing subdirectory might be a disc. Never publish a partial replacement.
            if (found.failed.isNotEmpty()) return AudioScan(issue = FolderIssue.PARTIAL)
            root.mkdirs()
            val cached = if (thorough) emptyMap() else headers()
            val tracks = mutableListOf<FolderTrack>()
            for ((i, f) in found.files.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(i + 1, found.files.size)
                try {
                    tracks += index(tree, f, cached)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val issue = storageIssue(e)
                    if (issue != null) return AudioScan(issue = issue)
                    tracks += FolderTrack(f.path)
                }
            }
            val known = previous.map { files -> AudioText.files(files).map { it.ino } }
            val groups = FolderAudio.group(tree.name, tracks, known)
            val items = groups.books.map { book ->
                currentCoroutineContext().ensureActive()
                val file = File(root, book.itemId.substringAfter(':') + ".webp")
                val cover = if (file.isFile) file else try {
                    load(manifest(book.tracks.first().id))?.let { media(it.uri) { m -> m.embeddedPicture } }
                        ?.let { covers.save(file, it) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val issue = storageIssue(e)
                    if (issue != null) return AudioScan(issue = issue)
                    null
                }
                IndexedBook(book, cover?.path)
            }
            if (resolver.persistedUriPermissions.none { it.isReadPermission && it.uri.toString() == tree.uri })
                return AudioScan(issue = FolderIssue.PERMISSION)
            return AudioScan(items, groups.skipped, current = { failures.get() == generation })
        }
    }

    private companion object { val ID = Regex("[a-f0-9]{64}") }
}
