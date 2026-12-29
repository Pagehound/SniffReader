package codes.noli.sniffreader.reader

import android.content.Context
import codes.noli.sniffreader.data.epub.Opf
import codes.noli.sniffreader.domain.BookScale
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Restore
import codes.noli.sniffreader.domain.RestoreTarget
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.positionsByReadingOrder
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.shared.util.resource.TransformingContainer
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import java.io.File

/** A book that's open for reading. Close it when the reader is done. */
class BookFile private constructor(val publication: Publication, private val opf: Opf, val scale: BookScale) {
    /** Chapters in reading order, as decoded paths, the way [Opf.spine] has them. linear="no" entries aren't here. */
    private val chapters = publication.readingOrder.map { path(it.url()) }

    val lastChapter get() = chapters.lastIndex

    /** One line of Contents. */
    class Entry(val title: String, val depth: Int, val chapter: Int, val locator: Locator) {
        /** The id of the element it begins at. Null: at the start of the file. */
        val spot: String? get() = locator.locations.fragments.firstOrNull()?.ifEmpty { null }
    }

    val contents: List<Entry> = ArrayList<Entry>().also { all ->
        fun add(links: List<Link>, depth: Int) {
            for (link in links) {
                val chapter = chapterOf(link.url())
                val title = link.title?.trim().orEmpty()
                if (chapter != null && title.isNotEmpty()) publication.locatorFromLink(link)?.let { all += Entry(title, depth, chapter, it) }
                add(link.children, depth + 1)
            }
        }
        add(publication.tableOfContents, 0)
    }

    /**
     * Where the chapters she'd call chapters begin: lines of Contents, in reading order. Many books split one chapter
     * into several files, and some put several into one, so a file isn't a chapter. Two lines for one spot count once.
     */
    private val starts = contents.indices.sortedBy { contents[it].chapter }.distinctBy { contents[it].chapter to contents[it].spot }

    /** The lines of Contents that begin in this file. */
    fun entriesIn(chapter: Int): List<Int> = starts.filter { contents[it].chapter == chapter }
    /** The line of Contents she's under when none begins in this file, or none before her page. */
    fun entryBefore(chapter: Int): Int? = starts.lastOrNull { contents[it].chapter < chapter }

    /** The start of the next or previous chapter, seen from [entry]. Without Contents every file counts. */
    fun beside(entry: Int?, chapter: Int, by: Int): Locator? {
        if (starts.isEmpty()) return (chapter + by).takeIf { it in chapters.indices }?.let { locator(it) }
        val here = starts.indexOfLast { contents[it].chapter < chapter || contents[it].chapter == chapter && entry != null && it <= entry }
        return starts.getOrNull(here + by)?.let { contents[it].locator }
    }

    fun chapterOf(href: Url): Int? = chapters.indexOf(path(href)).takeIf { it >= 0 }

    /** What KOReader calls DocFragment[N] for this chapter. */
    fun spineIndex(chapter: Int): Int? = opf.spineIndex(chapters[chapter])

    /** Where a server record points. */
    suspend fun find(record: ServerRecord): RestoreTarget =
        withContext(Dispatchers.Default) { Restore.target(record, opf.spine, chapters, scale, ::text) }

    /** For Readium. It uses the css path only together with the quote, and the progression when it can't find the quote. */
    fun locator(chapter: Int, spot: ChapterSpot = ChapterSpot(0.0)): Locator {
        val link = publication.readingOrder[chapter]
        return Locator(link.url(), link.mediaType ?: MediaType.XHTML,
            locations = Locator.Locations(progression = spot.progression, otherLocations = if (spot.quote == null) emptyMap() else mapOf("cssSelector" to spot.css!!)),
            text = Locator.Text(before = spot.before, highlight = spot.quote))
    }

    /** A place she could have turned to: a page that shows [spot]. */
    fun place(chapter: Int, spot: ChapterSpot) = Place(locator(chapter, spot).toJSON().toString(), spineIndex(chapter), scale.inBook(chapter, spot.progression))

    /** Where a saved place is. With its words, if it was saved with them. Null when this file doesn't have that chapter. */
    fun spot(locatorJson: String): Pair<Int, ChapterSpot>? {
        val l = runCatching { JSONObject(locatorJson) }.getOrNull()?.let { Locator.fromJSON(it) } ?: return null
        val css = l.locations.otherLocations["cssSelector"] as? String
        val quote = l.text.highlight?.takeIf { css != null && it.isNotBlank() }
        return (chapterOf(l.href) ?: return null) to ChapterSpot(l.locations.progression ?: 0.0, css.takeIf { quote != null }, quote, l.text.before.takeIf { quote != null })
    }

    /** A chapter as the page shows it. */
    suspend fun text(chapter: Int): String? =
        publication.get(publication.readingOrder[chapter])?.read()?.getOrElse { null }?.decodeToString()

    fun close() = publication.close()

    companion object {
        private fun path(url: Url) = url.removeFragment().path.orEmpty()

        /** Null when the book can't be opened. The reason goes to the log. Everything slow happens here, off the main thread. */
        suspend fun open(context: Context, file: File): BookFile? = withContext(Dispatchers.IO) {
            fun refused(why: Any?): Nothing? { SrLog.w("reader", "${file.name} doesn't open: $why"); return null }
            val http = DefaultHttpClient()
            val retriever = AssetRetriever(context.contentResolver, http)
            val asset = retriever.retrieve(file).getOrElse { return@withContext refused(it.message) }
            val publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, pdfFactory = null))
                .open(asset, allowUserInteraction = false, onCreatePublication = {
                    container = TransformingContainer(container) { url, resource -> if (Chapters.isChapter(url)) ChapterResource(resource) else resource }
                }).getOrElse { asset.close(); return@withContext refused(it.message) }
            try {
                // Read now. Readium's navigator would otherwise work these out on the main thread.
                check(publication.readingOrder.isNotEmpty()) { "no chapters" }
                BookFile(publication, Opf.read(file), BookScale(publication.positionsByReadingOrder().map { it.size }))
            } catch (e: Exception) {
                publication.close()
                refused(e)
            }
        }
    }
}
