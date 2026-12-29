package codes.noli.sniffreader.reader

import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.ui.AlongStart
import codes.noli.sniffreader.ui.EditionUi
import codes.noli.sniffreader.ui.ShelfTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadAlongTest {
    private val pair = EditionUi(ready = true, places = Places.ASK, startAtAudio = true, startAtPage = true)

    @Test fun `the player keeps its own place unless the reader chose the page`() {
        val together = pair.copy(tied = true)
        assertEquals(AlongStart.AUDIO, together.startFrom(AlongStart.CURRENT, true, true, true))
        assertEquals(AlongStart.AUDIO, together.startFrom(AlongStart.CURRENT, true, false, true))
        assertEquals(AlongStart.PAGE, together.startFrom(AlongStart.PAGE, true, true, true))
        assertEquals(AlongStart.AUDIO, together.startFrom(AlongStart.AUDIO, true, true, true))
        assertEquals(AlongStart.PAGE, pair.startFrom(AlongStart.CURRENT, true, false, false))
        assertEquals(AlongStart.AUDIO, pair.startFrom(AlongStart.CURRENT, false, true, false))
    }

    @Test fun `stale choices cannot start an unavailable pair or settle a disagreement`() {
        for (edition in listOf(pair.copy(ready = false), pair.copy(places = Places.APART), pair.copy(places = null),
            pair.copy(canListen = false), pair.copy(conflict = ShelfTask("Choose a place")))) {
            for (choice in AlongStart.entries) assertNull(edition.startFrom(choice, true, true, true))
        }
        assertNull(pair.startFrom(AlongStart.CURRENT, true, true, true))
        assertNull(pair.copy(startAtPage = false).startFrom(AlongStart.PAGE, true, false, false))
        assertNull(pair.copy(startAtAudio = false).startFrom(AlongStart.AUDIO, false, true, false))
        assertNull(pair.copy(startAtCurrent = false).startFrom(AlongStart.CURRENT, false, true, true))
    }

    @Test fun `a folder preview keeps the paused or advancing voice on this page without seeking`() {
        val cues = Known(intArrayOf(10, 11, 12, 13), doubleArrayOf(30.0, 30.5, 31.0, 31.5))
        assertEquals(AlongStart.PAGE, pair.startFrom(AlongStart.PAGE, true, true, true))
        assertEquals(AlongStart.AUDIO, cues.previewStart(10..11, 30.2))
        assertEquals(AlongStart.AUDIO, cues.previewStart(10..11, 30.9))
        assertEquals(AlongStart.PAGE, cues.previewStart(10..11, 31.1))
        assertEquals(AlongStart.PAGE, cues.previewStart(10..11, null))
    }

    @Test fun `a page seek requires a reversible cue outside gaps and credits`() {
        val known = Known(intArrayOf(1, 2, 4, 5), doubleArrayOf(0.0, 8.0, 15.0, 15.01), doubleArrayOf(7.0, 9.0))
        assertNull(known.pageSecond(1, 15.0))
        assertEquals(0.0, known.pageSecond(1, 30.0))
        assertNull(known.pageSecond(2, 30.0))
        assertNull(known.pageSecond(3, 30.0))
        assertEquals(15.0, known.pageSecond(4, 30.0))
        assertNull(known.pageSecond(5, 30.0))
        known.retire()
        assertNull(known.pageSecond(4, 30.0))
    }
}
