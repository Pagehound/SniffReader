package codes.noli.sniffreader.domain

@kotlinx.serialization.Serializable enum class ReadStatus { NOT_STARTED, READING, FINISHED }

/** One book as the library screens see it. */
data class LibraryBook(
    val bookId: Long,
    val title: String,
    val sortTitle: String,
    val authors: List<String>,
    val description: String? = null,
    val seriesId: Long? = null,
    val seriesName: String? = null,
    val seriesIndex: Double? = null,
    val coverPath: String? = null,
    val downloaded: Boolean = false,
    /** Not here on purpose: she removed it, or the setting left it out. */
    val absent: Boolean = false,
    val failed: Boolean = false,
    val removed: Boolean = false,
    val addedAt: Long = 0,
    val lastOpenedAt: Long? = null,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    val progress: Double = 0.0,
    val finishedAt: Long? = null,
    val serverTimestamp: Long? = null,
    /** As they are on the server. */
    val tags: List<String> = emptyList(),
    /** What she chose. Null: she hasn't. */
    val ownGenres: List<String>? = null,
    val foundGenres: List<String> = emptyList(),
    /** What counts, from [Genres.fill]. */
    val genres: List<String> = emptyList(),
    val collections: List<String> = emptyList(),
    /** False: there's only a recording. */
    val hasText: Boolean = true,
    /** Its recording, on the Audiobookshelf server. */
    val audio: Audio? = null,
    /** Her page here, as the reader saved it. */
    val locator: String? = null,
    /** How far that is. [progress] is the audio's when she has only listened. */
    val pageProgress: Double = 0.0,
    /** Only on a shelf summary. Continue must open the original ebook with the active place. */
    val readingCopyId: Long? = null,
) {
    /** The chapter of that page, as the book calls it. */
    val pageChapter: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { locator?.let { runCatching { org.json.JSONObject(it).optString("title") }.getOrNull() }?.trim()?.ifEmpty { null } }
    /** Neither its ebook nor all of its recording is on the device. */
    val removable get() = (hasText && !absent) || audio?.let { !it.local && it.here } == true
    val away get() = absent && audio?.here != true
    /** It can be opened right now, one way or the other. */
    val ready get() = downloaded || readingCopyId != null || audio?.ready == true
}

/** "Book Five: Calypso" is Book Five, where there's little room. */
fun shortChapter(name: String): String = name.split(Regex("[:.\u2013\u2014]| - "), 2)[0].trim().ifEmpty { name }.let { if (it.length > 22) it.take(21).trim() + "\u2026" else it }

/** What the one big button does for a book, everywhere it appears. */
enum class BookStep { READ, CONTINUE, GET, WAITING_FOR_WIFI, DOWNLOADING, TRY_AGAIN }

fun LibraryBook.step(online: Boolean): BookStep = when {
    readingCopyId != null -> BookStep.CONTINUE
    downloaded -> if (status == ReadStatus.READING) BookStep.CONTINUE else BookStep.READ
    absent -> BookStep.GET
    failed -> BookStep.TRY_AGAIN
    online -> BookStep.DOWNLOADING
    else -> BookStep.WAITING_FOR_WIFI
}

data class SeriesShelf(val seriesId: Long, val name: String, val sortName: String, val books: List<LibraryBook>) {
    val finishedCount get() = books.count { it.status == ReadStatus.FINISHED }
    val next get() = SeriesRules.next(books)
}

/** One author's books: their series first, then the single ones. A book by two people is on both pages. */
data class AuthorShelf(val name: String, val series: List<SeriesShelf>, val singles: List<LibraryBook>, val photo: String? = null) {
    val books get() = series.flatMap { it.books } + singles
    val finishedCount get() = books.count { it.status == ReadStatus.FINISHED }
}

/** [shared]: someone else's, for everyone. She can't change it. */
data class BookCollection(val id: Long, val name: String, val shared: Boolean, val books: List<LibraryBook>) {
    companion object {
        /** A name as it can be kept. The server marks shared ones with "(Public)" at the end, so hers can't end like that. */
        fun tidy(name: String): String {
            var t = oneLine(name)
            while (t.endsWith("(Public)", ignoreCase = true)) t = t.dropLast(8).trim()
            return t
        }
    }
}

fun oneLine(name: String) = unbroken(name).take(80).trim()

/** Without line breaks, however long it is. */
fun unbroken(text: String) = text.replace(Regex("\\s+"), " ").trim()

data class GenreShelf(val name: String, val books: List<LibraryBook>)

object Shelves {
    /** Series together and in order, single books among them by title. */
    val inShelf: Comparator<LibraryBook> = compareBy<LibraryBook> { it.seriesName?.let(::sortTitle) ?: it.sortTitle }.thenBy { it.seriesIndex ?: 0.0 }.thenBy { it.sortTitle }

    fun authors(books: List<LibraryBook>, series: List<SeriesShelf>, photos: Map<String, String> = emptyMap()): List<AuthorShelf> =
        books.flatMap { b -> b.authors.filter { it.isNotBlank() }.distinct().map { it to b } }.groupBy({ it.first }, { it.second }).map { (name, own) ->
            AuthorShelf(name, series.mapNotNull { s -> s.books.filter { it in own }.takeIf { it.isNotEmpty() }?.let { s.copy(books = it) } },
                own.filter { it.seriesId == null || it.seriesName == null }.sortedBy { it.sortTitle }, photos[name])
        }.sortedBy { sortAuthor(it.name) }

    /** The fullest ones first: that's what she reads. */
    fun genres(books: List<LibraryBook>): List<GenreShelf> =
        books.flatMap { b -> b.genres.map { it to b } }.groupBy({ it.first }, { it.second })
            .map { (name, own) -> GenreShelf(name, own.sortedWith(inShelf)) }
            .sortedWith(compareByDescending<GenreShelf> { it.books.size }.thenBy { it.name })
}

/**
 * Books are in the same series when its name is the same, so one she typed works before the server knows it. Until
 * then its id is made from the name, below zero where the server has none.
 */
class SeriesNames(server: Map<Long, String>) {
    private val names = server
    private val ids = server.entries.associate { it.value.lowercase() to it.key }
    /** [own]: what she chose, null when she hasn't, empty for no series. [heard]: its audiobook's series, which counts for a book that has none itself. */
    fun idOf(serverId: Long?, own: String?, heard: String? = null): Long? = when (val o = chosen(serverId, own, heard)) { null -> serverId; "" -> null; else -> ids[o.lowercase()] ?: made(o.lowercase()) }
    private fun made(name: String) = java.nio.ByteBuffer.wrap(java.security.MessageDigest.getInstance("SHA-256").digest(name.toByteArray())).long or Long.MIN_VALUE
    fun nameOf(serverId: Long?, own: String?, heard: String? = null): String? = when (val o = chosen(serverId, own, heard)) { null -> names[serverId]; "" -> null; else -> ids[o.lowercase()]?.let(names::get) ?: o }
    private fun chosen(serverId: Long?, own: String?, heard: String?) = own ?: heard?.takeIf { serverId == null }?.let { h -> if (h.lowercase() in ids) h else names.values.firstOrNull { Pairing.sameSeries(it, h) } ?: h }
}

object SeriesRules {
    /** A name as the server can keep it: % and _ stand for "anything" there. */
    fun tidy(name: String) = oneLine(name.replace(Regex("[%_]"), " "))

    /** After the highest whole number there is. What a book gets when she puts it in a series. */
    fun free(books: List<LibraryBook>): Double = Math.floor(books.mapNotNull { it.seriesIndex }.maxOrNull() ?: 0.0) + 1

    /** By number, then title. A book without a number sorts last. */
    val order: Comparator<LibraryBook> =
        compareBy<LibraryBook> { it.seriesIndex == null }.thenBy { it.seriesIndex }.thenBy { it.sortTitle }

    /** The first unfinished book after the last finished one. Failing that, the first unfinished book. */
    fun next(books: List<LibraryBook>): LibraryBook? {
        val sorted = books.sortedWith(order)
        val lastFinished = sorted.indexOfLast { it.status == ReadStatus.FINISHED }
        return sorted.drop(lastFinished + 1).firstOrNull() ?: sorted.firstOrNull { it.status != ReadStatus.FINISHED }
    }

    /** Only report a gap supported by a later numbered volume. Never invent a sequel. */
    fun missingAfter(book: LibraryBook, books: List<LibraryBook>): Int? {
        val index = book.seriesIndex?.takeIf { it == Math.rint(it) } ?: return null
        return (index.toInt() + 1).takeIf { n ->
            books.any { (it.seriesIndex ?: 0.0) > n } && books.none { it.seriesIndex == n.toDouble() }
        }
    }

    /** 1.0 shows as "1", 1.5 as "1.5". */
    fun number(index: Double): String =
        if (index == Math.rint(index)) index.toLong().toString()
        else java.math.BigDecimal(index.toString()).stripTrailingZeros().toPlainString()

    fun shelves(books: List<LibraryBook>, sortNames: Map<Long, String>): List<SeriesShelf> =
        books.filter { it.seriesId != null && it.seriesName != null }
            .groupBy { it.seriesId!! }
            .map { (id, b) -> SeriesShelf(id, b.first().seriesName!!, sortNames[id] ?: sortTitle(b.first().seriesName!!), b.sortedWith(order)) }
            .sortedBy { it.sortName }
}

/**
 * Books opened here come first, by our clock. The rest follow, by the server's clock, then by date added.
 * The two clocks are never compared: CWA's timestamps are hours off.
 */
object Recency {
    private fun by(ours: (LibraryBook) -> Long?): Comparator<LibraryBook> =
        compareBy<LibraryBook> { ours(it) == null }
            .thenByDescending { ours(it) ?: 0 }
            .thenBy { it.serverTimestamp == null }
            .thenByDescending { it.serverTimestamp ?: 0 }
            .thenByDescending { it.addedAt }
            .thenBy { it.sortTitle }

    val opened = by { it.lastOpenedAt }
    val finished = by { it.finishedAt }

    /**
     * What Home offers first: the book she's reading, or else the next one in a series she finished a book in.
     * Only books on the device count, and recordings whose server answered. When a next book isn't here, another series gets its turn; nothing is skipped.
     */
    fun hero(books: List<LibraryBook>): LibraryBook? {
        books.filter { it.status == ReadStatus.READING && it.ready }.minWithOrNull(opened)?.let { return it }
        val bySeries = books.filter { it.seriesId != null }.groupBy { it.seriesId }
        return books.filter { it.status == ReadStatus.FINISHED && it.seriesId != null }
            .sortedWith(finished)
            .firstNotNullOfOrNull { finished -> SeriesRules.next(bySeries.getValue(finished.seriesId))?.takeIf { it.ready } }
    }
}

enum class Shelf { ALL, NOT_STARTED, IN_PROGRESS, FINISHED }

/** Match the formats visible in this scope, independently of downloads and narration timings. */
enum class BookFormat { ALL, EBOOK, AUDIOBOOK, BOTH, MISSING_EBOOK, MISSING_AUDIOBOOK;

    fun matches(book: LibraryBook) = when (this) {
        ALL -> true
        EBOOK -> book.hasText
        AUDIOBOOK -> book.audio != null
        BOTH -> book.hasText && book.audio != null
        MISSING_EBOOK -> !book.hasText && book.audio != null
        MISSING_AUDIOBOOK -> book.hasText && book.audio == null
    }
}

/** A book on its way is as good as here. */
enum class Where { ANYWHERE, HERE, ELSEWHERE;
    fun of(books: List<LibraryBook>) = when (this) {
        ANYWHERE -> books
        HERE -> books.filter { !it.away }
        ELSEWHERE -> books.filter { it.away }
    }
}

fun Shelf.of(books: List<LibraryBook>) = when (this) {
    Shelf.ALL -> books
    Shelf.NOT_STARTED -> books.filter { it.status == ReadStatus.NOT_STARTED }
    Shelf.IN_PROGRESS -> books.filter { it.status == ReadStatus.READING }
    Shelf.FINISHED -> books.filter { it.status == ReadStatus.FINISHED }
}

enum class BookSort { TITLE, AUTHOR, RECENT, NEWEST;

    fun sort(books: List<LibraryBook>): List<LibraryBook> = when (this) {
        RECENT -> books.sortedWith(Recency.opened)
        NEWEST -> books.sortedWith(compareByDescending<LibraryBook> { it.addedAt }.thenBy { it.sortTitle })
        TITLE -> books.sortedBy { it.sortTitle }
        AUTHOR -> books.sortedWith(compareBy<LibraryBook> { sortAuthor(it.authors.firstOrNull()) }
            .thenBy { it.seriesName ?: "" }.thenBy { it.seriesIndex ?: Double.MAX_VALUE }.thenBy { it.sortTitle })
    }
}

/** "The Iliad" sorts under I. */
fun sortTitle(title: String): String =
    title.trim().lowercase().replace(Regex("^(the|a|an)\\s+"), "").trimStart('"', '\'', '“', '‘')

/** "Mira Barron" sorts under B. */
fun sortAuthor(name: String?): String {
    val parts = name.orEmpty().trim().lowercase().split(Regex("\\s+"))
    return (listOf(parts.last()) + parts.dropLast(1)).joinToString(" ")
}
