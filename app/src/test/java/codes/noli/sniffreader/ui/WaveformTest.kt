package codes.noli.sniffreader.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.ListeningSettings
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Shape
import codes.noli.sniffreader.domain.Sound
import codes.noli.sniffreader.domain.WaveformRef
import codes.noli.sniffreader.domain.Waveforms
import codes.noli.sniffreader.domain.sharedLevels
import codes.noli.sniffreader.listen.Playing
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** What Pagehound would have measured, and which recordings were asked for. */
internal class KnownWaveforms(vararg known: Pair<String, Shape>) : Waveforms {
    override val shapes = MutableStateFlow(mapOf(*known))
    val asked = mutableListOf<WaveformRef>()
    override suspend fun load(ref: WaveformRef) { asked += ref }
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h824dp-port-notnight-320dpi")
class WaveformTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val item = "ph:-9"
    private val bars = Sound.bars(sharedLevels())
    /** Every picture of the waveform reads its first bar once. */
    private var drawn = 0
    private val counted = object : AbstractList<Float>() {
        override val size get() = bars.size
        override fun get(index: Int): Float { if (index == 0) drawn++; return bars[index] }
        override fun equals(other: Any?) = other === this
        override fun hashCode() = 1
    }
    private fun draws(): Int { rule.waitForIdle(); picture(); return drawn }
    private fun picture(): Bitmap = rule.onNodeWithTag("page").captureToImage().asAndroidBitmap()

    private var ui by mutableStateOf(ShelfUi(waveform = { WaveformRef(it, "g", "/v1/waveforms/9") }, waveforms = KnownWaveforms(item to Shape("g", counted))))
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalShelfUi provides ui) { SrTheme { Box(Modifier.testTag("page")) { content() } } }
    }
    private fun showBars() = show { Box(Modifier.width(360.dp).height(64.dp)) { BookWaveform(item, .4, 64.dp) } }

    /** Fifteen minutes, so a bar is under ten seconds and only the minute can keep it still. */
    private val book = LibraryBook(bookId = 5, title = "Coast", sortTitle = "coast", authors = listOf("Lee"), hasText = false,
        audio = Audio(item, listOf("Chris"), 900.0, at = 100.0, status = ReadStatus.READING, latest = true, here = true),
        status = ReadStatus.READING, lastOpenedAt = 5)
    private var playing by mutableStateOf(Playing(item, 5, "Coast", emptyList(), emptyList(), null, chapters(), 900.0, at = 100.0, on = true))
    private fun chapters() = List(9) { AudioChapter(it * 100.0, "Part $it") }
    private var saved by mutableStateOf(book)
    /** The voice says where it is, and saves that. */
    private fun play(seconds: Int) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds.toLong()))
        rule.runOnIdle { goTo(playing.at + seconds) }
    }
    private fun goTo(at: Double) { playing = playing.copy(at = at, chapters = chapters()); saved = book.copy(audio = book.audio!!.copy(at = at)) }

    private fun onlyAMinuteOrASeekRedraws(surfaces: Int) {
        val first = draws()
        repeat(5) { play(10); assertEquals(first, draws()) }
        // Something else on the shelf has changed.
        rule.runOnIdle { ui = ui.copy(pending = 3) }
        assertEquals(first, draws())
        play(10)
        assertEquals(first + surfaces, draws())
        rule.runOnIdle { goTo(700.0) }
        assertEquals(first + 2 * surfaces, draws())
    }

    @Test fun playerKeepsStillForAMinute() {
        show { ListenScreen(book, book.audio!!, playing, ListeningSettings(), AudioActions(), {}) }
        onlyAMinuteOrASeekRedraws(1)
    }

    private fun showApp() {
        val session = Session.SignedIn(Account("https://books.example.com", "reader", "x", "d"), expired = false)
        show { MainScreen(MainState(session, Library(listOf(saved), emptyMap(), SyncLine.UpToDate(1), 1, "OK"), Settings(), 2), SignInState(), "1", true, MainActions(), audio = AudioState(playing)) }
    }

    @Test fun homeKeepsTheCardAndTheStripStillForAMinute() {
        showApp()
        onlyAMinuteOrASeekRedraws(2)
    }

    @Test fun bookPageAndTheStripKeepStillForAMinute() {
        showApp()
        rule.onAllNodesWithText("Coast")[0].performClick()
        rule.onNodeWithContentDescription("More").assertExists()
        onlyAMinuteOrASeekRedraws(2)
    }

    @Test fun reReadingTheShelfKeepsThePictureAndAMissingWaveformDoesNot() {
        showBars()
        val real = picture()
        val seen = draws()
        rule.runOnIdle { ui = ui.copy(waveform = { null }, resolved = false) }
        assertEquals(seen, draws())
        assertTrue(real.sameAs(picture()))
        // Offline is no reason to drop it.
        rule.runOnIdle { ui = ui.copy(waveform = { WaveformRef(it, "g", "/v1/waveforms/9", online = false) }, resolved = true) }
        assertTrue(real.sameAs(picture()))
        rule.runOnIdle { ui = ui.copy(waveform = { null }) }
        assertFalse(real.sameAs(picture()))
    }

    @Test fun anotherVersionWaitsWithAnEvenLineAndComesInByItself() {
        val waves = KnownWaveforms(item to Shape("old", bars))
        ui = ui.copy(waveforms = waves)
        showBars()
        val even = picture()
        assertEquals("g", waves.asked.single().generation)
        rule.runOnIdle { waves.shapes.value += "ph:-1" to Shape("g", bars) }
        assertTrue(even.sameAs(picture()))
        rule.runOnIdle { waves.shapes.value += item to Shape("g", bars) }
        assertFalse(even.sameAs(picture()))
        assertEquals(1, waves.asked.size)
        // A connection or the next sync is another chance.
        rule.runOnIdle { ui = ui.copy(waveform = { WaveformRef(it, "g", "/v1/waveforms/9", synced = 7) }) }
        rule.waitForIdle()
        assertEquals(2, waves.asked.size)
    }

    /** Each mark along a row: its first pixel, its width and its darkest tone. The edges are blended. */
    private fun marks(b: Bitmap, y: Int): List<Triple<Int, Int, Int>> {
        val row = List(b.width) { b.getPixel(it, y) and 0xFF }
        val starts = row.indices.filter { row[it] < 250 && (it == 0 || row[it - 1] >= 250) }
        return starts.map { from -> row.drop(from).takeWhile { it < 250 }.let { Triple(from, it.size, it.min()) } }
    }

    @Test fun drawsNinetySixBarsAndThePlayheadOnlyInThePlayer() {
        var line by mutableStateOf(false)
        rule.setContent { CompositionLocalProvider(LocalShelfUi provides ui) {
            Box(Modifier.width(384.dp).height(64.dp).testTag("page")) { BookWaveform(item, .5, 64.dp, playhead = line) }
        } }
        val card = picture()
        val middle = marks(card, card.height / 2)
        assertEquals(List(48) { 0 } + List(48) { 0x77 }, middle.map { it.third })
        // Above the tallest bar there's only the playhead.
        assertTrue(marks(card, 0).isEmpty())
        rule.runOnIdle { line = true }
        assertEquals(listOf(Triple(card.width / 2 - 2, 4, 0)), marks(picture(), 0))
    }

    @Test fun chapterDotsHaveTheirOwnStripAboveTheSameBars() {
        var dots by mutableStateOf<ChapterMarks?>(null)
        rule.setContent { CompositionLocalProvider(LocalShelfUi provides ui) {
            Box(Modifier.width(384.dp).testTag("page")) { BookWaveform(item, .5, 64.dp, playhead = true, marks = dots) }
        } }
        val plain = picture()
        // One at 0, two closer than 8 dp to each other, one within 3 dp of the end.
        rule.runOnIdle { dots = ChapterMarks(listOf(0.0, 96.0, 100.0, 192.0, 382.0), 384.0) }
        val marked = picture()
        assertEquals(plain.height + 16, marked.height)
        assertEquals(listOf(189 to 6, 381 to 6), marks(marked, 5).map { it.first to it.second })
        assertTrue(marks(marked, 12).isEmpty())
        // The bars and the playhead are as they were, a strip lower.
        assertTrue(plain.sameAs(Bitmap.createBitmap(marked, 0, 16, marked.width, plain.height)))
        // A book that is one long chapter has no strip.
        rule.runOnIdle { dots = ChapterMarks(emptyList(), 384.0) }
        assertEquals(plain.height, picture().height)
    }
}
