package codes.noli.sniffreader.domain

import java.nio.ByteBuffer
import kotlin.math.abs

/** 15 s of a recording that's listened to beforehand. [file]: which of its files it's in. */
data class Piece(val number: Int, val at: Double, val seconds: Double, val file: Int)

/** Which pieces a recording has, and in which order they're due. */
object Pieces {
    const val SECONDS = 15.0
    /** They overlap by a second, or a word would be cut at every end. */
    private const val STEP = 14.0
    const val LIGHT = 8

    /** They begin anew in each file, and the last one ends with it. Numbered through, so the numbers stay as long as the files do. */
    fun of(files: List<AudioFile>): List<Piece> {
        val all = ArrayList<Piece>()
        for ((i, f) in files.withIndex()) {
            var at = 0.0
            while (at + SECONDS < f.seconds) { all += Piece(all.size, f.start + at, SECONDS, i); at += STEP }
            val last = (f.seconds - SECONDS).coerceAtLeast(0.0)
            if (f.seconds > 0) all += Piece(all.size, f.start + last, f.seconds - last, i)
        }
        return all
    }

    /** One in 112 s: enough to know where to listen. */
    fun isLight(p: Piece) = p.number % LIGHT == 0

    /** What's due, from her place on to the end, and the front last. */
    fun due(all: List<Piece>, done: Set<Int>, isWhole: Boolean, from: Double): List<Piece> =
        all.filter { it.number !in done && (isWhole || isLight(it)) }.let { l -> l.filter { it.at + it.seconds > from } + l.filter { it.at + it.seconds <= from } }

    // ---- as it's kept ----

    /** For each word its number, and its hundredth of a second from the beginning of the piece. A decoder may begin a little before it. */
    fun pack(p: Piece, h: List<Spoken>): ByteArray = ByteBuffer.allocate(h.size * BYTES).also { b -> for (s in h) { b.putInt(s.word); b.putShort(Math.round((s.at - p.at) * 100).coerceIn(-32_000, 32_000).toShort()) } }.array()
    fun unpack(p: Piece, bytes: ByteArray): List<Spoken> = ByteBuffer.wrap(bytes).let { b -> List(bytes.size / BYTES) { val word = b.getInt(); Spoken(p.at + b.getShort() / 100.0, word) } }
    private const val BYTES = 6

    // ---- all of them together ----

    /**
     * What's known of a whole recording. A piece can be found in the wrong place, in a book that repeats its lines. So
     * only the longest chain counts in which second and word both go up, and of that only the pieces with a neighbour from
     * which the voice would have got there at a usual pace. [heard]: in the order of the recording, none of them empty.
     */
    fun known(heard: List<List<Spoken>>): Known {
        val n = heard.size
        val best = IntArray(n); val before = IntArray(n) { -1 }
        for (i in 0 until n) {
            var j = -1; val first = heard[i].first().word + OVERLAP
            for (k in 0 until i) if (heard[k].last().word <= first && (j < 0 || best[k] > best[j])) j = k
            before[i] = j; best[i] = heard[i].size + if (j >= 0) best[j] else 0
        }
        val chain = ArrayList<List<Spoken>>()
        var i = best.indices.maxByOrNull { best[it] } ?: -1
        while (i >= 0) { chain += heard[i]; i = before[i] }
        chain.reverse()
        val sure = chain.filterIndexed { k, h -> fits(chain.getOrNull(k - 1), h) || fits(h, chain.getOrNull(k + 1)) }
        // Two pieces share a second, and hear it a little differently. Then the first of them counts.
        var words = IntArray(sure.sumOf { it.size }); var seconds = DoubleArray(words.size); var size = 0
        for (h in sure) for (s in h) if (size == 0 || s.word > words[size - 1] && s.at >= seconds[size - 1]) { words[size] = s.word; seconds[size++] = s.at }
        return Known(words.copyOf(size), seconds.copyOf(size))
    }

    /** From the middle of one piece to that of the next. */
    private fun fits(a: List<Spoken>?, b: List<Spoken>?): Boolean {
        if (a == null || b == null) return false
        val x = a[a.size / 2]; val y = b[b.size / 2]; val time = y.at - x.at
        return time in APART..NEIGHBOUR && (y.word - x.word) / time in 1.0..6.0
    }
    private const val OVERLAP = 12
    /** Seconds. Closer than that they're mostly the same words, and say nothing about each other. */
    private const val APART = 8.0
    private const val NEIGHBOUR = 300.0
}
