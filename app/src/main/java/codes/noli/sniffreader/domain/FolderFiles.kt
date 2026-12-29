package codes.noli.sniffreader.domain

/** What tells one book's file from another's: KOReader's checksum of 11 samples, and the size. Not a digest of every byte. */
data class Content(val md5: String, val size: Long)

/** An EPUB in her folder. [path] is below the folder. Size and time are null when Android doesn't know them. */
data class FoundFile(val path: String, val documentId: String, val size: Long?, val time: Long?) {
    /** Null: nothing can be said about whether it has changed. */
    val stamp: String? get() = if (size == null || time == null) null else "$size:$time"
}

/** A file as the last check left it. [refused]: it couldn't be read as a book. It keeps the book it was before that. */
data class KnownFile(val path: String, val stamp: String?, val bookId: Long?, val refused: Boolean, val inThisFolder: Boolean)

/** [text] tells whether two files have the same chapters and pictures, see [Work]. */
data class KnownBook(val bookId: Long, val content: Content?, val identifier: String, val title: String, val author: String, val text: String = "")

/** What the file says about itself, as far as it matters for telling whose it is. [text] is a checksum of its chapters and pictures. Empty: unknown. */
data class Work(val identifier: String, val title: String, val author: String, val text: String = "")

private fun same(a: String, b: String) = a.isNotBlank() && a.trim().equals(b.trim(), ignoreCase = true)

/** Calibre changes only what's written about a book when it exports it again. So a corrected title or author doesn't matter. */
fun Work.hasTheTextOf(book: KnownBook) = same(text, book.text)

/** Nothing about it is new but the text. Volumes of a series may share one identifier, so that alone never counts. */
fun Work.saysTheSame(book: KnownBook): Boolean = same(title, book.title) && same(author, book.author) && (identifier.isBlank() || book.identifier.isBlank() || same(identifier, book.identifier))

/**
 * Finds the book each file belongs to, so her place stays with it when files are moved, renamed, renumbered or exported
 * again. First every file goes through [unchanged] or [bySample], and only
 * then through [byWork]: which books are free is only known when every file has had its say.
 */
class FileMatcher(books: List<KnownBook>, private val files: List<KnownFile>, private val failedFolders: List<String>) {
    private val books = LinkedHashMap<Long, KnownBook>().apply { books.forEach { put(it.bookId, it) } }
    private val claimed = HashSet<Long>()
    private val here = files.filter { it.inThisFolder }.associateBy { it.path }
    private val ofBook = files.filter { it.bookId != null }.groupBy { it.bookId!! }

    /** The books that have a file now. */
    val present: Set<Long> get() = claimed

    /** The row of a file nobody has touched. */
    fun unchanged(file: FoundFile): KnownFile? = here[file.path]?.takeIf { it.stamp != null && it.stamp == file.stamp }
    fun knownAt(path: String): KnownFile? = here[path]

    fun claim(bookId: Long) { claimed += bookId }

    /** The book with exactly this content, whether or not another file has claimed it already: then it's a second copy. */
    fun bySample(content: Content): Long? = books.values.firstOrNull { it.content == content }?.bookId?.also(::claim)

    /**
     * A new edition, or a book that was exported again. Null: a book we don't know. A wrong "no" only hides a book, and
     * everything about it stays. A wrong "yes" gives her place to another book.
     */
    fun byWork(path: String, content: Content, work: Work): Long? {
        val free = books.values.filter { isFree(it.bookId) }
        val at = here[path]?.bookId?.let { id -> free.firstOrNull { it.bookId == id } }
        val found = at?.takeIf { work.hasTheTextOf(it) } ?: free.filter { work.hasTheTextOf(it) }.singleOrNull()
            ?: at?.takeIf { same(work.title, it.title) && same(work.author, it.author) } ?: free.filter { work.saysTheSame(it) }.singleOrNull()
        return found?.bookId?.also { claim(it); books[it] = found.copy(content = content, identifier = work.identifier, title = work.title, author = work.author, text = work.text) }
    }

    fun added(book: KnownBook) { books[book.bookId] = book; claim(book.bookId) }

    /**
     * No file has claimed it, and none of its own can be hiding in a folder that couldn't be read just now. Books from
     * the folder before this one only count as free once this one was read completely.
     */
    private fun isFree(bookId: Long): Boolean = bookId !in claimed && (failedFolders.isEmpty() || ofBook[bookId].orEmpty().all { f -> f.inThisFolder && failedFolders.none { isBelow(f.path, it) } })

    private fun isBelow(path: String, folder: String) = folder.isEmpty() || path.startsWith("$folder/")
}
