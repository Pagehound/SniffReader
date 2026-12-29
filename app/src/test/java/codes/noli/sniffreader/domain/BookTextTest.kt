package codes.noli.sniffreader.domain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/** Finding heard words in a book. The texts are synthetic. */
class BookTextTest {
    private val r = Random(7)
    private val vocabulary = List(1_500) { n -> buildString { var k = n; repeat(3) { append("bdfghklmnprstvw"[k % 15]); append("aeiou"[k % 5]); k /= 7 } }.take(3 + n % 4) + if (n > 700) "s" else "" }
    private fun sentence(n: Int) = List(n) { vocabulary[(vocabulary.size * r.nextDouble() * r.nextDouble()).toInt()] }
    private val chapters = List(6) { sentence(3_000).joinToString(" ") }
    private val text = BookText(chapters)
    private val all = chapters.flatMap(Words::of)

    /** What a reader says from [word] on, one word every .4 s. Every [slip]th is heard wrong. */
    private fun heard(word: Int, n: Int = 38, at: Double = 100.0, slip: Int = 9) = List(n) { Heard(if (it % slip == slip - 1) "zzz" else all[word + it], at + it * .4) }

    @Test fun `words are small, without accents, and keep an apostrophe inside`() {
        assertEquals(listOf("it's", "cafe", "o'clock", "rock'n", "roll", "80s", "don't", "said", "2nd"), Words.of("It\u2019s CAF\u00c9, o'clock\u2014rock'n'roll \u201980s \u2018don\u2019t\u2019 said' 2nd"))
        assertEquals(listOf("oeuvre", "fin", "naive"), Words.of("oeuvre \ufb01n nai\u0308ve"))
        val where = ArrayList<Pair<String, Int>>(); Words.each("  \u201cNo,\u201d he") { w, i -> where += w to i }
        assertEquals(listOf("no" to 3, "he" to 8), where)
    }

    @Test fun `every word knows its chapter and its place there`() {
        val t = BookText(listOf("One two", "", "three  four", "five"))
        assertEquals(5, t.size); assertEquals(listOf(0, 0, 2, 2, 3), (0..4).map(t::chapterOf)); assertEquals(listOf(0, 4, 0, 7, 0), (0..4).map(t::offsetOf))
        assertEquals(2, t.wordAt(2, 0)); assertEquals(3, t.wordAt(2, 1)); assertNull(t.wordAt(2, 8)); assertNull(t.wordAt(1, 0))
        assertEquals(3, t.wordBefore(2, 99)); assertEquals(2, t.wordBefore(2, 7)); assertNull(t.wordBefore(2, 0)); assertNull(t.wordBefore(1, 5))
        assertTrue(t.wordsOf(1).isEmpty())
        BookText(emptyList()).let { assertEquals(0, it.size); assertNull(it.find(heard(0))) }
    }

    @Test fun `a word knows its paragraph`() {
        val b = ChapterText.BREAK; val t = BookText(listOf("One two${b}three four${b}${b} five", "", "six${b}\u201cseven\u201d eight"))
        assertEquals(listOf(0, 0, 2, 2, 4, 5, 6, 6), (0 until t.size).map(t::paragraphOf)); assertEquals(0, BookText(emptyList()).paragraphOf(0))
        assertEquals("One two${b}three", ChapterText.Chapter("<html><body><p>One\ntwo</p><p>three</p></body></html>").plain.replace('\n', ' '))
    }

    @Test fun `heard words are found, also when some are wrong or missing`() {
        for (word in listOf(0, 37, 5_000, 11_990, all.size - 40)) {
            val h = text.find(heard(word))!!
            assertEquals(word, h.first().word); assertTrue(h.all { it.word == word + ((it.at - 100) / .4 + .5).toInt() })
            assertNotNull(text.find(heard(word).filterIndexed { i, _ -> i % 5 != 0 }))
        }
    }

    @Test fun `it says nothing when it isn't sure`() {
        assertNull("too few", text.find(heard(500, n = 5)))
        assertNull("another book", text.find(sentence(38).mapIndexed { i, w -> Heard("$w$w", i * .4) }))
        assertNull("only every fourth word fits", text.find(heard(500).mapIndexed { i, h -> if (i % 4 == 0) h else h.copy(word = "x$i") }))
        // The same lines twice: Homer does that.
        val line = sentence(40).joinToString(" ")
        val twice = BookText(listOf(sentence(900).joinToString(" ") + " $line " + sentence(900).joinToString(" "), line + " " + sentence(400).joinToString(" ")))
        val h = Words.of(line).mapIndexed { i, w -> Heard(w, i * .4) }
        assertNull(twice.find(h))
        assertEquals(1_800 + 40, twice.find(h, near = 1_700..2_000)!!.first().word) // Close to a known place there's no doubt.
    }

    /** A dramatized recording leaves out who said it and how, and goes on. */
    @Test fun `words that are left out don't hide the others`() {
        for (n in listOf(5, 20, 60, 150)) for (at in listOf(12, 20, 28)) {
            val h = heard(4_000, 60, at = 0.0).let { all -> all.take(at) + heard(4_000 + at + n, 60).take(40 - at).mapIndexed { i, w -> w.copy(at = (at + i) * .4) } }
            val f = text.find(h) ?: throw AssertionError("$n words left out after $at"); assertEquals(4_000, f.first().word); assertEquals(4_000 + n + 39, f.last().word)
            f.forEach { (t, w) -> val i = Math.round(t / .4).toInt(); assertEquals(if (i < at) 4_000 + i else 4_000 + n + i, w) }
            if (n > 12) assertEquals((at - .5) * .4, Known(f).over(4_000 + at + n / 2)!!.ends, 1.8)
        }
        // Three words that fit by chance further on aren't the voice going on there.
        val h = heard(4_000, 40, at = 0.0).take(30) + heard(4_090, 40).take(3).mapIndexed { i, w -> w.copy(at = (30 + i) * .4) }; assertEquals(4_029, text.find(h)!!.last().word)
    }

    /** A recording: 60 s of credits, then the book at its own pace, with a part that isn't in the book. */
    private inner class Recording(val skipFrom: Int = Int.MAX_VALUE, val music: ClosedFloatingPointRange<Double> = -1.0..-1.0) {
        fun at(word: Int) = 60 + word * .38 + 25 * Math.sin(word / 900.0) + if (word >= skipFrom) 45 else 0
        val duration = at(all.size) + 90
        var asked = ArrayList<Double>()
        fun hear(start: Double): List<Heard> {
            asked += start
            if (start in music) return emptyList()
            var w = all.indices.toList().binarySearch { at(it).compareTo(start) }; if (w < 0) w = -w - 1
            return generateSequence(w) { it + 1 }.takeWhile { it < all.size && at(it) < start + 15 }.map { Heard(if (it % 11 == 0) "zzz" else all[it], at(it)) }.toList()
        }
    }

    @Test fun `a word is found by listening to a few samples`() = runBlocking {
        val rec = Recording(skipFrom = 9_000)
        for (word in listOf(700, 4_000, 8_990, 9_010, 13_000, 17_500)) {
            rec.asked.clear(); val s = Seek(text, rec.duration, hear = rec::hear); val found = s.find(word) ?: throw AssertionError("$word at ${rec.at(word)} wasn't found: ${rec.asked}")
            assertEquals(word, found.word); assertTrue("$word is ${abs(found.at - rec.at(word))} s off", abs(found.at - rec.at(word)) < 1.5); assertTrue("${s.samples}", s.samples <= Seek.MOST)
        }
        // From a known place nearby it takes one sample.
        val s = Seek(text, rec.duration, hear = rec::hear); s.find(4_300, listOf(Spoken(rec.at(4_280), 4_280))); assertEquals(1, s.samples)
    }

    @Test fun `music is listened past, and a word that isn't read aloud isn't found`() = runBlocking {
        val rec = Recording(music = 1_580.0..1_596.0)
        assertNotNull(Seek(text, rec.duration, hear = rec::hear).find(4_000))
        // The recording ends in the middle of the book: notes, or another version.
        val short = Seek(text, 3_000.0) { start -> rec.hear(start).filter { it.at < 3_000 } }
        assertNull(short.find(16_000)); assertTrue(short.samples <= Seek.MOST)
        assertNull(Seek(text, 3_000.0) { emptyList() }.find(4_000))
        assertNull("the ends are never an answer", Seek(text, 9.0) { emptyList() }.find(0))
    }

    @Test fun `what's known is never far from something that was heard`() {
        val k = Known(listOf(Spoken(10.0, 100), Spoken(10.4, 101), Spoken(12.4, 106), Spoken(12.4, 107), Spoken(21.0, 108), Spoken(24.0, 130), Spoken(33.0, 135), Spoken(36.0, 139)))
        assertEquals(10.4, k.secondOf(101)!!, .001); assertEquals(11.2, k.secondOf(103)!!, .001); assertEquals(103, k.wordAt(11.3)); assertEquals(105, k.wordAt(12.39))
        assertEquals("a pause belongs to the word before it", 107, k.wordAt(20.0)); k.over(107)!!.let { assertEquals(12.75, it.ends, .001); assertEquals(21.0, it.begins, .001); assertEquals(108, it.next) }
        // 22 words in 3 s: they're left out, and the voice passes them just before it goes on. 5 words in 9 s: nobody knows where the pause is.
        assertNull(k.secondOf(120)); assertEquals(108, k.wordAt(22.5)); assertEquals(108, k.wordNear(22.5)); k.over(120)!!.let { assertEquals(24 - 9 * .16, it.ends, .001); assertEquals(130, it.next) }; assertEquals(Begin(24.0, 130), k.begin(120))
        // That was time enough to read them, so the voice begins before them.
        assertNull(k.secondOf(132)); assertNull(k.wordAt(30.0)); assertEquals(130, k.wordNear(30.0)); assertEquals(Begin(24.35 + .16, null), k.begin(132))
        // The page may turn late by the pause, but never before its last word is over.
        assertEquals(33 - 2 * .16, k.over(132)!!.ends, .001); assertEquals(33.0, k.over(134)!!.begins, .001)
        // It was heard, and the first word after the pause wasn't: over is over.
        Known(listOf(Spoken(100.0, 7), Spoken(105.5, 9), Spoken(140.0, 12))).run { assertEquals(100.35, over(7)!!.ends, .001); assertEquals(105.34, over(7)!!.begins, .001); assertNull("half a minute that wasn't understood", over(10)) }
        for (out in listOf(99, 140)) { assertNull(k.secondOf(out)); assertNull(k.over(out)) }
        assertNull(k.wordAt(9.0)); assertEquals(100, k.wordNear(9.0)); assertNull(k.wordNear(6.0)); assertNull(k.wordAt(37.0)); assertEquals(139, k.wordNear(37.0)); assertNull(k.wordNear(52.0)); assertNull(k.begin(140)); assertNull(k.begin(99)); assertNull(k.over(139))
        // Something longer isn't in the recording: two pages before it goes on, it's where she wants to listen. Before that it isn't. And 45 words in 20 s that weren't understood: nothing of them may be missed.
        Known(listOf(Spoken(5.0, 10), Spoken(6.0, 500), Spoken(26.0, 545))).run { assertEquals(Begin(6.0, 500), begin(450)); val b = begin(540)!!; assertNull(b.word); assertTrue("$b", b.at in 6.35..26 - 5 / 6.0) }
        Known(listOf(Spoken(5.0, 10), Spoken(6.0, 5_000))).run { assertEquals(Begin(6.0, 5_000), begin(4_600)); assertNull(begin(2_000)) }
        Known(emptyList()).run { assertNull(secondOf(1)); assertNull(wordAt(1.0)); assertNull(wordNear(1.0)); assertNull(over(1)); assertNull(begin(1)) }
    }

    /** A chapter's title: the book says "21" and the voice "twenty-one", with music on both sides. And a footnote nobody reads. */
    @Test fun `a page that begins with something that isn't heard`() = runBlocking {
        fun rec(gap: IntRange, music: Double) = object { fun at(w: Int) = 30 + w * .4 + if (w > gap.last) music else 0.0; val asked = ArrayList<Double>()
            fun hear(start: Double): List<Heard> { asked += start; return all.indices.filter { it !in gap && at(it) >= start && at(it) < start + 15 }.map { Heard(all[it], at(it)) } } }
        for (music in listOf(4.0, 7.0, 12.0, 25.0)) {
            val r = rec(5_000..5_002, music); val s = Seek(text, r.at(all.size) + 30, hear = r::hear); val found = s.find(5_000) ?: throw AssertionError("$music: ${r.asked}")
            assertTrue("$music: $found", found.at in r.at(4_999)..r.at(5_000) + .1)
        }
        val note = rec(5_000..5_039, -15.0); Seek(text, note.at(all.size) + 30, hear = note::hear).find(5_000)!!.let { assertEquals(5_040, it.word); assertEquals(note.at(5_040), it.at, .01) }
        val pages = rec(5_000..5_500, -200.0); assertEquals(5_501, Seek(text, pages.at(all.size) + 30, hear = pages::hear).find(5_100)!!.word)
        val part = rec(5_000..7_500, -1_000.0); assertNull(Seek(text, part.at(all.size) + 30, hear = part::hear).find(5_100))
        // Known on both sides, but not close enough: it listens there once more, and doesn't give up.
        val r = rec(IntRange.EMPTY, 0.0); val s = Seek(text, r.at(all.size) + 30, hear = r::hear)
        assertEquals(r.at(5_007), s.find(5_007, listOf(Spoken(r.at(5_000), 5_000), Spoken(r.at(5_015), 5_015)))!!.at, .01); assertEquals(1, s.samples)
    }

    @Test fun `the word itself goes before the chapter's mark, if it can be heard`() = runBlocking {
        // Known on both sides, as after the light round, and the chapter's mark between them. Its 50th word is read quite clearly.
        val c = text.wordsOf(1).first; fun at(w: Int) = 30 + w * .4 + if (w >= c) 20 else 0
        val s = Seek(text, at(all.size) + 30, listOf(at(c) - 2)) { start -> all.indices.filter { at(it) >= start && at(it) < start + 15 }.map { Heard(all[it], at(it)) } }
        val b = s.find(c + 50, listOf(Spoken(at(c - 40), c - 40), Spoken(at(c + 58), c + 58)))!!; assertEquals(at(c + 50), b.at, .5); assertEquals(c + 50, b.word); assertTrue("${s.samples}", s.samples <= 2)
        // A pause of 7 s beside a word that wasn't heard: it could be on either side.
        assertNull(Known(listOf(Spoken(10.0, 5), Spoken(17.5, 8))).secondOf(6))
    }

    @Test fun `when it gives up it doesn't guess`() = runBlocking {
        // 2 minutes that nobody understands, in the middle of a chapter, and a mark that has nothing to do with it.
        // Somewhere in there may be a pause, and then a guess from the words after it would begin behind the one she wants.
        fun rec(noise: IntRange, pause: Double) = object { val asked = ArrayList<Double>(); fun at(w: Int) = 30 + w * .4 + if (w > noise.last) pause else 0.0
            fun hear(start: Double): List<Heard> { asked += start; return all.indices.filter { it !in noise && at(it) >= start && at(it) < start + 15 }.map { Heard(all[it], at(it)) } } }
        for (pause in listOf(0.0, 30.0)) {
            val r = rec(4_300..4_600, pause); val s = Seek(text, r.at(all.size) + 30, listOf(r.at(4_560)), r::hear)
            for (word in listOf(4_310, 4_400, 4_450, 4_590)) assertNull("$word, $pause", s.find(word, atMost = 6))
            for (word in listOf(4_310, 4_450, 4_590)) s.find(word)?.let { assertTrue("$word, $pause: $it is after ${r.at(word)}", it.at <= r.at(word) + .5) }
        }
    }

    @Test fun `a chapter that begins with minutes of credits is where the recording's own mark says`() = runBlocking {
        // Chapter 2 of the book: its first 30 words aren't understood, and before them somebody reads three minutes of names.
        val c = text.wordsOf(1).first; fun at(w: Int) = 30 + w * .4 + if (w >= c) 180 else 0
        val hear: suspend (Double) -> List<Heard> = { start -> all.indices.filter { it !in c..c + 29 && at(it) >= start && at(it) < start + 15 }.map { Heard(all[it], at(it)) } }
        for (word in listOf(c, c + 20)) {
            assertEquals(Begin(at(c) - 2, null), Seek(text, at(all.size) + 30, listOf(0.0, at(c) - 170, at(c) - 2, 9_000.0), hear).find(word))
            assertNull("too long to guess without one", Seek(text, at(all.size) + 30, hear = hear).find(word))
        }
        // The last words of the chapter before, and what lies deep in the new one, don't begin there.
        assertEquals(at(c - 5), Seek(text, at(all.size) + 30, listOf(at(c) - 2), hear).find(c - 5)!!.at, 1.0); assertEquals(at(c + 100), Seek(text, at(all.size) + 30, listOf(at(c) - 2), hear).find(c + 100)!!.at, 1.0)
        // The book's first page, and the recording begins with names too.
        val h2: suspend (Double) -> List<Heard> = { start -> all.indices.filter { it > 25 && 40 + it * .4 >= start && 40 + it * .4 < start + 15 }.map { Heard(all[it], 40 + it * .4) } }
        assertEquals(Begin(0.0, null), Seek(text, all.size * .4 + 70, hear = h2).find(3))
    }

    @Test fun `a find that contradicts a known place doesn't count`() {
        val known = Spoken(1_000.0, 2_000)
        assertFalse(Seek.inOrder(listOf(Spoken(1_010.0, 900), Spoken(1_024.0, 930)), known))
        assertFalse(Seek.inOrder(listOf(Spoken(900.0, 2_900), Spoken(914.0, 2_940)), known))
        assertTrue(Seek.inOrder(listOf(Spoken(995.0, 1_990), Spoken(1_009.0, 2_024)), known))
        assertTrue(Seek.inOrder(listOf(Spoken(1_010.0, 2_026), Spoken(1_024.0, 2_060)), known))
    }
}
