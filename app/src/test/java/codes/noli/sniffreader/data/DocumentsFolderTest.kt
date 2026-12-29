package codes.noli.sniffreader.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.epub.contentOf
import codes.noli.sniffreader.data.folder.DocumentsFolder
import codes.noli.sniffreader.data.folder.FolderException
import codes.noli.sniffreader.data.folder.Listing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import java.io.File
import java.io.FileNotFoundException

/** The real folder, on a provider that answers like Android's storage, or badly. */
@RunWith(AndroidJUnit4::class)
class DocumentsFolderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:Books").toString()
    private lateinit var p: Storage
    private var mounted = true
    private val folder = DocumentsFolder(context) { mounted }

    class Doc(val id: String, val name: String, val children: List<String>? = null, val size: Long? = 5, val time: Long? = 7, val type: String = "application/octet-stream")
    class Storage : ContentProvider() {
        val docs = HashMap<String, Doc>(); val file = HashMap<String, File>()
        /** What a query for the children of a folder does instead. */
        val odd = HashMap<String, () -> Cursor?>()
        fun put(vararg d: Doc) { d.forEach { docs[it.id] = it } }
        override fun query(uri: Uri, columns: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? {
            val id = DocumentsContract.getDocumentId(uri); val below = uri.lastPathSegment == "children"
            if (below) odd[id]?.let { return it() }
            val d = docs[id] ?: return null
            return MatrixCursor(columns!!).apply { for (x in if (below) d.children.orEmpty().mapNotNull(docs::get) else listOf(d)) addRow(columns.map { c -> when (c) {
                Document.COLUMN_DOCUMENT_ID -> x.id; Document.COLUMN_DISPLAY_NAME -> x.name; Document.COLUMN_MIME_TYPE -> if (x.children != null) Document.MIME_TYPE_DIR else x.type; Document.COLUMN_SIZE -> x.size; Document.COLUMN_LAST_MODIFIED -> x.time; else -> null } }) }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor { check(mode == "r"); return ParcelFileDescriptor.open(file[DocumentsContract.getDocumentId(uri)] ?: throw FileNotFoundException(), ParcelFileDescriptor.MODE_READ_ONLY) }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?) = error("never")
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = error("never")
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = error("never")
    }

    @Before fun setUp() {
        p = Robolectric.buildContentProvider(Storage::class.java).create(ProviderInfo().apply { authority = AUTHORITY; grantUriPermissions = true; exported = true }).get()
        p.put(Doc("primary:Books", "Books", listOf("a", "sub", "txt", ".hidden")), Doc("a", "A.epub"), Doc("txt", "x.txt"), Doc(".hidden", ".hidden", listOf("h")), Doc("h", "h.epub"), Doc("sub", "Sub", listOf("b", "deep")), Doc("b", "B.EPUB", size = null, time = 0), Doc("deep", "deep", listOf("c")), Doc("c", "c.epub"))
        runBlocking { assertEquals("Books", folder.keep(tree)) }
    }
    private fun list() = runBlocking { folder.list(tree) }
    private fun paths() = (list() as Listing.Found).files.map { it.path }

    @Test fun `every EPUB below it, but nothing hidden`() {
        val l = list() as Listing.Found; assertEquals(listOf("A.epub", "Sub/B.EPUB", "Sub/deep/c.epub"), l.files.map { it.path }); assertEquals(emptyList<String>(), l.failed); assertEquals("5:7", l.files[0].stamp); assertNull("size and time aren't known", l.files[1].stamp); assertEquals("b", l.files[1].documentId)
    }

    @Test fun `a folder inside itself ends`() { p.put(Doc("deep", "deep", listOf("c", "sub", "deep"))); assertEquals(3, paths().size) }

    @Test fun `a subfolder without a proper answer`() {
        for (odd in listOf<() -> Cursor?>({ null }, { throw IllegalStateException("busy") }, { MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID)).apply { extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) } } }, { MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID)).apply { extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "no") } } })) {
            p.odd["deep"] = odd; val l = list() as Listing.Found; assertEquals(listOf("A.epub", "Sub/B.EPUB"), l.files.map { it.path }); assertEquals(listOf("Sub/deep"), l.failed)
        }
        p.odd["deep"] = { MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID)).apply { addRow(arrayOf("x")) } }; assertEquals("no names, no books", 2, paths().size)
        p.odd.clear(); p.odd["primary:Books"] = { null }; assertEquals(Listing.Unreadable, list())
    }

    @Test fun `gone, or only out of reach`() {
        val books = p.docs.remove("primary:Books")!!; assertEquals("another provider doesn't tell", Listing.Unreadable, list()); p.docs["primary:Books"] = books
        p.odd["primary:Books"] = { throw SecurityException("revoked") }; assertEquals(Listing.Gone, list()); p.odd.clear(); assertEquals(3, paths().size)
        folder.letGo(tree); assertEquals(Listing.Gone, list()); folder.letGo(tree); assertTrue(context.contentResolver.persistedUriPermissions.isEmpty())
    }

    @Test fun `reads a file like we do`() = runBlocking {
        val f = File(context.cacheDir, "x.epub").apply { writeBytes(epub("Long", chapters = listOf("a.xhtml" to (1..60_000).joinToString(" ")))) }; p.file["a"] = f; assertTrue(f.length() > 70_000)
        assertEquals(contentOf(f), folder.sample(tree, "a")); val to = File(context.cacheDir, "copy.epub"); folder.copy(tree, "a", to); assertEquals(contentOf(f), contentOf(to)); f.writeBytes(ByteArray(0)); assertEquals(contentOf(f), folder.sample(tree, "a"))
        assertThrows(FolderException::class.java) { runBlocking { folder.sample(tree, "nothing") } }; assertThrows(FolderException::class.java) { runBlocking { folder.copy(tree, "nothing", to) } }; Unit
    }

    private companion object { const val AUTHORITY = "test.documents" }
}
