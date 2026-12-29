package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PiecesTest {
    private fun files(vararg seconds: Double): List<AudioFile> { var at = 0.0; return seconds.mapIndexed { i, s -> AudioFile("$i", s, 1, at).also { at += s } } }

    @Test fun `every second of every file is in a piece, and each piece in one file`() {
        for (f in listOf(files(1000.0), files(98.0, 3.0, 15.0, 29.0, 0.0, 500.5), files(14.9), files(15.1))) {
            val all = Pieces.of(f); assertEquals(all.indices.toList(), all.map { it.number })
            for ((i, x) in f.withIndex()) {
                val own = all.filter { it.file == i }; if (x.seconds == 0.0) { assertTrue(own.isEmpty()); continue }
                assertEquals(x.start, own.first().at, .001); assertEquals(x.start + x.seconds, own.last().run { at + seconds }, .001)
                assertTrue(own.all { it.at >= x.start && it.at + it.seconds <= x.start + x.seconds + .001 && it.seconds <= 15 })
                // They share a second, or no word at an end would be whole. The last one ends with the file.
                own.zipWithNext { a, b -> assertTrue(a.at + a.seconds - b.at >= .99) }
            }
        }
    }

    @Test fun `from her place on, and the front last`() {
        val all = Pieces.of(files(1_000.0)); val light = Pieces.due(all, emptySet(), isWhole = false, from = 500.0)
        assertEquals(listOf(40, 48, 56, 64, 0, 8, 16, 24, 32), light.map { it.number })
        val rest = Pieces.due(all, light.map { it.number }.toSet(), isWhole = true, from = 500.0); assertEquals(all.size - light.size, rest.size); assertEquals(35, rest.first().number); assertEquals(34, rest.last().number)
        assertTrue(Pieces.due(all, all.map { it.number }.toSet(), true, 0.0).isEmpty())
    }

    @Test fun `packed and back, also a word before the piece begins and a book of a million words`() {
        val p = Piece(3, 42.0, 15.0, 0); val h = listOf(Spoken(41.87, 1_200_000), Spoken(42.0, 1_200_001), Spoken(42.0, 1_200_002), Spoken(56.99, 1_200_044))
        val back = Pieces.unpack(p, Pieces.pack(p, h)); assertEquals(h.map { it.word }, back.map { it.word }); h.zip(back).forEach { (a, b) -> assertEquals(a.at, b.at, .006) }
        assertEquals(24, Pieces.pack(p, h).size); assertTrue(Pieces.unpack(p, ByteArray(0)).isEmpty())
    }

    /** What's heard in a piece: 2.5 words a second, every fifth missed. */
    private fun heard(piece: Int, word: (Double) -> Double = { it * 2.5 }) = (0 until 37).filter { it % 5 != 3 }.map { val at = piece * 14 + it * .4; Spoken(at, word(at).toInt()) }.distinctBy { it.word }

    @Test fun `a piece in the wrong place doesn't count, wherever it is`() {
        val right = (0 until 80).map { heard(it) }
        /** Beside a wrong one near the beginning or the end, two chains can be as long as each other. Then one more piece may be missing, but nothing is ever wrong. */
        fun check(k: Known, gaps: Set<Int>) { for (i in 0 until 80) { val w = ((i * 14 + 7) * 2.5).toInt(); val at = k.secondOf(w); if (i in gaps) assertNull("$i", at) else if (at != null || gaps.none { abs(it - i) == 1 }) assertTrue("$i $gaps", at != null && abs(at - w / 2.5) < .5) }
            for (at in 7..1_100 step 14) k.wordAt(at.toDouble())?.let { assertTrue("$at", abs(it - at * 2.5) < 2) } }
        check(Pieces.known(right), emptySet())
        for (i in listOf(0, 1, 40, 78, 79)) for (off in listOf(-90_000.0, -1_500.0, -400.0, 400.0, 1_500.0, 90_000.0)) check(Pieces.known(right.toMutableList().apply { this[i] = heard(i) { it * 2.5 + off } }), setOf(i))
        // Only the light round, and only the first pieces of it.
        val light = (0 until 80 step 8).map { heard(it) }; val sure = Pieces.known(light); assertTrue(sure.secondOf(((40 * 14 + 7) * 2.5).toInt()) != null); assertNull("between two of them nothing is known", sure.secondOf(((44 * 14) * 2.5).toInt()))
        assertNull(sure.wordAt(44.0 * 14)); assertNull(sure.over(((44 * 14) * 2.5).toInt()))
        val wrong = Pieces.known(listOf(heard(0), heard(8) { it * 2.5 + 3_000 }, heard(16), heard(24))); assertNull(wrong.secondOf(3_000 + ((8 * 14 + 7) * 2.5).toInt())); assertTrue(wrong.secondOf(((16 * 14 + 7) * 2.5).toInt()) != null)
        // One alone has nobody to vouch for it.
        assertNull(Pieces.known(listOf(heard(8))).wordAt(8 * 14 + 7.0)); assertNull(Pieces.known(emptyList()).wordAt(1.0))
    }

    @Test fun `a part that's left out of the recording is a gap, and both sides count`() {
        val k = Pieces.known((0 until 40).map { heard(it) } + (40 until 80).map { p -> heard(p) { it * 2.5 + 5_000 } })
        assertEquals(20 * 14 + 7.0, k.secondOf(((20 * 14 + 7) * 2.5).toInt())!!, .5); assertEquals(60 * 14 + 7.0, k.secondOf(((60 * 14 + 7) * 2.5).toInt() + 5_000)!!, .5); assertNull(k.secondOf(3_000))
    }

    @Test fun `as fast as it has to be`() {
        val all = (0 until 5_200).map { heard(it) }; Pieces.known(all.take(500)); val t = System.nanoTime(); val k = Pieces.known(all); val ms = (System.nanoTime() - t) / 1_000_000
        println("a table of 20 hours took $ms ms"); assertTrue("$ms ms", ms < 2_000); assertTrue(k.wordAt(50_000.0) != null)
        val (a, b) = k.around(100_000, 15.0); assertTrue(40_000 - a!!.at in 15.0..17.0); assertTrue(b!!.at - 40_000 in 15.0..17.0)
    }
}
