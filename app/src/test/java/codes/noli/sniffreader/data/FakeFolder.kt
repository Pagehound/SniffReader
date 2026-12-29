package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.epub.contentOf
import codes.noli.sniffreader.data.folder.Folder
import codes.noli.sniffreader.data.folder.FolderException
import codes.noli.sniffreader.data.folder.Listing
import codes.noli.sniffreader.domain.FoundFile
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A small EPUB, as Calibre or a shop would make it. */
fun epub(
    title: String = "Book", author: String? = "Ann Author", id: String = "urn:$title", series: String? = null, number: Double? = null, tags: List<String> = emptyList(),
    chapters: List<Pair<String, String>> = listOf("one.xhtml" to "The first chapter of $title.", "two.xhtml" to "The second one."), description: String? = null, extra: Map<String, String> = emptyMap(), cover: String? = null,
): ByteArray = java.io.ByteArrayOutputStream().also { out ->
    fun x(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
    ZipOutputStream(out).use { zip ->
        fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name).apply { time = 1_700_000_000_000 }); zip.write(text.toByteArray()); zip.closeEntry() }
        put("mimetype", "application/epub+zip")
        put("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
        put("book.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:identifier id="id">${x(id)}</dc:identifier><dc:title>${x(title)}</dc:title>${author?.let { "<dc:creator>${x(it)}</dc:creator>" }.orEmpty()}${description?.let { "<dc:description>${x(it)}</dc:description>" }.orEmpty()}
            ${tags.joinToString("") { "<dc:subject>${x(it)}</dc:subject>" }}${series?.let { """<meta name="calibre:series" content="${x(it)}"/>""" }.orEmpty()}${number?.let { """<meta name="calibre:series_index" content="$it"/>""" }.orEmpty()}${if (cover == null) "" else """<meta name="cover" content="cov"/>"""}</metadata>
            <manifest>${if (cover == null) "" else """<item id="cov" href="my%20cover.jpg" media-type="image/jpeg"/>"""}${chapters.indices.joinToString("") { """<item id="c$it" href="${chapters[it].first}" media-type="application/xhtml+xml"/>""" }}</manifest><spine>${chapters.indices.joinToString("") { """<itemref idref="c$it"/>""" }}</spine></package>""")
        for ((name, text) in chapters) put(name.replace("%25", "%"), "<html xmlns='http://www.w3.org/1999/xhtml'><head><title>x</title></head><body><p>$text</p></body></html>")
        for ((name, text) in extra) put(name, text)
        if (cover != null) put("my cover.jpg", cover)
    }
}.toByteArray()

/** Folders on a real disk, that can be made to fail like Android's. */
class FakeFolder(private val root: File) : Folder {
    var names = mutableMapOf("tree:Books" to "Books", "tree:Other" to "Other")
    var kept = linkedSetOf<String>()
    var gone = false
    var unreadable = false
    /** Subfolders that can't be read. */
    var failed = emptyList<String>()
    /** Paths that can't be sampled, or not copied. */
    val unsampled = HashSet<String>()
    val uncopied = HashSet<String>()
    /** Android sometimes doesn't know the time or the size. */
    var noStamps = false
    var beforeList: suspend () -> Unit = {}
    var beforeCopy: suspend (String) -> Unit = {}
    var samples = 0
    val copies = ArrayList<String>()

    private fun dir(tree: String) = File(root, tree.substringAfter(':')).apply { mkdirs() }
    fun file(path: String, tree: String = "tree:Books") = File(dir(tree), path)
    fun put(path: String, bytes: ByteArray, time: Long = 1_700_000_000_000, tree: String = "tree:Books") = file(path, tree).apply { parentFile!!.mkdirs(); writeBytes(bytes); setLastModified(time) }
    /** As Android does it: the time stays. */
    fun move(from: String, to: String) { val t = file(from).lastModified(); file(to).parentFile!!.mkdirs(); check(file(from).renameTo(file(to))); file(to).setLastModified(t) }

    override suspend fun keep(tree: String): String? = names[tree]?.also { kept += tree }
    override fun letGo(tree: String) { kept -= tree }

    override suspend fun list(tree: String): Listing {
        beforeList()
        if (gone || tree !in kept) return Listing.Gone
        if (unreadable) return Listing.Unreadable
        val all = dir(tree).walkTopDown().filter { it.isFile && it.extension.equals("epub", true) }.map { it.relativeTo(dir(tree)).path to it }.filter { (p, _) -> failed.none { p.startsWith("$it/") } }.toList()
        // The id is the path, as on Android's own storage.
        return Listing.Found(all.sortedBy { it.first }.map { (p, f) -> FoundFile(p, p, f.length().takeIf { !noStamps }, f.lastModified().takeIf { !noStamps }) }, failed)
    }

    override suspend fun sample(tree: String, documentId: String) = there(tree, documentId, unsampled).let { samples++; contentOf(it) }
    override suspend fun copy(tree: String, documentId: String, to: File) { beforeCopy(documentId); copies += documentId; there(tree, documentId, uncopied).copyTo(to, overwrite = true) }

    private fun there(tree: String, id: String, broken: Set<String>): File {
        if (tree !in kept) throw FolderException("no permission", forGood = true)
        return file(id, tree).takeIf { it.exists() && id !in broken && !unreadable } ?: throw FolderException("not there")
    }
}
