package codes.noli.sniffreader.data.epub

import android.content.Context
import android.util.Xml
import codes.noli.sniffreader.domain.Content
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Does the reader engine accept this file? */
fun interface EpubValidator { suspend fun opens(file: File): Boolean }

class ReadiumValidator(private val context: Context) : EpubValidator {
    override suspend fun opens(file: File): Boolean = withContext(Dispatchers.IO) {
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(file).getOrElse {
            SrLog.w("epub", "${file.name}: not readable: ${it.message}")
            return@withContext false
        }
        val publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, pdfFactory = null))
            .open(asset, allowUserInteraction = false).getOrElse {
                SrLog.w("epub", "${file.name}: doesn't open: ${it.message}")
                return@withContext false
            }
        try { publication.readingOrder.isNotEmpty() } finally { publication.close() }
    }
}

/**
 * KOReader's partial MD5: 1 KiB samples at 0 and at 1024 shifted left by 0, 2, 4 … 20 bits.
 * CWA stores the same checksum for every file it hands out, and uses it to find the book.
 */
fun partialMd5(file: File): String = java.io.RandomAccessFile(file, "r").use { f -> partialMd5(f.length()) { at, into -> f.seek(at); f.read(into) } }

/** [read] fills as much of the array as it can from a position, like a file does. */
fun partialMd5(size: Long, read: (at: Long, into: ByteArray) -> Int): String {
    val md = MessageDigest.getInstance("MD5")
    for (i in -1..10) {
        val position = if (i < 0) 0L else 1024L shl (2 * i)
        if (position >= size) break
        val wanted = minOf(1024L, size - position).toInt()
        var n = 0
        while (n < wanted) {
            val rest = ByteArray(wanted - n)
            val r = read(position + n, rest)
            if (r <= 0) break
            md.update(rest, 0, r)
            n += r
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun contentOf(file: File) = Content(partialMd5(file), file.length())

/** The parts of the OPF that Readium doesn't expose. */
data class Opf(
    /** Paths in raw spine order, linear="no" items included. KOReader's DocFragment[N] is entry N-1. */
    val spine: List<String>,
    val seriesIndex: Double?,
) {
    /** 1-based, as in DocFragment[N]. */
    fun spineIndex(path: String): Int? = (spine.indexOf(path) + 1).takeIf { it > 0 }

    companion object {
        fun read(file: File): Opf = ZipFile(file).use { zip ->
            val container = zip.getEntry("META-INF/container.xml") ?: error("no container.xml")
            val path = zip.getInputStream(container).use(::rootfile) ?: error("no rootfile")
            val dir = path.substringBeforeLast('/', "")
            val manifest = HashMap<String, String>()
            val refs = ArrayList<String>()
            var index: Double? = null
            zip.getInputStream(zip.getEntry(path) ?: error("no OPF")).use { input ->
                val p = parser(input)
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    if (p.eventType != XmlPullParser.START_TAG) continue
                    when (p.name.substringAfter(':')) {
                        "item" -> manifest[p.attr("id") ?: continue] = resolve(dir, p.attr("href") ?: continue)
                        "itemref" -> refs += p.attr("idref") ?: continue
                        "meta" -> if (p.attr("name") == "calibre:series_index") index = p.attr("content")?.toDoubleOrNull()
                    }
                }
            }
            // KOReader skips spine entries that aren't in the manifest, so they don't count here either.
            Opf(refs.mapNotNull { manifest[it] }, index)
        }

        private fun rootfile(input: InputStream): String? {
            val p = parser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name.substringAfter(':') == "rootfile") return p.attr("full-path")
            }
            return null
        }

        private fun parser(input: InputStream) = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(input, null)
        }

        private fun XmlPullParser.attr(name: String): String? =
            (0 until attributeCount).firstOrNull { getAttributeName(it).substringAfter(':') == name }?.let(::getAttributeValue)

        private fun resolve(dir: String, href: String): String {
            val decoded = URLDecoder.decode(href.substringBefore('#').replace("+", "%2B"), "UTF-8")
            val parts = ArrayList<String>()
            "$dir/$decoded".split('/').forEach {
                when (it) {
                    "", "." -> {}
                    ".." -> parts.removeLastOrNull()
                    else -> parts += it
                }
            }
            return parts.joinToString("/")
        }
    }
}
