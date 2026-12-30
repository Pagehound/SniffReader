package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The words and the order are the same on the web and in Pagehound's other apps. */
class WaveformWorkTest {
    private val hour = 3_600_000L
    private val base = WaveformStatus(13, 47, 33, "now", 1140, failed = mapOf("bad" to 24 * hour), retrying = listOf("again"), unavailable = setOf("long"))
    private fun book(id: String, n: Long, title: String = id, measured: Boolean = false) = WaveformBook(id, n, title, measured)
    private val books = listOf(book("again", 1), book("bad", 2), book("now", 3), book("long", 4), book("wait", 5), book("done", 6, measured = true))

    @Test fun stateAndTheReasonInThePlayer() {
        fun both(id: String, s: WaveformStatus = base, measured: Boolean = false) = WaveformWork.state(s, id, measured).label to WaveformWork.note(s, id, measured)
        assertEquals("Ready" to null, both("now", measured = true))
        assertEquals("Not available" to "This recording is too long for a waveform.", both("long"))
        assertEquals("Drawing now" to "Drawing this book’s waveform now.", both("now"))
        assertEquals("Needs attention" to "Couldn’t draw this book’s waveform.", both("bad"))
        assertEquals("Waiting to start" to "Waveform waiting its turn.", both("wait"))
        assertEquals("Waveform waiting for your server’s analysis hours.", both("wait", base.copy(resting = true)).second)
        // In every list at once, the first in the contract's order counts.
        assertEquals("Not available", both("x", base.copy(current = "x", failed = mapOf("x" to 1), unavailable = setOf("x"))).first)
        assertEquals("Drawing now", both("x", base.copy(current = "x", failed = mapOf("x" to 1))).first)
        // Nothing waits, so it's done, and only the catalog doesn't know yet.
        assertNull(both("wait", base.copy(waiting = 0, current = null)).second)
    }

    @Test fun theWholeLibraryInTwoLines() {
        fun lines(s: WaveformStatus) = WaveformWork.summary(s)?.let { listOf(it.count, it.rest) }
        assertEquals(listOf("13 of 47 ready", "33 left to draw, about 19 min · 1 needs attention"), lines(base))
        assertEquals(13.0 / 47, WaveformWork.summary(base)!!.part!!, .0)
        assertEquals("33 left to draw, less than a minute · 2 need attention", lines(base.copy(secondsLeft = 59, failed = mapOf("a" to 1, "b" to 1)))!![1])
        assertEquals("33 left to draw, about 2 h 5 min", lines(base.copy(secondsLeft = 7500, failed = emptyMap()))!![1])
        assertEquals("33 left to draw", lines(base.copy(secondsLeft = null, failed = emptyMap()))!![1])
        assertEquals("33 left to draw during the analysis hours set in Administration · 1 needs attention", lines(base.copy(resting = true, secondsLeft = null))!![1])
        assertEquals(WaveformSummary("46 of 47 ready", "1 needs attention", null), WaveformWork.summary(base.copy(ready = 46, waiting = 0, current = null)))
        assertEquals(WaveformSummary("All 47 ready", null, null), WaveformWork.summary(base.copy(ready = 47, waiting = 0, failed = emptyMap())))
        assertNull(lines(WaveformStatus(0, 0, 0)))
    }

    @Test fun eachBookOnceWithItsNewsFirst() {
        val jobs = listOf(BookJob(5, "wait", "Pagehound\nMatching narration (4%)"), BookJob(1, "again", "Pagehound\nPaused"), BookJob(4, "long", "This device · Analysis queued"),
            BookJob(6, "done", "Downloading"), BookJob(6, "done", "Pagehound\nWaiting to start"), BookJob(9, "ebook", "x"), BookJob(null, "Something", null))
        val groups = WaveformWork.arrange(jobs, base, books, 0)
        assertEquals(listOf("now", "bad", "again", "wait", "long", "done", "ebook", "Something"), groups.map { it.title })
        assertEquals(listOf("Waveform · Drawing now"), groups[0].lines)
        assertEquals(listOf("Waveform · Needs attention", "Couldn’t read the audio. Check that its file is available. Pagehound will queue another try in about 24 hours."), groups[1].lines)
        // News comes before the book's other work, anything else after it.
        assertEquals(listOf("Waveform · Waiting to start", "Pagehound\nPaused"), groups[2].lines)
        assertEquals(listOf("Pagehound\nMatching narration (4%)", "Waveform · Waiting to start"), groups[3].lines)
        assertEquals(listOf("This device · Analysis queued", "Waveform · Not available", "This recording is too long for a waveform."), groups[4].lines)
        assertEquals(listOf("Downloading", "Pagehound\nWaiting to start", "Waveform ready"), groups[5].lines)
        assertEquals(listOf("x"), groups[6].lines)
        assertEquals(listOf(null, "bad", null, null, null, null, null, null), groups.map { it.retry })
        // Too long, ready or waiting its turn is no reason to be listed.
        assertEquals(listOf("now", "bad", "again"), WaveformWork.arrange(emptyList(), base, books, 0).map { it.title })
        // Without news from the server it's only the work.
        assertEquals(listOf("wait", "again", "long", "done", "ebook", "Something"), WaveformWork.arrange(jobs, null, books, 0).map { it.title })
    }

    @Test fun twoEditionsMayShareATitleAndAnUnknownOneIsOnlyCounted() {
        val twins = listOf(book("now", 3, "Coast"), book("bad", 2, "Coast"))
        assertEquals(listOf(3L, 2L), WaveformWork.arrange(listOf(BookJob(2, "Coast", "x")), base, twins, 0).map { it.bookId })
        assertEquals(listOf(3L), WaveformWork.arrange(emptyList(), base, twins.take(1), 0).map { it.bookId })
        // Both are the drawn one and a failure: still once.
        assertEquals(1, WaveformWork.arrange(emptyList(), base.copy(failed = mapOf("now" to 1)), twins.take(1), 0).size)
    }

    @Test fun manyFailuresAreOneEntry() {
        val many = (1L..4).map { book("f$it", 10 + it) }
        val s = base.copy(failed = many.associate { it.recording to hour }, retrying = many.map { it.recording })
        val groups = WaveformWork.arrange(listOf(BookJob(12, "f2", "Pagehound\nPaused")), s, books + many, 0)
        assertEquals(listOf("now", "4 books couldn’t be read", "f2"), groups.map { it.title })
        assertEquals(WaveformWork.ALL, groups[1].retry)
        assertEquals("Pagehound needs their audio to draw a waveform. Check that the files are available. It will queue another try after a day.", groups[1].lines.single())
        // It keeps its place among the jobs, and one button covers them all.
        assertEquals(listOf("Pagehound\nPaused", "Waveform · Needs attention"), groups[2].lines.take(2))
        assertNull(groups[2].retry)
        val three = s.copy(failed = s.failed - "f4", retrying = emptyList())
        assertEquals(listOf("now", "f1", "f2", "f3"), WaveformWork.arrange(emptyList(), three, books + many, 0).map { it.title })
    }

    @Test fun theNextTryIsNeverInThePast() {
        fun at(left: Long) = WaveformWork.arrange(emptyList(), base.copy(current = null, retrying = emptyList(), failed = mapOf("bad" to 100 * hour + left)), books, 100 * hour)
            .single().lines[1].substringAfter("another try ")
        assertEquals("within the hour.", at(-5 * hour))
        assertEquals("within the hour.", at(hour - 1))
        assertEquals("in about an hour.", at(hour))
        assertEquals("in about 2 hours.", at(hour * 3 / 2))
        assertEquals("in about 24 hours.", at(24 * hour))
    }
}
