package codes.noli.sniffreader.data.folder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.domain.Content
import codes.noli.sniffreader.domain.FoundFile
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** What's in her folder right now. */
sealed interface Listing {
    /** The folder is gone, or our permission is. She has to choose it again. */
    data object Gone : Listing
    /** Not now: the SD card is out, or the storage is busy. */
    data object Unreadable : Listing
    /** [failed]: subfolders that couldn't be read. Without any, the list is complete. */
    data class Found(val files: List<FoundFile>, val failed: List<String> = emptyList()) : Listing
}

/** A file or folder that can't be read. [forGood]: our permission is gone. */
class FolderException(message: String, val forGood: Boolean = false, cause: Throwable? = null) : IOException(message, cause)

/** The folder she chose. Nothing here ever writes to it, or writes its names to the log. [tree] is the address Android gave us for it. */
interface Folder {
    /** Keeps the permission for good, and returns the folder's name. Null when Android doesn't let us. */
    suspend fun keep(tree: String): String?
    fun letGo(tree: String)
    suspend fun list(tree: String): Listing
    /** Throws [FolderException], as [copy] does. */
    suspend fun sample(tree: String, documentId: String): Content
    suspend fun copy(tree: String, documentId: String, to: File)
}

/** Through Android's Storage Access Framework. */
class DocumentsFolder(private val context: Context, private val isMounted: (volume: String) -> Boolean = { mounted(context, it) }) : Folder {
    private val resolver = context.contentResolver

    override suspend fun keep(tree: String): String? = withContext(Dispatchers.IO) {
        val uri = Uri.parse(tree)
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            SrLog.w("folder", "the permission can't be kept")
            return@withContext null
        }
        val id = DocumentsContract.getTreeDocumentId(uri)
        val name = try { rootName(uri) } catch (e: Exception) { null }
        name?.ifBlank { null } ?: id.substringAfterLast(':').substringAfterLast('/').ifBlank { "Folder" }
    }

    override fun letGo(tree: String) {
        try { resolver.releasePersistableUriPermission(Uri.parse(tree), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {} // It was gone already.
    }

    override suspend fun list(tree: String): Listing = listMatching(tree) { it.endsWith(".epub", ignoreCase = true) }

    suspend fun audiobooks(tree: String): Listing = listMatching(tree) {
        it.endsWith(".mp3", ignoreCase = true) || it.endsWith(".m4b", ignoreCase = true)
    }

    private suspend fun listMatching(tree: String, accept: (String) -> Boolean): Listing = withContext(Dispatchers.IO) {
        val uri = Uri.parse(tree)
        val root = DocumentsContract.getTreeDocumentId(uri)
        if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) return@withContext Listing.Gone
        try {
            // A folder that was renamed or deleted gives no error, only no answer. So does an SD card that's out.
            if (rootName(uri) == null) return@withContext if (uri.authority == LOCAL && isMounted(root.substringBefore(':'))) Listing.Gone else Listing.Unreadable
        } catch (e: SecurityException) {
            return@withContext Listing.Gone
        } catch (e: Exception) {
            SrLog.w("folder", "can't be read: ${e.javaClass.simpleName}")
            return@withContext Listing.Unreadable
        }
        val files = ArrayList<FoundFile>()
        val failed = ArrayList<String>()
        val seen = hashSetOf(root)
        val left = ArrayDeque(listOf(root to ""))
        while (left.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (id, path) = left.removeFirst()
            val children = try { children(uri, id) } catch (e: SecurityException) { return@withContext Listing.Gone } catch (e: CancellationException) { throw e } catch (e: Exception) { SrLog.w("folder", "a subfolder can't be read: ${e.javaClass.simpleName}"); null }
            if (children == null) {
                if (path.isEmpty()) return@withContext Listing.Unreadable
                failed += path
                continue
            }
            for (c in children) {
                if (c.name.startsWith(".")) continue
                val at = if (path.isEmpty()) c.name else "$path/${c.name}"
                if (c.isFolder) { if (seen.add(c.id)) left += c.id to at } else if (accept(c.name) && seen.add(c.id)) files += FoundFile(at, c.id, c.size, c.time)
            }
        }
        Listing.Found(files, failed)
    }

    private class Child(val id: String, val name: String, val isFolder: Boolean, val size: Long?, val time: Long?)

    /** Null when there's no answer, or not the whole one. */
    private fun children(tree: Uri, id: String): List<Child>? =
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), COLUMNS, null, null, null)?.use { c ->
            if (c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true || c.extras?.getString(DocumentsContract.EXTRA_ERROR) != null) return null
            val at = COLUMNS.map(c::getColumnIndex)
            fun number(i: Int) = if (at[i] < 0 || c.isNull(at[i])) null else c.getLong(at[i])
            buildList {
                while (c.moveToNext()) {
                    val child = if (at[0] < 0) null else c.getString(at[0])
                    val name = if (at[1] < 0) null else c.getString(at[1])
                    if (child != null && name != null) add(Child(child, name, at[2] >= 0 && c.getString(at[2]) == Document.MIME_TYPE_DIR, number(3), number(4)?.takeIf { it > 0 }))
                }
            }
        }

    private fun rootName(tree: Uri): String? =
        resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0).orEmpty() else null }

    override suspend fun sample(tree: String, documentId: String): Content = reading(tree, documentId) { uri ->
        resolver.openFileDescriptor(uri, "r")?.use { fd ->
            FileInputStream(fd.fileDescriptor).channel.use { ch ->
                val size = ch.size()
                Content(partialMd5(size) { at, into -> ch.read(java.nio.ByteBuffer.wrap(into), at) }, size)
            }
        } ?: throw FolderException("no file")
    }

    override suspend fun copy(tree: String, documentId: String, to: File) = reading(tree, documentId) { uri ->
        val input = resolver.openInputStream(uri) ?: throw FolderException("no file")
        input.use { from -> to.outputStream().use { out -> from.copyTo(out, 128 * 1024) } }
        Unit
    }

    private suspend fun <T> reading(tree: String, id: String, block: (Uri) -> T): T = withContext(Dispatchers.IO) {
        try {
            block(DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree), id))
        } catch (e: FolderException) { throw e
        } catch (e: CancellationException) { throw e
        } catch (e: SecurityException) { throw FolderException("no permission", forGood = resolver.persistedUriPermissions.none { it.uri.toString() == tree }, cause = e)
        } catch (e: Exception) { throw FolderException("can't be read", cause = e) } // Providers throw whatever they like.
    }

    private companion object {
        const val LOCAL = "com.android.externalstorage.documents"
        val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

        /** [volume] is what a document id begins with: "primary", or the SD card's number. */
        fun mounted(context: Context, volume: String): Boolean =
            context.getSystemService(StorageManager::class.java).storageVolumes.any { (if (it.isPrimary) volume == "primary" || volume == "home" else volume.equals(it.uuid, ignoreCase = true)) && it.state == Environment.MEDIA_MOUNTED }
    }
}
