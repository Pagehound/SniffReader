package codes.noli.sniffreader.data.epub

import android.content.Context
import android.util.Xml
import codes.noli.sniffreader.domain.Work
import codes.noli.sniffreader.domain.unbroken
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.isRestricted
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** What an EPUB says about itself. [title] is empty when it doesn't say. */
class EpubInfo(
    val title: String, val authors: List<String>, val description: String?, val tags: List<String>,
    val series: String?, val number: Double?, val identifier: String, val cover: ByteArray?, val chapters: Int,
    /** A checksum of all that's in it: its chapters and pictures. */
    val text: String,
) {
    val work get() = Work(identifier, title, authors.firstOrNull().orEmpty(), text)
}

/** Null when it's no book we can read: damaged, empty or copy-protected. */
fun interface EpubReader { suspend fun read(file: File): EpubInfo? }

class ReadiumEpubReader(private val context: Context) : EpubReader {
    override suspend fun read(file: File): EpubInfo? = withContext(Dispatchers.IO) {
        fun refused(why: Any?): EpubInfo? { SrLog.w("epub", "refused: $why"); return null }
        try {
            if (isProtected(file)) return@withContext refused("copy-protected")
            val http = DefaultHttpClient()
            val retriever = AssetRetriever(context.contentResolver, http)
            val asset = retriever.retrieve(file).getOrElse { return@withContext refused(it.message) }
            val publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, pdfFactory = null))
                .open(asset, allowUserInteraction = false).getOrElse { asset.close(); return@withContext refused(it.message) }
            try {
                if (publication.isRestricted || publication.readingOrder.isEmpty()) return@withContext refused("restricted or without chapters")
                val opf = Opf.read(file) // The reader needs both of them.
                info(publication, opf, textOf(file, publication.linksWithRel("cover").firstOrNull()?.url()?.path))
            } finally {
                publication.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // Whatever a broken file makes a parser throw.
            refused(e.javaClass.simpleName) // Its message may name files.
        }
    }

    private suspend fun info(p: Publication, opf: Opf, text: String): EpubInfo {
        val m = p.metadata
        val series = m.belongsToSeries.firstOrNull { it.name.isNotBlank() }
        return EpubInfo(
            title = unbroken(m.title.orEmpty()),
            authors = m.authors.map { unbroken(it.name) }.filter { it.isNotEmpty() }.distinct(),
            description = m.description?.let(::plainText)?.ifBlank { null },
            tags = m.subjects.map { unbroken(it.name) }.filter { it.isNotEmpty() }.distinct(),
            series = series?.let { unbroken(it.name) }, number = series?.position,
            identifier = m.identifier?.trim().orEmpty(),
            cover = p.linksWithRel("cover").firstOrNull()?.let { p.get(it) }?.read()?.getOrElse { null },
            chapters = opf.spine.size, text = text,
        )
    }

    /**
     * Everything in the file but what's written about the book, its contents list and its cover: that's all Calibre
     * changes when it exports a book again. The pictures count too, because the chapters of a comic are all alike. From
     * the ZIP's own checksums, so nothing has to be unpacked.
     */
    private fun textOf(file: File, cover: String?): String = ZipFile(file).use { zip ->
        val all = zip.entries().asSequence().filter { e -> !e.isDirectory && e.name != "mimetype" && e.name != cover && !e.name.startsWith("META-INF/") && !e.name.endsWith(".opf", true) && !e.name.endsWith(".ncx", true) }
            .map { "${it.crc}:${it.size}" }.sorted().joinToString(",")
        MessageDigest.getInstance("MD5").digest(all.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Publishers put HTML in there. Paragraphs stay apart. */
    private fun plainText(html: String): String {
        val body = Jsoup.parse(html).body()
        body.select("br").append("\\n")
        body.select("p, div, li, h1, h2, h3").prepend("\\n")
        return body.text().replace("\\n", "\n").lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    /** Fonts may be scrambled in any book. If anything else is, only the shop's own reader can open it. */
    private fun isProtected(file: File): Boolean = ZipFile(file).use { zip ->
        val entry = zip.getEntry("META-INF/encryption.xml") ?: return false
        zip.getInputStream(entry).use { input ->
            val p = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); setInput(input, null) }
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name.substringAfter(':') == "EncryptionMethod" && p.getAttributeValue(null, "Algorithm") !in FONTS) return true
            }
        }
        false
    }

    private companion object { val FONTS = setOf("http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC") }
}
