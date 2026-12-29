package codes.noli.sniffreader.domain

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/** A place in a book as the reader reports it. [spineIndex] is 1-based and counts linear="no" items. */
@kotlinx.serialization.Serializable data class Place(val locatorJson: String, val spineIndex: Int?, val totalProgression: Double)

/**
 * Turns a place inside a chapter into a place in the book and back, exactly.
 * [counts] are Readium's position counts, one per chapter in reading order. Its own totalProgression is rounded up
 * to the next position, so it can't be used for this.
 */
class BookScale(private val counts: List<Int>) {
    private val total = counts.sum().coerceAtLeast(1)
    fun size(chapter: Int) = counts[chapter]
    private fun before(chapter: Int) = counts.take(chapter).sum()

    fun inBook(chapter: Int, progression: Double): Double = (before(chapter) + progression * counts[chapter]) / total

    fun inChapter(chapter: Int, percentage: Double): Double =
        if (counts[chapter] == 0) 0.0 else ((percentage * total - before(chapter)) / counts[chapter]).coerceIn(0.0, 1.0)

    fun chapterAt(percentage: Double): Int {
        val position = percentage * total
        var seen = 0
        counts.forEachIndexed { i, n -> seen += n; if (position < seen) return i }
        return counts.indexOfLast { it > 0 }.coerceAtLeast(0)
    }
}

/** KOReader's position, such as /body/DocFragment[37]/body/p[31]/text().12. SniffReader writes only the first part. */
data class Xpointer(val fragment: Int, val path: List<Step>, val offset: Int) {
    /** [index] is 1-based and counts siblings of the same name. */
    data class Step(val name: String, val index: Int)

    companion object {
        // KOReader leaves an index out when there's only one.
        private val WHOLE = Regex("""^/body/DocFragment(?:\[(\d+)])?(/.*?)?(?:\.(\d+))?$""")
        private val STEP = Regex("""^([^\[\]/]+?)(?:\[(\d+)])?$""")

        /** Null for anything KOReader wouldn't write, numbers too big to be real included. */
        fun parse(text: String): Xpointer? {
            val (fragment, path, offset) = WHOLE.find(text)?.destructured ?: return null
            val steps = path.split('/').filter { it.isNotEmpty() }.map { part ->
                val (name, index) = STEP.find(part)?.destructured ?: return null
                Step(name, index(index) ?: return null)
            }
            return Xpointer(index(fragment) ?: return null, steps, if (offset.isEmpty()) 0 else offset.toIntOrNull() ?: return null)
        }

        private fun index(digits: String): Int? = if (digits.isEmpty()) 1 else digits.toIntOrNull()?.takeIf { it > 0 }
    }
}

/** A spot inside a chapter. Without a [quote] only [progression] can be used. */
data class ChapterSpot(val progression: Double, val css: String? = null, val quote: String? = null, val before: String? = null)

/**
 * Finds KOReader's positions in a chapter. Offsets follow crengine’s counting rules.
 */
object ChapterText {
    private const val QUOTE = 40
    private const val BEFORE = 30
    private val INLINE = ("a abbr acronym b bdi bdo big br cite code data del dfn em font i img ins kbd label mark q ruby s samp small span " +
        "strike strong sub sup svg time tt u var wbr").split(' ').toSet()

    /** Finds what [pointer] points at. Null when the chapter doesn't have it. [xhtml] is the repaired chapter. */
    fun find(xhtml: String, pointer: Xpointer): ChapterSpot? {
        if (pointer.path.isEmpty()) return null
        val body = body(xhtml) ?: return null

        var node: Node = body.parent() as Element
        for (step in pointer.path) {
            val parent = node as? Element ?: return null
            node = if (step.name != "text()") parent.children().filter { it.localName() == step.name.lowercase() }.getOrNull(step.index - 1) ?: return null
            else countedTexts(parent).getOrNull(step.index - 1) ?: break // The paragraph is still right.
        }
        // On an element the number counts children, not letters. KOReader writes 0 there; anything else is too rare to trust.
        if (node is Element && pointer.path.last().name != "text()" && pointer.offset > 0) return null

        val all = ArrayList<TextNode>()
        collect(body, all)
        val total = all.sumOf { it.wholeText.length }.coerceAtLeast(1)
        // An element stands for its first text. An image has none.
        var text = node as? TextNode ?: all.firstOrNull { !it.isBlank && it.isInside(node) }
            ?: return ChapterSpot(all.takeWhile { it.comesBefore(node) }.sumOf { it.wholeText.length }.toDouble() / total)
        var start = if (node is TextNode) unsqueezed(text.wholeText, pointer.offset) else 0
        // From an empty line, or the end of a piece of text, the next words are the ones to look for.
        for (next in listOf(text) + all.dropWhile { it !== text }.drop(1)) {
            val from = next.wholeText.withIndex().indexOfFirst { (i, c) -> (next !== text || i >= start) && !c.isWhitespace() }
            if (from >= 0) { text = next; start = from; break }
        }
        val progression = (all.takeWhile { it !== text }.sumOf { it.wholeText.length } + start).toDouble() / total
        return spot(text, start, progression, body)
    }

    private fun spot(text: TextNode, start: Int, progression: Double, body: Element): ChapterSpot {
        val quote = text.wholeText.substring(start).take(QUOTE)
        return if (quote.isBlank()) ChapterSpot(progression)
        else ChapterSpot(progression, css(text.parent() as Element, body), quote, text.wholeText.substring(0, start).takeLast(BEFORE))
    }

    // ---- for the voice ----

    /** A repaired chapter as one text, and places in it. Read once for several questions. */
    class Chapter(xhtml: String) {
        private val body = body(xhtml)
        private val texts = ArrayList<TextNode>()
        private val starts = ArrayList<Int>() // In [plain].
        private val real = ArrayList<Int>() // In the text itself, the way positions in a chapter count.
        private var total = 0

        /** All its words. Where a paragraph or a line ends there's a [BREAK], so that two words never become one. */
        val plain: String = StringBuilder().also { all ->
            var apart = false
            fun walk(node: Node) {
                for (child in node.childNodes()) if (child is TextNode) {
                    if (apart && all.isNotEmpty()) all.append(BREAK)
                    apart = false
                    texts += child; starts += all.length; real += total
                    total += child.wholeText.length
                    all.append(child.wholeText)
                } else if (child is Element) {
                    val name = child.localName()
                    if (name in SILENT) { val hidden = ArrayList<TextNode>(); collect(child, hidden); total += hidden.sumOf { it.wholeText.length }; continue }
                    val own = name !in INLINE || name in BREAKS
                    if (own) apart = true
                    walk(child)
                    if (own) apart = true
                }
            }
            body?.let(::walk)
        }.toString()

        /** For a place in [plain], to be looked for on a page. */
        fun spot(offset: Int): ChapterSpot {
            val t = starts.indexOfLast { it <= offset }
            if (t < 0 || body == null) return ChapterSpot(0.0)
            val at = (offset - starts[t]).coerceAtMost(texts[t].wholeText.length)
            return spot(texts[t], at, (real[t] + at).toDouble() / total.coerceAtLeast(1), body)
        }

        /** Where [spot] is in [plain]. With words it's the place that has them, and the nearest one if there are several. Without, it's as good as a position in a chapter is. */
        fun offset(spot: ChapterSpot): Int {
            val words = spot.quote?.let { spot.before.orEmpty() + it }
            val found = if (words == null) null else texts.indices.flatMap { t ->
                generateSequence(texts[t].wholeText.indexOf(words).takeIf { it >= 0 }) { from -> texts[t].wholeText.indexOf(words, from + 1).takeIf { it >= 0 } }.map { t to it + spot.before.orEmpty().length }
            }.minByOrNull { (t, at) -> Math.abs((real[t] + at).toDouble() / total.coerceAtLeast(1) - spot.progression) }
            if (found != null) return starts[found.first] + found.second
            val at = (spot.progression * total).toInt()
            val t = real.indexOfLast { it <= at }
            return if (t < 0) 0 else starts[t] + (at - real[t]).coerceAtMost(texts[t].wholeText.length)
        }
    }

    private fun body(xhtml: String): Element? = // A browser reads every line ending as \n. The quote has to match the page.
        Jsoup.parse(xhtml.replace("\r\n", "\n").replace('\r', '\n'), "", Parser.xmlParser()).children().firstOrNull { it.localName() == "html" }?.children()?.firstOrNull { it.localName() == "body" }

    /** Between two paragraphs. Nothing in a book has it. */
    const val BREAK = '\u2029'
    private val SILENT = setOf("script", "style", "template")
    private val BREAKS = setOf("br", "img", "svg", "sup")

    /** The pieces of text KOReader counts: all but the blank ones that open a block or touch one. */
    private fun countedTexts(parent: Element): List<TextNode> {
        val nodes = parent.childNodes().filter { it is TextNode || it is Element }
        fun isBlock(node: Node?) = node is Element && node.localName() !in INLINE
        return nodes.filterIndexed { i, node ->
            node is TextNode && !(node.isBlank && (i == 0 && isBlock(parent) || isBlock(nodes.getOrNull(i - 1)) || isBlock(nodes.getOrNull(i + 1))))
        }.map { it as TextNode }
    }

    /** KOReader counts a run of spaces and line breaks as one character. This is the real index for its [offset]. */
    private fun unsqueezed(text: String, offset: Int): Int {
        var counted = 0
        for (i in text.indices) {
            if (i > 0 && text[i] in SPACES && text[i - 1] in SPACES) continue
            if (counted == offset) return i
            counted++
        }
        return text.length
    }
    private const val SPACES = " \t\r\n"

    private fun css(element: Element, body: Element): String =
        generateSequence(element) { it.parent() }.takeWhile { it !== body }.toList().reversed().joinToString("") { e ->
            " > ${e.localName()}:nth-of-type(${1 + generateSequence(e.previousElementSibling()) { it.previousElementSibling() }.count { it.localName() == e.localName() }})"
        }.let { "body$it" }

    private fun Element.localName() = tagName().substringAfter(':').lowercase()

    private fun collect(node: Node, into: MutableList<TextNode>) {
        for (child in node.childNodes()) if (child is TextNode) into += child else collect(child, into)
    }

    private fun Node.isInside(ancestor: Node): Boolean = generateSequence(parentNode()) { it.parentNode() }.any { it === ancestor }

    /** In document order. */
    private fun Node.comesBefore(other: Node): Boolean {
        val mine = trail(this); val theirs = trail(other)
        for (i in 0 until minOf(mine.size, theirs.size)) if (mine[i] != theirs[i]) return mine[i] < theirs[i]
        return mine.size < theirs.size
    }

    private fun trail(node: Node) = generateSequence(node) { it.parentNode() }.map { it.siblingIndex() }.toList().reversed()
}

/** Where to open: a chapter in reading order, and a spot in it. */
data class RestoreTarget(val chapter: Int, val spot: ChapterSpot)

object Restore {
    /**
     * Turns a server record into a place.
     * [spine] is the raw spine and [chapters] the reading order, both as paths. [chapterText] returns a repaired chapter.
     */
    suspend fun target(record: ServerRecord, spine: List<String>, chapters: List<String>, scale: BookScale, chapterText: suspend (Int) -> String?): RestoreTarget {
        val pointer = Xpointer.parse(record.progress)
        val chapter = pointer?.let { spine.getOrNull(it.fragment - 1) }?.let { chapters.indexOf(it) }?.takeIf { it >= 0 }
        if (pointer == null || chapter == null) {
            val c = scale.chapterAt(record.percentage)
            return RestoreTarget(c, ChapterSpot(scale.inChapter(c, record.percentage)))
        }
        val spot = if (pointer.path.isEmpty()) null else chapterText(chapter)?.let { ChapterText.find(it, pointer) }
        return RestoreTarget(chapter, spot ?: ChapterSpot(scale.inChapter(chapter, record.percentage)))
    }
}
