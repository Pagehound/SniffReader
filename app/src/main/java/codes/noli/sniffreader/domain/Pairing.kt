package codes.noli.sniffreader.domain

import java.text.Normalizer

/** What a book or a recording is called. [id] is whatever the caller tells them apart by. */
data class Called<T>(val id: T, val title: String, val authors: List<String>, val series: String?, val number: Double?, val seconds: Double = 0.0)

/**
 * Which recording belongs to which ebook, from their names alone. It only makes them one entry in the
 * library: their places are never tied by it.
 */
object Pairing {
    /** The ebook of each recording. A recording that isn't in here, or that two ebooks fit, is a book of its own. */
    fun <R, B> pairs(recordings: List<Called<R>>, ebooks: List<Called<B>>): Map<R, B> {
        val named = ebooks.map { Named(it) }
        val found = recordings.mapNotNull { r -> Named(r).let { n -> named.filter { fits(n, it) } }.singleOrNull()?.let { r to it.work.id } }
        // Two recordings of one book: the longer one gets it. The other may be abridged.
        return found.groupBy { it.second }.map { (book, own) -> own.maxBy { it.first.seconds }.first.id to book }.toMap()
    }

    /** "Lanterns Trilogy" on the one server is "The Lanterns" on the other. */
    fun sameSeries(a: String, b: String) = a.equals(b, ignoreCase = true) || series(a).let { it.isNotEmpty() && it == series(b) }

    private class Named<T>(val work: Called<T>) {
        val title = title(work.title)
        val authors = work.authors.map { words(it).toSet() }.filter { it.isNotEmpty() }
        val series = work.series?.let(::series).orEmpty()
    }

    private fun fits(r: Named<*>, b: Named<*>): Boolean {
        if (r.authors.none { x -> b.authors.any { y -> x.containsAll(y) || y.containsAll(x) } }) return false
        if (r.title.isNotEmpty() && r.title == b.title) return true
        return r.work.number != null && r.work.number == b.work.number && r.series.isNotEmpty() && r.series == b.series
    }

    private val ARTICLES = setOf("the", "a", "an")
    private val KINDS = setOf("series", "trilogy", "saga", "cycle", "book", "books")
    private val BRACKETS = Regex("\\(.*?\\)|\\[.*?]")

    private fun title(s: String) = words(s.replace(BRACKETS, "").split(Regex(":| - "))[0]).filter { it !in ARTICLES }
    private fun series(s: String) = words(s.replace(BRACKETS, "")).filter { it !in ARTICLES && it !in KINDS }
    /** Lower case, without accents and punctuation, in any script. */
    private fun words(s: String): List<String> = Regex("[\\p{L}\\p{N}]+")
        .findAll(Normalizer.normalize(s.lowercase().replace(Regex("['\u2019]"), ""), Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")).map { it.value }.toList()
}
