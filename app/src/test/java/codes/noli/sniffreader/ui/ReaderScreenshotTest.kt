package codes.noli.sniffreader.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.reader.Trouble
import codes.noli.sniffreader.reader.VoiceLine
import codes.noli.sniffreader.data.Amount
import codes.noli.sniffreader.data.ReadingFont
import codes.noli.sniffreader.data.TextSettings
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.reader.InputLayer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Everything the reader draws around the page. The page itself is stand-in text: the real one comes from the WebView. */
abstract class ReaderScreens(private val folder: String, private val textSize: Float) {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String, content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent { SrTheme { content() } }
        rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}reader-$name.png")
    }

    private val place = ReadingPlace("Chapter Twelve: The Harbor Light", 0.372)
    private val text = "The tide had turned an hour before dawn, and by the time Nell reached the quay the boats were already leaning on their keels. " +
        "She counted them, as she had every morning since the letter came. Eleven. There should have been twelve."

    @Composable private fun Page(footer: Boolean = true, over: @Composable () -> Unit = {}) = Box(Modifier.fillMaxSize()) {
        Column(Modifier.padding(40.dp)) {
            repeat(6) { Label(text, Type.book.copy(fontSize = 25.sp, lineHeight = 38.sp), Modifier.padding(bottom = 12.dp), align = TextAlign.Justify) }
        }
        if (footer) ReaderFooter(place, Modifier.align(Alignment.BottomCenter))
        over()
    }

    /** The reader's layers, as on the device: the one that takes her taps, and ours on top. */
    private fun tapped(vararg at: Pair<Float, Float>, pause: Long = 600, over: @Composable () -> Unit): List<String> {
        val got = ArrayList<String>(); lateinit var all: android.widget.FrameLayout
        rule.runOnUiThread {
            all = android.widget.FrameLayout(rule.activity).apply {
                addView(InputLayer(context).apply { onTurn = { by, _ -> got += "turn $by" }; onMenu = { got += "menu" } }); addView(androidx.compose.ui.platform.ComposeView(context).apply { setContent { SrTheme(paper = false) { over() } } })
            }
            rule.activity.setContentView(all)
        }
        rule.waitForIdle()
        rule.runOnUiThread { var t = android.os.SystemClock.uptimeMillis(); for ((x, y) in at) { for (what in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) { android.view.MotionEvent.obtain(t, t, what, x * all.width, y * all.height, 0).let { all.dispatchTouchEvent(it); it.recycle() }; t += 30 }; t += pause } }
        rule.waitForIdle(); return got
    }

    @Test fun `taps beside a button of ours never reach the page`() {
        val spots = arrayOf(.1f to .5f, .5f to .5f, .5f to .05f, .5f to .96f, .1f to .2f)
        assertEquals(emptyList<String>(), tapped(*spots) { FinishedScreen("T", null, null, null, FinishedActions()) }); assertEquals(emptyList<String>(), tapped(*spots) { ContentsScreen(listOf(ContentsRow("One", 0, true)), {}, {}) })
        assertEquals(emptyList<String>(), tapped(.1f to .9f, .3f to .75f, .5f to .985f) { Column { Spacer(Modifier.weight(1f)); TextPanel(TextSettings(), {}, {}) } })
        assertEquals(listOf("turn 1"), tapped(.1f to .97f, .5f to .5f) { Column { Spacer(Modifier.weight(1f)); PlaceQuestion(.6, {}, {}) } })
    }

    @Test fun `the page underneath still gets its taps, two quick ones as two`() {
        assertEquals(listOf("turn 1", "turn 1"), tapped(.6f to .5f, .6f to .5f, pause = 60) { Box(Modifier.fillMaxSize()) { ReaderFooter(place, Modifier.align(Alignment.BottomCenter)) } })
        assertEquals(listOf("turn -1", "menu", "menu"), tapped(.1f to .5f, .5f to .05f, .5f to .97f) { Box(Modifier.fillMaxSize()) { ReaderFooter(place, Modifier.align(Alignment.BottomCenter)) } })
    }

    @Test fun `the next book's cover opens it too`() {
        var next = 0; rule.setContent { SrTheme { FinishedScreen("T", "S", NextBook(1, "Second", "2", null, BookStep.READ), null, FinishedActions(onNext = { next++ })) } }
        rule.onNode(androidx.compose.ui.test.hasText("Second") and androidx.compose.ui.test.hasClickAction()).performClick(); assertEquals(1, next)
    }

    @Test fun page() = shot("page") { Page() }
    @Test fun menu() = shot("menu") { Page { Column { ReaderTopBar("The Long Fetch", ReaderMenuActions(), bookId = 1); Spacer(Modifier.weight(1f)); ReaderBottomBar(place, true, true, ReaderMenuActions()) } } }
    @Test fun menuFirstChapter() = shot("menu-first") { Page { Column {
        ReaderTopBar("A Kingdom of Smoke and Very Long Titles Indeed", ReaderMenuActions(), bookId = 1); Spacer(Modifier.weight(1f))
        ReaderBottomBar(ReadingPlace("Prologue, in Which a Great Many Things Go Wrong at Once and Nobody Is Told", 0.004), false, true, ReaderMenuActions()) } } }
    @Test fun textPanel() = shot("text") { Page { Column { Spacer(Modifier.weight(1f)); TextPanel(TextSettings(), {}, {}) } } }
    @Test fun textPanelLargest() = shot("text-largest") { Page { Column { Spacer(Modifier.weight(1f))
        TextPanel(TextSettings(ReadingFont.BOOK, TextSettings.SIZES.lastIndex, Amount.LARGE, Amount.SMALL, justified = false, bold = true), {}, {}) } } }
    @Test fun contents() = shot("contents") {
        val rows = listOf("Cover", "Title Page", "Dedication", "Part One: Slack Water") + (1..24).map { "Chapter $it" }
        ContentsScreen(rows.mapIndexed { i, t -> ContentsRow(t, if (t.startsWith("Chapter")) 1 else 0, current = i == 15) }, {}, {})
    }
    @Test fun guide() = shot("guide") { ReaderGuide {} }
    @Test fun question() = shot("question") { Page { Column { Spacer(Modifier.weight(1f)); PlaceQuestion(0.61, {}, {}); ReaderFooter(place) } } }
    @Test fun problem() = shot("problem") { ReaderProblem("The Long Fetch", Trouble.FILE, {}, {}) }
    @Test fun problemFolder() = shot("problem-folder") { ReaderProblem("The Long Fetch", Trouble.FOLDER, {}, {}) }
    @Test fun problemSpace() = shot("problem-space") { ReaderProblem("The Long Fetch", Trouble.SPACE, {}, {}) }
    @Test fun menuListen() = shot("menu-listen") { Page { Column { ReaderTopBar("Slack Water", ReaderMenuActions(), bookId = 1); Spacer(Modifier.weight(1f)); ReaderBottomBar(place, true, true, ReaderMenuActions(), ReadingMode.READ) } } }
    // ---- the voice in the reader ----

    private val voice = codes.noli.sniffreader.listen.Playing("i", 1, "The Long Fetch", listOf("Mary Shaw"), listOf("Nora Voice"), null,
        listOf(0.0, 900.0, 2_700.0, 4_000.0, 6_200.0, 9_000.0, 12_000.0).mapIndexed { i, s -> codes.noli.sniffreader.domain.AudioChapter(s, "00$i") }, 14_000.0, 6_900.0, on = true)
    private fun voiced(name: String, playing: codes.noli.sniffreader.listen.Playing = voice, line: VoiceLine = VoiceLine.None, away: Boolean = false) = shot(name) {
        Page { Column { Spacer(Modifier.weight(1f)); VoiceLines(line, place.chapter, away, VoiceLineActions()); ReaderStrip(playing, 1f, {}, {}, chapter = place.chapter.takeIf { !away }, onPlayer = {}) } }
    }
    private fun lined(name: String, line: VoiceLine) = shot(name) { Page { Column { Spacer(Modifier.weight(1f)); VoiceLines(line, place.chapter, false, VoiceLineActions()); ReaderFooter(place) } } }
    @Test fun voiceStrip() = voiced("voice-strip")
    @Test fun voiceStripPaused() = voiced("voice-strip-paused", voice.copy(on = false))
    @Test fun voiceAway() = voiced("voice-away", away = true)
    @Test fun voiceWent() = lined("voice-went", VoiceLine.Went("Book Five: The Long Way Round the Lantern"))
    @Test fun voiceWentHere() = lined("voice-went-same", VoiceLine.Went(place.chapter))
    @Test fun voiceAsk() = lined("voice-ask", VoiceLine.Ask("Chapter 9"))
    @Test fun voiceElsewhere() = lined("voice-elsewhere", VoiceLine.Elsewhere(ServerListening(26_978.0, false, null), "Chapter 31"))
    @Test fun voiceElsewhereFinished() = lined("voice-elsewhere-finished", VoiceLine.Elsewhere(ServerListening(33_400.0, true, null), null))
    @Test fun voiceFinding() = lined("voice-finding", VoiceLine.Finding)
    @Test fun voiceNotFound() = lined("voice-not-found", VoiceLine.NotFound("Chapter 9"))
    @Test fun voiceNotFoundFolder() {
        var action = ""
        shot("voice-not-found-folder") {
            Page { Column {
                Spacer(Modifier.weight(1f))
                VoiceLines(VoiceLine.NotFound(null, folder = true), place.chapter, false,
                    VoiceLineActions(onFolder = { action = "check" }, onCancel = { action = "dismiss" }))
                ReaderFooter(place)
            } }
        }
        rule.onNodeWithText("Check folder").performClick()
        assertEquals("check", action)
        rule.onNodeWithText("Not now").performClick()
        assertEquals("dismiss", action)
    }
    @Test fun voiceNotFoundOffline() = lined("voice-not-found-offline", VoiceLine.NotFound(null, offline = true))
    @Test fun voiceControls() = shot("voice-controls") { Page { Column { Spacer(Modifier.weight(1f)); VoiceControls(voice, codes.noli.sniffreader.data.ListeningSettings(), AudioActions(), {}, {}, chapter = place.chapter) } } }
    @Test fun menuListenHere() = shot("menu-listen-here") { Page { Column { ReaderTopBar("Slack Water", ReaderMenuActions(), bookId = 1); Spacer(Modifier.weight(1f)); ReaderBottomBar(place, true, true, ReaderMenuActions(), ReadingMode.ALONG) } } }

    @Test fun finishedHeard() = shot("finished-heard") { FinishedScreen("Slack Water", "The Tidewater Letters", NextBook(3, "The Long Fetch", "3", null, BookStep.READ), null, FinishedActions(onBack = "Back to Book Five" to {})) }
    @Test fun finishedListen() = shot("finished-listen") { FinishedScreen("Slack Water", "The Tidewater Letters", NextBook(-3, "The Long Fetch", "3", null, BookStep.GET, codes.noli.sniffreader.domain.ListenStep.LISTEN, "Audiobook, 14 h 24 min"), null, FinishedActions()) }
    @Test fun finishedFolder() = shot("finished-folder") { FinishedScreen("Slack Water", "The Tidewater Letters", NextBook(3, "The Long Fetch", "3", null, BookStep.READ), null, FinishedActions(onRemove = null)) }
    @Test fun finished() = shot("finished") { FinishedScreen("Slack Water", "The Tidewater Letters", NextBook(3, "The Long Fetch", "3", null, BookStep.READ), null, FinishedActions()) }
    @Test fun finishedGet() = shot("finished-get") { FinishedScreen("A Kingdom of Smoke and Very Long Titles", "Ash and Lantern", NextBook(4, "Another Quite Long Title for a Book", "2.5", null, BookStep.GET), "Book 3 of Ash and Lantern isn't in the library.", FinishedActions()) }
    @Test fun finishedMissing() = shot("finished-missing") { FinishedScreen("Landfall", "The Tidewater Letters", null, "Book 5 of The Tidewater Letters isn't in the library.", FinishedActions()) }
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w674dp-h896dp-port-notnight-300dpi")
class ReaderScreenshotTest : ReaderScreens("", 0.85f)
