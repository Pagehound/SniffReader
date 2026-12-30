package codes.noli.sniffreader.reader

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.ui.LocalPageKeys
import codes.noli.sniffreader.ui.ContentsRow
import codes.noli.sniffreader.ui.ContentsScreen
import codes.noli.sniffreader.ui.LocalPageTurned
import codes.noli.sniffreader.ui.LocalShelfUi
import codes.noli.sniffreader.ui.MarkCapture
import codes.noli.sniffreader.ui.ReaderBottomBar
import codes.noli.sniffreader.ui.ReaderMenuActions
import codes.noli.sniffreader.ui.ReadingPlace
import codes.noli.sniffreader.ui.ReadingMode
import codes.noli.sniffreader.ui.SavedMark
import codes.noli.sniffreader.ui.ShelfUi
import codes.noli.sniffreader.ui.SrTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h640dp-port-notnight-320dpi")
class ReaderMenuTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val overlay = mutableStateOf(Overlay.MENU)
    private val passage = mutableStateOf("She counted the boats")
    private val keys = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    private var turns = 0

    private fun menu(shelf: ShelfUi) {
        val actions = ReaderMenuActions()
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides shelf, LocalPageKeys provides keys, LocalPageTurned provides { turns++ }) {
                SrTheme {
                    ReaderMenu("The long fetch", 4, actions, overlay.value, { overlay.value = it }) {
                        Spacer(Modifier.weight(1f))
                        ReaderBottomBar(ReadingPlace(passage.value, .2), true, true, actions, ReadingMode.READ)
                    }
                }
            }
        }
    }

    @Test fun menuSwitchesModesOnTheSamePage() {
        val calls = mutableListOf<String>()
        val actions = ReaderMenuActions(onListen = { calls += "player" }, onRead = { calls += "page" }, onAlong = { calls += "along" })
        rule.setContent {
            SrTheme { ReaderBottomBar(ReadingPlace("Chapter one", .2), true, true, actions, ReadingMode.ALONG) }
        }
        for (name in listOf("Read", "Listen", "Read Along")) {
            rule.onNodeWithText(name).assertDoesNotExist()
            rule.onNodeWithContentDescription(name).assertIsDisplayed().performClick()
        }
        assertEquals(listOf("page", "player", "along"), calls)
    }

    @Test fun contentsOffersTheCurrentEditionBookmarkAndRestoresItsPage() {
        val audio = mutableStateOf(false)
        val captures = mutableListOf<Boolean>()
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(capture = { id, recording ->
                assertEquals(4L, id)
                captures += recording
                MarkCapture("Place", false) { true }
            })) {
                SrTheme {
                    ContentsScreen(List(32) { ContentsRow("Section $it", 0, it == 25) }, {}, {}, 4L, audio.value)
                }
            }
        }
        for (kind in listOf(false, true)) {
            audio.value = kind
            rule.onNodeWithText("Section 25").assertIsDisplayed()
            rule.onNodeWithContentDescription("Bookmarks").performClick()
            rule.onNodeWithText("Add bookmark here").assertIsDisplayed()
            rule.onNodeWithText("Section 25").assertDoesNotExist()
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.onNodeWithText("Section 25").assertIsDisplayed()
        }
        assertEquals(listOf(false, true), captures)
    }

    @Test fun `the sheet keeps menu bounds but owns focus and page keys until Back`() {
        var saved: String? = null
        val marks = mutableStateOf(List(30) { SavedMark("$it", false, "Chapter $it") })
        menu(ShelfUi(
            capture = { id, audio ->
                assertEquals(4L, id)
                assertFalse(audio)
                val first = passage.value
                MarkCapture(first, false) {
                    saved = first
                    marks.value = marks.value + SavedMark("new", false, first)
                    true
                }
            },
            bookmarks = { marks.value },
        ))
        val contents = rule.onNodeWithText("Contents", useUnmergedTree = true)
        val before = contents.fetchSemanticsNode().boundsInRoot
        assertTrue(before.height > 0f)
        rule.onNodeWithContentDescription("Bookmarks").performClick()
        rule.onNodeWithText("Bookmarks").assertIsDisplayed()
        assertEquals(Overlay.MARKS, overlay.value)
        rule.onNodeWithText("Contents").assertDoesNotExist()
        rule.onNodeWithText("Library").assertDoesNotExist()
        assertEquals(before, contents.fetchSemanticsNode().boundsInRoot)
        passage.value = "There should have been twelve"
        rule.onNodeWithText("She counted the boats").assertIsDisplayed()
        rule.onNodeWithText("Add bookmark here").performClick()
        rule.onNodeWithText("Saved on this device").assertIsDisplayed()
        rule.onNodeWithText("Ebook, She counted the boats").assertIsDisplayed()
        assertEquals("She counted the boats", saved)
        rule.runOnIdle {
            assertEquals(1, keys.subscriptionCount.value)
            assertTrue(keys.tryEmit(1))
        }
        rule.waitForIdle()
        assertEquals(1, turns)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Contents").assertIsDisplayed()
        rule.onNodeWithContentDescription("Bookmarks").assertIsDisplayed()
        assertEquals(0, keys.subscriptionCount.value)
        assertEquals(Overlay.MENU, overlay.value)
    }

    @Test fun `choosing a bookmark closes the sheet before opening its original edition`() {
        var opened: Pair<Long, String>? = null
        menu(ShelfUi(
            bookmarks = { listOf(SavedMark("audio", true, "42 minutes")) },
            onOpenMark = { id, mark ->
                assertEquals(Overlay.MENU, overlay.value)
                opened = id to mark
            },
        ))
        rule.onNodeWithContentDescription("Bookmarks").performClick()
        rule.onNodeWithText("Audiobook, 42 minutes").performClick()
        rule.onNodeWithContentDescription("Listen").assertIsDisplayed()
        assertEquals(4L to "audio", opened)
    }
}
