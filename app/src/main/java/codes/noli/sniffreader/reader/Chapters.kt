package codes.noli.sniffreader.reader

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.Try
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.ReadError
import org.readium.r2.shared.util.resource.Resource

/**
 * What every chapter needs before the WebView gets it. The file on disk, and so its checksum, never changes.
 *  - CWA's EPUB fixer leaves `<meta>` and `<link>` open. The WebView then shows an XML error instead of the chapter.
 *  - Books set their own font weight on paragraphs, italics and the like, which would beat the Bold setting. Headings,
 *    b and strong keep theirs.
 *  - A picture taller than the page would be cut off. Calibre's covers always are: they ask for the full width.
 *  - A picture that's empty or missing in the file would show a broken icon and its description. It's left out instead.
 */
object Chapters {
    const val BOLD = "<style>:root[style*=\"font-weight\"] :is(body, div, section, article, p, li, dd, blockquote, span, a, i, em, cite, q, small) { font-weight: inherit !important; }</style>"
    private const val PICTURES = "<script>document.addEventListener('error', function(e) { if (e.target.localName == 'img') e.target.style.display = 'none'; }, true);</script>"
    private const val FIT = "<style>img, svg { max-width: 100% !important; max-height: 95vh !important; } img { object-fit: contain; } " +
        "svg:is([width=\"100%\"], [height=\"100%\"]) { width: auto !important; height: auto !important; display: block; margin: 0 auto; }</style>"
    const val EXTRAS = BOLD + FIT + PICTURES

    private val HEAD = Regex("""(?is)<head\b[^>]*?(/)?>""")
    private val HEAD_END = Regex("""(?i)</head\s*>""")
    private val OPEN_TAG = Regex("""(?i)<(meta|link)\b((?:[^>"']|"[^"]*"|'[^']*')*?)(?<!/)>(\s*</\1\s*>)?""")

    fun isChapter(url: Url): Boolean = url.path?.lowercase().orEmpty().let { it.endsWith(".xhtml") || it.endsWith(".html") || it.endsWith(".htm") }

    /** Works on bytes, one character each, so it can't damage text in any encoding. Only the head is touched. */
    fun prepare(bytes: ByteArray): ByteArray {
        val text = bytes.toString(Charsets.ISO_8859_1)
        val start = HEAD.find(text) ?: return bytes
        if (start.groupValues[1].isNotEmpty()) { // <head/>
            return text.replaceRange(start.range, start.value.dropLast(2) + ">$EXTRAS</head>").toByteArray(Charsets.ISO_8859_1)
        }
        val end = HEAD_END.find(text, start.range.last) ?: return bytes
        val head = OPEN_TAG.replace(text.substring(start.range.last + 1, end.range.first)) { m -> "<${m.groupValues[1]}${m.groupValues[2].trimEnd()}/>" }
        return (text.substring(0, start.range.last + 1) + head + EXTRAS + text.substring(end.range.first)).toByteArray(Charsets.ISO_8859_1)
    }
}

/** A chapter as the WebView and the place lookup read it. Readium counts positions from the archive entry, so opening a book doesn't read them all. */
class ChapterResource(private val inner: Resource) : Resource by inner {
    override val sourceUrl: AbsoluteUrl? = null // Nobody may go around this and read the original.

    @Volatile private var prepared: Try<ByteArray, ReadError>? = null
    private val one = Mutex() // The page view and the place lookup may ask at the same moment.
    private suspend fun bytes() = prepared ?: one.withLock { prepared ?: inner.read().map(Chapters::prepare).also { if (it.isSuccess) prepared = it } }

    override suspend fun read(range: LongRange?): Try<ByteArray, ReadError> = bytes().map { b ->
        if (range == null) return@map b
        val from = range.first.coerceIn(0L, b.size.toLong()).toInt()
        val to = (range.last + 1).coerceIn(from.toLong(), b.size.toLong()).toInt()
        b.copyOfRange(from, to)
    }

    override suspend fun length(): Try<Long, ReadError> = bytes().map { it.size.toLong() }
}
