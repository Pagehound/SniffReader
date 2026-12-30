package codes.noli.sniffreader.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.WaveformBook
import codes.noli.sniffreader.domain.WaveformNews
import codes.noli.sniffreader.domain.WaveformStatus
import codes.noli.sniffreader.listen.Playing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h824dp-port-notnight-320dpi")
class WaveformStatusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class News(first: WaveformStatus?) : WaveformNews {
        override val status = MutableStateFlow(first)
        val watching = mutableListOf<String?>()
        val retried = mutableListOf<String?>()
        var answer = CompletableDeferred<Boolean>()
        override suspend fun watch(recording: String?) {
            watching += recording
            try { awaitCancellation() } finally { watching -= recording }
        }
        override suspend fun retry(recording: String?): Boolean { retried += recording; return answer.await() }
        var fresh = CompletableDeferred<Unit>()
        override suspend fun refreshed() = fresh.await()
    }

    private fun book(id: Long, title: String, item: String = "ph:-$id") = LibraryBook(bookId = id, title = title, sortTitle = title.lowercase(), authors = listOf("Lee"),
        hasText = false, audio = Audio(item, listOf("Chris"), 9000.0, at = 100.0, status = ReadStatus.READING, latest = true, here = true),
        status = ReadStatus.READING, lastOpenedAt = 100 - id)
    private var drawn = 0
    private var books = listOf(book(1, "Coast"), book(2, "Folder tale", "folder:2")) + (3L..9).map { book(it, "Volume $it") }
    private val base = WaveformStatus(2, 9, 6, "r3", 600, failed = mapOf("r4" to Long.MAX_VALUE / 2))
    private val news = News(base)
    private fun recordings(measured: Boolean = false) = books.filter { it.bookId != 2L }.associate { it.audio!!.itemId to WaveformBook("r${it.bookId}", it.bookId, it.title, measured) }
    private var ui by mutableStateOf(ShelfUi(recordings = recordings(), news = news, canRetryWaveforms = true, onBook = {}))
    private fun playing(b: LibraryBook) = Playing(b.audio!!.itemId, b.bookId, b.title, b.authors, emptyList(), null, emptyList(), 9000.0, at = 100.0)
    private var audio by mutableStateOf(AudioState())
    private lateinit var input: androidx.compose.ui.input.InputModeManager
    private fun start(open: Long? = null) {
        val session = Session.SignedIn(Account("https://books.example.com", "reader", "x", "d"), expired = false)
        audio = if (open == null) AudioState() else AudioState(playing(books.first { it.bookId == open }), open = open)
        rule.setContent {
            input = androidx.compose.ui.platform.LocalInputModeManager.current
            CompositionLocalProvider(LocalShelfUi provides ui) { SrTheme {
                androidx.compose.foundation.layout.Box(Modifier.testTag("app").drawWithContent { drawn++; drawContent() }) { MainScreen(MainState(session, Library(books, emptyMap(), SyncLine.UpToDate(1), 1, "OK"), Settings(), 2), SignInState(), "1", true, MainActions(), audio = audio) }
            } }
        }
        rule.waitForIdle()
    }
    private fun shows(text: String) = rule.onNodeWithText(text, substring = true).assertExists()
    private fun gone(text: String) = rule.onNodeWithText(text, substring = true).assertDoesNotExist()
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }

    @Test fun thePlayerSaysWhyAndLeadsToActivityAndBack() {
        start(open = 1)
        shows("Waveform waiting its turn.")
        assertEquals(listOf<String?>("r1"), news.watching)
        rule.onNodeWithText("See progress", useUnmergedTree = true).performClick()
        shows("2 of 9 ready")
        shows("6 left to draw, about 10 min · 1 needs attention")
        back()
        shows("Waveform waiting its turn.")
        gone("2 of 9 ready")
        rule.runOnIdle { news.status.value = base.copy(current = "r1") }
        shows("Drawing this book’s waveform now.")
        // The shelf is read again when it arrives. Nothing blinks, and then there's nothing to say or to ask.
        rule.runOnIdle { ui = ui.copy(recordings = emptyMap(), resolved = false) }
        shows("Drawing this book’s waveform now.")
        rule.runOnIdle { ui = ui.copy(recordings = recordings(measured = true), resolved = true) }
        gone("Drawing this")
        gone("See progress")
        assertTrue(news.watching.isEmpty())
    }

    @Test fun tooLongHasNoLink() {
        news.status.value = base.copy(unavailable = setOf("r1"))
        start(open = 1)
        shows("This recording is too long for a waveform.")
        gone("See progress")
    }

    @Test fun aFolderBookAnOlderServerAndOfflineSayNothing() {
        start(open = 2)
        gone("aveform")
        assertTrue(news.watching.isEmpty())
        rule.runOnIdle { audio = AudioState(playing(books[0]), open = 1) }
        shows("Waveform waiting its turn.")
        rule.runOnIdle { news.status.value = null }
        gone("aveform")
        // It keeps asking: she may be back online in a moment.
        assertEquals(listOf<String?>("r1"), news.watching)
    }

    @Test fun onlyAScreenInFrontOfHerAsks() {
        start()
        assertTrue(news.watching.isEmpty())
        // The small player on Home waits for its waveform too.
        rule.runOnIdle { audio = AudioState(playing(books[0])) }
        rule.waitForIdle()
        assertEquals(listOf<String?>("r1"), news.watching)
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.waitForIdle()
        assertEquals(setOf("r1", null), news.watching.toSet())
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        rule.waitForIdle()
        assertTrue(news.watching.isEmpty())
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals(2, news.watching.size)
    }

    @Test fun workOnTheShelfStaysInItsRowOnHomeWithoutWaveforms() {
        ui = ui.copy(tasks = listOf(ShelfTask("Volume 4", "Pagehound\nPaused", 4) {}))
        start()
        shows("Volume 4 · Pagehound\nPaused")
        gone("aveform")
        rule.onNodeWithContentDescription("Activity").performClick()
        // One entry with everything about it.
        assertEquals(1, rule.onAllNodesWithText("Needs attention", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Needs attention", substring = true).assert(androidx.compose.ui.test.hasText("Paused", substring = true))
    }

    @Test fun tryAgainIsSentOnceAndSaysWhenItDidNotArrive() {
        start()
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.onNodeWithText("Try again").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Try again").assertIsNotEnabled()
        rule.runOnIdle { news.answer.complete(false) }
        shows("Couldn’t reach Pagehound. Try again.")
        // It may have arrived all the same, so not before there's news.
        rule.onNodeWithContentDescription("Try again, Volume 4").assertIsNotEnabled()
        rule.runOnIdle { news.fresh.complete(Unit) }
        news.answer = CompletableDeferred(true)
        rule.waitForIdle()
        rule.onNodeWithText("Try again").performClick()
        rule.waitForIdle()
        gone("Couldn’t reach Pagehound")
        assertEquals(listOf<String?>("r4", "r4"), news.retried)
        // All of them at once, and only for someone who may.
        rule.runOnIdle { news.status.value = base.copy(failed = (4..7).associate { "r$it" to 1L }) }
        shows("4 books couldn’t be read")
        rule.onNodeWithText("Try all again").performClick()
        rule.waitForIdle()
        assertEquals("", news.retried.last())
        rule.runOnIdle { ui = ui.copy(canRetryWaveforms = false) }
        gone("Try all again")
    }

    @Test fun activityFromThePlayerShowsTheDownloadToo() {
        books = books.map { if (it.bookId == 9L) it.copy(audio = it.audio!!.copy(here = false, onItsWay = true, latest = false)) else it }
        start(open = 1)
        rule.runOnIdle { audio = audio.copy(downloading = flowOf(AudioDownload(Account("https://books.example.com", "reader", "x", "d").key, "ph:-9", 50, 100, active = true))) }
        rule.onNodeWithText("See progress", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        var page = 0
        while (rule.onAllNodesWithText("Volume 9", substring = true).fetchSemanticsNodes().isEmpty() && page++ < 3) rule.onNodeWithContentDescription("Next page").performClick()
        shows("Volume 9")
        shows("50%")
    }

    @Test fun lessTimeLeftIsNotDrawnUntilItReadsDifferently() {
        start()
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.waitForIdle()
        // Only a picture makes it draw, and one more doesn't draw what hasn't changed.
        fun draws(): Int { rule.waitForIdle(); rule.onNodeWithTag("app").captureToImage(); return drawn }
        draws()
        fun after(next: WaveformStatus): Int { val n = draws(); rule.runOnIdle { news.status.value = next }; return draws() - n }
        assertEquals(0, after(base.copy()))
        assertEquals(0, after(base.copy(secondsLeft = 590)))
        assertTrue(after(base.copy(secondsLeft = 500)) > 0)
        assertTrue(after(base.copy(ready = 3, waiting = 5)) > 0)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aRefreshLeavesFocusAndPageAlone() {
        news.status.value = base.copy(failed = (4..6).associate { "r$it" to Long.MAX_VALUE / 2 }, retrying = listOf("r7", "r8", "r9"))
        start()
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.onNodeWithContentDescription("Next page").performClick()
        val row = rule.onNodeWithText("Volume 9", substring = true)
        while (runCatching { row.assertIsDisplayedNow() }.isFailure) rule.onNodeWithContentDescription("Next page").performClick()
        // Buttons only take focus from keys, as on a reader with page buttons.
        rule.runOnIdle { assertTrue(input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)) }
        row.requestFocus()
        row.assertIsFocused()
        // The same again, then less time left, then a book that's done.
        for (next in listOf(news.status.value!!.copy(), news.status.value!!.copy(secondsLeft = 540), news.status.value!!.copy(ready = 3, waiting = 5, current = null))) {
            rule.runOnIdle { news.status.value = next }
            rule.waitForIdle()
            row.assertIsFocused()
            row.assertIsDisplayedNow()
        }
    }
    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertIsDisplayedNow() = org.junit.Assert.assertTrue(fetchSemanticsNode().layoutInfo.isPlaced)
}
