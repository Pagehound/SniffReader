package codes.noli.sniffreader.ui

import androidx.compose.ui.unit.Density
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.listen.Playing
import org.junit.Assert.*
import org.junit.Test

class ShelfUiTest {
    private val pair = LibraryBook(
        bookId = 5, title = "Coast", sortTitle = "coast", authors = listOf("Lee"),
        audio = Audio("i", listOf("Chris"), 900.0, at = 120.0, status = ReadStatus.READING),
        pageProgress = .3
    )

    @Test fun explicitReadAlongStartsOncePerTapButNeverChoosesBetweenDifferentPlaces() {
        val moves = mutableListOf<AlongStart>()
        var asked = 0
        val shelf = ShelfUi(onReadAlong = { _, start -> moves.add(start) })
        fun start(mode: Places, tied: Boolean, verified: Boolean = true) {
            launchAlong(pair, EditionUi(ready = verified, tied = tied, places = mode), shelf) { asked++ }
        }
        start(Places.TOGETHER, true, verified = false)
        start(Places.APART, true)
        assertEquals(0, asked)
        start(Places.ASK, true)
        start(Places.ASK, true)
        assertEquals(listOf(AlongStart.CURRENT, AlongStart.CURRENT), moves)
        start(Places.ASK, false)
        start(Places.TOGETHER, false)
        assertEquals(2, asked)
        assertEquals(2, moves.size)
        start(Places.TOGETHER, true)
        assertEquals(List(3) { AlongStart.CURRENT }, moves)
    }

    @Test fun noStartThroughAConflictOrAMissingAnchor() {
        val blocked = EditionUi(ready = true, places = Places.TOGETHER, tied = true, conflict = ShelfTask("Choose a place"))
        val shelf = ShelfUi(onReadAlong = { _, _ -> fail("started unexpectedly") })
        launchAlong(pair, blocked, shelf) { fail("conflict must be resolved first") }
        var asked = false
        launchAlong(pair, blocked.copy(conflict = null, startAtCurrent = false), shelf) { asked = true }
        assertTrue(asked)
    }

    @Test fun onlyASeekOrAMinuteChangesTheWaveformDuringPlayback() {
        val p = Playing("i", 5, "Coast", emptyList(), emptyList(), null, emptyList(), 900.0, at = 10.0, on = true)
        val clock = VoiceSample(p, 1.5f, 0L)
        val start = clock.at(p, 1.5f, 0L)
        assertSame(start, clock.at(p.copy(at = 98.5), 1.5f, 59_000L))
        assertEquals(100.0, clock.at(p.copy(at = 100.0), 1.5f, 60_000L).shown, .0)
        assertEquals(70.0, clock.at(p.copy(at = 70.0), 1.5f, 60_001L).shown, .0)
    }

    @Test fun physicalTargetsStay56dpEvenOnAPhone() {
        val display = Density(2f, 1f)
        assertEquals(112, with(fit(display, 360)) { Dim.touch.roundToPx() })
    }
}
