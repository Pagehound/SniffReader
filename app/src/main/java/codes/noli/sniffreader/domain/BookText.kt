package codes.noli.sniffreader.domain

import java.text.Normalizer
import java.util.BitSet
import kotlin.math.roundToLong

/** A word that was heard, and the second of the recording it began at. */
data class Heard(val word: String, val at: Double)

/** A second of the recording, and the word of the book that's spoken there. */
data class Spoken(val at: Double, val word: Int)

/** Where the voice begins for a word she wants to hear, and the word that's known to be spoken there. Null: it begins a little early, because nobody knows where the word is exactly. */
data class Begin(val at: Double, val word: Int?)

/** Words as they're compared: small letters, no accents, no punctuation. */
object Words {
    /** Goes up when the same text gets other words or other numbers, here or in [ChapterText]. What was found out before doesn't count then. */
    const val VERSION = 1

    fun of(text: String): List<String> = ArrayList<String>().also { all -> each(text) { word, _ -> all += word } }

    /** Every word of [text] with the place of its first letter. An apostrophe belongs to it only with letters on both sides. */
    fun each(text: String, found: (String, Int) -> Unit) {
        val word = StringBuilder()
        var start = 0
        var pending = false // An apostrophe, and nothing after it yet.
        var quoted = false
        fun end() { if (word.isNotEmpty()) found(word.toString(), start); word.setLength(0); pending = false; quoted = false }
        fun next(c: Char, at: Int) {
            if (c == '\'' && word.isNotEmpty() && !pending && !quoted) { pending = true; return }
            if (c !in 'a'..'z' && (c !in '0'..'9' || pending || quoted)) end()
            if (c !in 'a'..'z' && c !in '0'..'9') return
            if (word.isEmpty()) start = at
            if (pending) { word.append('\''); pending = false; quoted = true }
            word.append(c)
        }
        for ((i, c) in text.withIndex()) when {
            c < '\u0080' -> next(c.lowercaseChar(), i)
            c == '\u2019' -> next('\'', i)
            Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> {} // The accent of the letter before it.
            Character.isSurrogate(c) -> end()
            else -> for (p in Normalizer.normalize(c.toString(), Normalizer.Form.NFKD).lowercase()) if (Character.getType(p) != Character.NON_SPACING_MARK.toInt()) next(p, i)
        }
        end()
    }
}

/**
 * All words of a book in reading order, to find what was heard in them. A chapter here is a file of the book, given as
 * its plain text ([ChapterText.plain]). Built once per open book and kept only while it's needed: about 40 bytes a word.
 */
class BookText(chapters: List<String>) {
    private val ids = HashMap<String, Int>()
    private val words: IntArray
    /** Where each word begins in its chapter's text. */
    private val offsets: IntArray
    /** The first word of each chapter, and after the last one the number of words. */
    private val starts = IntArray(chapters.size + 1)
    private val lengths = IntArray(chapters.size) { chapters[it].length }

    init {
        var w = IntArray(100_000); var o = IntArray(100_000); var n = 0
        for ((c, text) in chapters.withIndex()) {
            starts[c] = n
            Words.each(text) { word, at ->
                if (n == w.size) { w = w.copyOf(n * 2); o = o.copyOf(n * 2) }
                w[n] = ids.getOrPut(word) { ids.size }; o[n++] = at
            }
        }
        starts[chapters.size] = n
        words = w.copyOf(n); offsets = o.copyOf(n)
    }

    val size get() = words.size
    val chapters get() = lengths.size

    fun chapterOf(word: Int): Int = starts.binarySearch(word).let { if (it >= 0) lastStart(it) else -it - 2 }.coerceIn(0, lengths.lastIndex.coerceAtLeast(0))
    /** Chapters without words begin at the same one. The word belongs to the last of them. */
    private fun lastStart(i: Int): Int { var c = i; while (c + 1 < starts.size - 1 && starts[c + 1] == starts[c]) c++; return c }
    fun offsetOf(word: Int): Int = offsets[word]
    fun wordsOf(chapter: Int): IntRange = starts[chapter] until starts[chapter + 1]

    /** Visit the exact tokens used by the reader, including empty spine entries. No second copy of the text. */
    internal fun eachChapter(use: (chapter: Int, words: Sequence<String>) -> Unit) {
        val dictionary = Array(ids.size) { "" }
        for ((word, id) in ids) dictionary[id] = word
        for (chapter in 0 until chapters) use(chapter, wordsOf(chapter).asSequence().map { dictionary[words[it]] })
    }

    /** The word at [offset] of a chapter's text, or the next one. Null after the last word of the chapter. */
    fun wordAt(chapter: Int, offset: Int): Int? {
        var lo = starts[chapter]; var hi = starts[chapter + 1]
        while (lo < hi) { val m = (lo + hi) ushr 1; if (offsets[m] < offset) lo = m + 1 else hi = m }
        return lo.takeIf { it < starts[chapter + 1] }
    }
    /** The last word that begins before [offset]. Null when there's none in the chapter. */
    fun wordBefore(chapter: Int, offset: Int): Int? = ((wordAt(chapter, offset) ?: starts[chapter + 1]) - 1).takeIf { it >= starts[chapter] }

    /** The first words of the paragraphs, all of them in order. */
    private val paragraphs = IntArray(chapters.sumOf { t -> t.count { it == ChapterText.BREAK } + 1 }).let { all ->
        var n = 0
        for ((c, text) in chapters.withIndex()) {
            var at = 0
            while (at >= 0) { wordAt(c, at)?.let { if (n == 0 || all[n - 1] != it) all[n++] = it }; at = text.indexOf(ChapterText.BREAK, at).let { if (it < 0) -1 else it + 1 } }
        }
        all.copyOf(n)
    }
    /** The first word of the paragraph that has [word]. */
    fun paragraphOf(word: Int): Int = paragraphs.binarySearch(word).let { paragraphs.getOrElse(if (it >= 0) it else -it - 2) { 0 } }

    // ---- finding ----

    private val next by lazy { index(1) }
    private val skip by lazy { index(2) }

    /** Pairs of words, sorted, with their places. */
    private class Index(val keys: LongArray, val places: IntArray)

    private fun index(d: Int): Index {
        val n = (words.size - d).coerceAtLeast(0)
        // Two words of 20 bits and a place of 24 in one number, so one sort does it.
        val packed = LongArray(n) { (words[it].toLong() shl 44) or (words[it + d].toLong() shl 24) or it.toLong() }
        packed.sort()
        return Index(LongArray(n) { packed[it] ushr 24 }, IntArray(n) { (packed[it] and 0xFFFFFF).toInt() })
    }

    /** Pairs that are all over the book say nothing. */
    private inline fun Index.each(a: Int, b: Int, f: (place: Int, count: Int) -> Unit) {
        val key = (a.toLong() shl 20) or b.toLong()
        var i = keys.binarySearch(key)
        if (i < 0) return
        while (i > 0 && keys[i - 1] == key) i--
        var e = i
        while (e < keys.size && keys[e] == key && e - i <= COMMON) e++
        if (e - i <= COMMON) for (k in i until e) f(places[k], e - i)
    }

    /** What speaks for a place: how much, and which of the heard words. */
    private class Votes { var sum = 0.0; val by = BitSet() }

    /**
     * Where these words are in the book. Pairs of neighbours vote for a place, then the best one is aligned word by word.
     * Null unless it's sure: enough of them fit, and no other place fits as well (Homer repeats whole lines). Two places
     * close by can both be right: a dramatized recording leaves out a few words every now and then, and goes on after them.
     * Then each has heard words of its own.
     */
    fun find(heard: List<Heard>, near: IntRange? = null): List<Spoken>? {
        if (heard.size < LEAST) return null
        val h = IntArray(heard.size) { ids[heard[it].word] ?: -1 }
        val votes = HashMap<Int, Votes>()
        for ((index, d) in listOf(next to 1, skip to 2)) for (i in 0 until h.size - d) {
            if (h[i] < 0 || h[i + d] < 0) continue
            index.each(h[i], h[i + d]) { p, count -> if (near == null || p in near) votes.getOrPut(Math.floorDiv(p - i, BLOCK)) { Votes() }.run { sum += 1 / Math.sqrt(count.toDouble()); by.set(i); by.set(i + d) } }
        }
        if (votes.isEmpty()) return null
        val score = votes.mapValues { (k, v) -> v.sum + .7 * (votes[k - 1]?.sum ?: 0.0) + .7 * (votes[k + 1]?.sum ?: 0.0) }
        val best = score.maxByOrNull { it.value }!!
        fun by(k: Int) = BitSet().also { all -> for (x in k - 1..k + 1) votes[x]?.let { all.or(it.by) } }
        val own = by(best.key)
        for ((k, v) in score) if (Math.abs(k - best.key) > 3 && best.value < CLEAR * v) {
            if (Math.abs(k - best.key) * BLOCK > LEFT_OUT) return null
            val same = by(k); val n = same.cardinality(); same.and(own)
            if (same.cardinality() * 2 > minOf(n, own.cardinality())) return null
        }
        val from = (best.key * BLOCK - 20 - LEFT_OUT).coerceIn(0, words.size)
        val pairs = align(h, from, (best.key * BLOCK + h.size + 40 + LEFT_OUT).coerceIn(from, words.size))
        if (pairs.size < LEAST || pairs.size < ENOUGH * h.size) return null
        return pairs.map { (i, j) -> Spoken(heard[i].at, j) }
    }

    /** The best fit of [a] in a stretch of the book. A word that's left out costs half of what one that fits brings, and many of them in one place little more than three: so it goes on after them only with four or more that fit. */
    private fun align(a: IntArray, from: Int, to: Int): List<Pair<Int, Int>> {
        val s = Array(a.size + 1) { IntArray(to - from + 1) }
        val left = Array(a.size + 1) { IntArray(to - from + 1) { NEVER } } // The book's words up to here are left out.
        fun fit(i: Int, j: Int) = if (a[i - 1] == words[from + j - 1]) FITS else -MISSES
        var bi = 0; var bj = 0
        for (i in 1..a.size) for (j in 1..to - from) {
            left[i][j] = maxOf(s[i][j - 1] - SKIPS, left[i][j - 1] - 1)
            s[i][j] = maxOf(maxOf(0, s[i - 1][j - 1] + fit(i, j)), maxOf(s[i - 1][j], s[i][j - 1]) - MISSES, left[i][j])
            if (s[i][j] > s[bi][bj]) { bi = i; bj = j }
        }
        val out = ArrayList<Pair<Int, Int>>()
        var i = bi; var j = bj
        while (i > 0 && j > 0 && s[i][j] > 0) when (s[i][j]) {
            s[i - 1][j - 1] + fit(i, j) -> { if (fit(i, j) > 0) out += i - 1 to from + j - 1; i--; j-- }
            s[i - 1][j] - MISSES -> i--
            s[i][j - 1] - MISSES -> j--
            else -> { while (left[i][j] != s[i][j - 1] - SKIPS) j--; j-- }
        }
        return out.asReversed()
    }

    companion object {
        /** Checked with 240 samples of 20 recordings. */
        const val LEAST = 6
        private const val ENOUGH = .45
        private const val CLEAR = 1.1
        private const val BLOCK = 8
        private const val COMMON = 400
        /** Words that a recording may leave out in one place without being somewhere else. */
        private const val LEFT_OUT = 200
        private const val FITS = 40
        private const val MISSES = 20
        private const val SKIPS = 120
        private const val NEVER = -1_000_000
    }
}

/**
 * Words of the book with the seconds they were heard at, both going up: a sample, or a whole recording. What's between
 * two of them is known only if they're close together, so it's never further than that from something that was heard.
 * Whatever turns a page or saves a place goes by this, and never by the pace.
 */
class Known(
    private val words: IntArray,
    private val seconds: DoubleArray,
    /** A supplied map is authoritative, including where it has no answer. Half-open start and end pairs. */
    private val gaps: DoubleArray? = null,
) {
    constructor(h: List<Spoken>) : this(IntArray(h.size) { h[it].word }, DoubleArray(h.size) { h[it].at })

    val mapped get() = gaps != null
    @Volatile private var retired = false
    internal fun retire() { retired = true }
    internal suspend fun current(): Boolean = !retired && (checkMap?.invoke() != false) && !retired
    internal var checkMap: (suspend () -> Boolean)? = null

    /** The first point whose word is [word] or a later one. */
    private fun from(word: Int): Int = words.binarySearch(word).let { if (it >= 0) it else -it - 1 }
    /** The first point after [second]. Several words can have the same one. */
    private fun after(second: Double): Int { var lo = 0; var hi = seconds.size; while (lo < hi) { val m = (lo + hi) ushr 1; if (seconds[m] > second) hi = m else lo = m + 1 }; return lo }
    /** Are this point and the one before it close together? */
    private fun isClose(i: Int) = i in 1 until words.size && seconds[i] - seconds[i - 1] <= SECONDS && words[i] - words[i - 1] <= WORDS

    /** Is there more time between this point and the one before it than its words need? Then there's a pause in it, and nobody knows after which of them. */
    private fun hasPause(i: Int) = words[i] > words[i - 1] + 1 && seconds[i] - seconds[i - 1] > (words[i] - words[i - 1]) / Seek.PACE + PAUSE

    /** The second at which [word] begins. */
    fun secondOf(word: Int): Double? {
        if (retired) return null
        val i = from(word)
        if (i < words.size && words[i] == word) return seconds[i]
        if (mapped) return null
        // In a gap with a pause it could be on either side of it.
        return if (isClose(i) && !hasPause(i)) seconds[i - 1] + (word - words[i - 1]).toDouble() / (words[i] - words[i - 1]) * (seconds[i] - seconds[i - 1]) else null
    }

    /** The word that's spoken at [second]. In a pause, or where the recording leaves something out, it's the one before. */
    fun wordAt(second: Double): Int? {
        if (retired || !second.isFinite()) return null
        // Pagehound resolves positions to the nearest whole millisecond before consulting its cues.
        val time = if (mapped) (second * 1000).roundToLong() / 1000.0 else second
        val i = after(time); if (i == 0) return null
        if (gaps != null) {
            // Hold only the most recent verified word. After a gap even that must wait for a new anchor.
            val at = seconds[i - 1]
            val boundaries = gaps.binarySearch(time).let { if (it < 0) -it - 1 else it + 1 }
            if (boundaries % 2 != 0 || boundaries > 0 && at < gaps[boundaries - 1]) return null
            // Version 1 also ends coverage one millisecond after a lone anchor or the final word.
            if (time > at && (i == words.size || words[i] - words[i - 1] > WORDS ||
                    ((seconds[i] - at) * 1000).roundToLong() > 5000)) return null
            return words[i - 1]
        }
        if (i == words.size) return null
        if (words[i] == words[i - 1] + 1) return words[i - 1]
        if (seconds[i] - seconds[i - 1] <= SECONDS && words[i] - words[i - 1] > WORDS) return words[i - 1]
        return if (isClose(i)) (words[i - 1] + ((second - seconds[i - 1]) / (seconds[i] - seconds[i - 1]) * (words[i] - words[i - 1])).toInt()).coerceAtMost(words[i] - 1) else null
    }
    /** Between which words the voice is at [second]: one of them if that's known, and all that's left out if the recording does that there. */
    fun between(second: Double): IntRange? {
        val w = wordAt(second) ?: return null; val i = after(second)
        if (mapped) return w..w
        return if (words[i] - words[i - 1] > WORDS) words[i - 1]..words[i] else w..w
    }

    /** The word, or what was heard just before, or right after. Only for a sample: what lies between has to have been listened to. Nothing if that's longer ago: then nobody knows what has been read since. */
    fun wordNear(second: Double): Int? = wordAt(second) ?: if (mapped) null else after(second).let { i ->
        if (i > 0 && second - seconds[i - 1] <= BEFORE) words[i - 1] else if (i < words.size && seconds[i] - second <= AFTER) words[i] else null
    }

    /**
     * Where the voice has to begin so that nothing of the page from [word] on is missed. A word that isn't known lies
     * between two that were heard. If there was no time to read what's between them, it's left out, and the later one is
     * next. If there was, there may be music, a title or somebody who's hard to understand: then as early as the word can
     * be, if everything before it is read as fast as anybody reads. Only for what was listened to all the way.
     */
    fun begin(word: Int): Begin? {
        if (mapped) return secondOf(word)?.let { Begin(it, word) }
        val i = from(word)
        if (i < words.size && words[i] == word) return Begin(seconds[i], word)
        if (i == 0 || i == words.size) return null
        secondOf(word)?.let { return Begin(it, word) }
        val a = Spoken(seconds[i - 1], words[i - 1]); val b = Spoken(seconds[i], words[i])
        if (b.at - a.at < (b.word - a.word) * FAST) return Begin(b.at, b.word).takeIf { b.word - word <= TWO_PAGES }
        if (word - a.word > A_FEW || b.word - word > A_FEW || b.at - a.at > A_BREAK) return null
        return Begin((a.at + A_WORD + (word - a.word - 1) * FAST).coerceAtMost(b.at), null)
    }

    /** When a word is over, when the one after it begins, and the next one that was heard. */
    class Over(val ends: Double, val begins: Double, val next: Int)

    /** Null if it isn't known. If a recording leaves out the end of a page, the voice still passes it, in the moment before it goes on. */
    fun over(word: Int): Over? {
        if (mapped) return null // A mapped turn waits for the first verified word on the next page.
        val i = from(word + 1); if (i == 0 || i == words.size) return null
        val a = words[i - 1]; val b = words[i]; val t = seconds[i - 1]; val u = seconds[i]
        if (b > word + 1 && u - t > BEFORE) return null
        // Between two heard words there's no pause as a rule. Between two chapters there is. So the next words begin only just before the later one, as if the rest was read fast.
        val isPause = hasPause(i) || b - a > WORDS
        val begins = if (isPause) (u - minOf((b - word - 1) * FAST, 1.5)).coerceAtLeast(t) else t + (word + 1.0 - a) / (b - a) * (u - t)
        val ends = if (a == word) t + A_WORD else if (isPause) begins else t + (word - a).toDouble() / (b - a) * (u - t)
        return Over(ends.coerceAtMost(begins), begins, b)
    }

    /** The nearest points at least [apart] seconds away from where [word] would be, to look between them. */
    fun around(word: Int, apart: Double): Pair<Spoken?, Spoken?> {
        val i = from(word); val at = seconds.getOrNull(i)?.let { b -> if (i > 0) (seconds[i - 1] + b) / 2 else b } ?: seconds.lastOrNull() ?: return null to null
        val a = after(at - apart) - 1; val b = after(at + apart)
        return words.getOrNull(a)?.let { Spoken(seconds[a], it) } to words.getOrNull(b)?.let { Spoken(seconds[b], it) }
    }
    /** The last one before [word]. */
    fun before(word: Int): Spoken? = (from(word) - 1).let { i -> words.getOrNull(i)?.let { Spoken(seconds[i], it) } }

    companion object {
        const val SECONDS = 8.0
        const val WORDS = 12
        /** Seconds. As long as a word takes, as fast as anybody reads one, and what's more than a reader's own rhythm. */
        private const val A_WORD = .35
        private const val FAST = .16
        private const val PAUSE = 1.5
        /** How long ago a word may have been heard, or how soon after, to say where the voice is. As long as a sample. */
        private const val BEFORE = 15.0
        private const val AFTER = 3.0
        /** As long as the music between two chapters. */
        private const val A_BREAK = 60.0
        /** Words. As many as a footnote or a few lines of verse have, and as many as a recording may leave out where she wants to listen. */
        private const val A_FEW = 60
        private const val TWO_PAGES = 500
    }
}

/** From a word to the second it's spoken, by listening to a few samples. Only what was heard is an answer: the word, or what's right beside it ([Known.begin]). */
class Seek(private val text: BookText, private val duration: Double, /** Where the recording says its chapters begin. */ private val marks: List<Double> = emptyList(), private val hear: suspend (start: Double) -> List<Heard>) {
    /** How often it listened. */
    var samples = 0; private set

    /** [known]: places known already, of this text and this recording. Null: it isn't read aloud, or it wasn't found. */
    suspend fun find(word: Int, known: List<Spoken> = emptyList(), atMost: Int = MOST): Begin? {
        samples = 0
        val first = Spoken(0.0, 0); val last = Spoken(duration, text.size) // They help to guess, and are never an answer.
        var lo = first; var hi = last
        for (k in known) { if (k.word in lo.word..word && k.at >= lo.at) lo = k; if (k.word > word && k.word <= hi.word && k.at <= hi.at) hi = k }
        val listened = ArrayList<Double>(); var silent = 0
        val atStart = word - text.wordsOf(text.chapterOf(word)).first <= A_FEW
        while (true) {
            if (hi.word <= lo.word) return null
            if (lo != first && hi != last) chapter(word, lo, hi, listened)?.let { return Begin(it, null) }
            if (hi.at <= lo.at) return if (lo == first || hi == last) null else Known(listOf(lo, hi.copy(at = lo.at))).begin(word) // Two samples hear the same second a little differently.
            // Between two known places it's the words between them. From one, it's the pace so far: an ebook can end in long notes that nobody reads.
            val pace = if (lo.at > EARLY) lo.word / lo.at else if (hi.at > EARLY && hi != last) hi.word / hi.at else PACE
            val guess = when {
                lo != first && hi == last -> lo.at + (word - lo.word) / pace
                lo == first && hi != last && hi.word - word < 1_500 -> hi.at - (hi.word - word) / pace
                else -> lo.at + (word - lo.word).toDouble() / (hi.word - lo.word) * (hi.at - lo.at)
            }.coerceIn(lo.at, hi.at)
            // Heard on both sides, and everything between them listened to: a title between two chapters is like that, with music.
            // Between two places that are close, the guess is good enough to begin with.
            val byMarks = silent >= 3 || atStart && (silent > 0 || lo == first || hi == last || hi.at - lo.at > NEAR)
            val start = next(guess, lo.at, hi.at, listened, byMarks) ?: return if (hi == last) null else if (lo == first) Begin(0.0, null).takeIf { hi.word - word <= A_FEW } else Known(listOf(lo, hi)).begin(word)
            // There may be anything in what hasn't been listened to: the word itself, and a pause after it. So no guess.
            if (samples >= atMost) return null
            samples++; listened += start
            val h = text.find(hear(start))?.takeIf { inOrder(it, lo) && inOrder(it, hi) }
            if (h == null) { silent++; continue } else silent = 0
            if (word in h.first().word..h.last().word) return Known(h).begin(word)
            for (a in listOf(h.first(), h.last())) { if (a.word in lo.word..word) lo = a; if (a.word > word && a.word <= hi.word) hi = a }
        }
    }

    /**
     * The first words of a chapter are often a number, a name or a line that's spoken over music, and in some recordings
     * the credits of a whole part come before them. If a chapter begins between [lo] and [hi] in the book and in the
     * recording, it's there. Null: that's not so, or it hasn't been listened to yet from the mark on: then the word itself may still be heard.
     */
    private fun chapter(word: Int, lo: Spoken, hi: Spoken, listened: List<Double>): Double? {
        val begins = text.wordsOf(text.chapterOf(word)).first
        if (begins <= lo.word || word - begins > A_FEW || hi.word - begins > A_FEW || hi.at - lo.at > A_PART) return null
        val mark = marks.lastOrNull { it > lo.at - 1 && it < hi.at } ?: return null
        var to = mark; for (s in listened.sorted()) if (s <= to + 1) to = maxOf(to, s + SAMPLE)
        return mark.takeIf { to >= hi.at - 1 }
    }

    /** Where to listen next: at the guess, or a little beside it if there was only music. Then what's left between [lo] and [hi], nearest first. Null: nothing is. [byMarks]: around the marks near by first. That's where the first words of a chapter are, and how long music or credits come to an end. */
    private fun next(guess: Double, lo: Double, hi: Double, listened: List<Double>, byMarks: Boolean): Double? {
        fun isNew(start: Double) = maxOf(start, lo).let { from -> minOf(start + SAMPLE, hi).let { to -> to > from && listened.none { it - 1 <= from && it + SAMPLE + 1 >= to } && listened.none { kotlin.math.abs(it - start) < 5 } } }
        if (byMarks) marks.filter { it > lo && it < hi && kotlin.math.abs(it - guess) < NEAR }.sortedBy { kotlin.math.abs(it - guess) }.take(2).let { near -> BESIDE.flatMap { by -> near.map { (it + by).coerceAtLeast(0.0) } } }.firstOrNull(::isNew)?.let { return it }
        ASIDE.firstNotNullOfOrNull { a -> (guess - 6 + a).coerceAtLeast(0.0).takeIf(::isNew) }?.let { return it }
        // Beside each sample there is, or at the edges.
        return (listened.flatMap { listOf(it - SAMPLE + 1, it + SAMPLE - 1) } + (lo - 1) + (hi - SAMPLE + 1)).map { it.coerceIn(0.0, (duration - 1).coerceAtLeast(0.0)) }.filter(::isNew).minByOrNull { kotlin.math.abs(it + SAMPLE / 2 - guess) }
    }

    companion object {
        const val MOST = 12
        /** Words a second, as most readers read. Only for a guess. */
        const val PACE = 2.6
        private const val SAMPLE = 15.0
        /** Words, and the seconds between two parts of a recording with everybody who had a hand in it. */
        private const val A_FEW = 60
        private const val A_PART = 600
        private const val NEAR = 300
        /** Seconds. From here on the pace since the beginning says more than the usual one. */
        private const val EARLY = 900
        /** Seconds from a chapter's mark: half a sample before it, then on from there on both sides. */
        private val BESIDE = listOf(-7.5, 7.0, -21.0, 21.0)
        /** Where nothing is found, a little beside it: there may be music. Then further away: a recording can end with minutes of names, or an ebook with pages about the author. */
        private val ASIDE = listOf(0, 20, -25, 45, -60, 120, -160, -600, 500, -1_500)

        /** Not earlier in the recording and later in the text than [k], nor the other way round. Overlapping is fine. */
        fun inOrder(h: List<Spoken>, k: Spoken) = !(k.at <= h.first().at && k.word > h.first().word + 5 || k.at >= h.last().at && k.word < h.last().word - 5)
    }
}
