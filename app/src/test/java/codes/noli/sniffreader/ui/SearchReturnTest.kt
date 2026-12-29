package codes.noli.sniffreader.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.SearchIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w674dp-h896dp-port-notnight-300dpi")
class SearchReturnTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val books = (10L..29L).map { LibraryBook(it, "Volume $it", "volume $it", listOf("Mary Shaw")) }

    @Test fun backKeepsTheSelectedBookVisibleAfterTheKeyboardClosesAndResultsReorder() {
        val text = TextFieldState("volume")
        val room = mutableStateOf(448.dp) // three results above the keyboard
        val index = mutableStateOf(SearchIndex(books, emptyList(), emptyList()))
        val opened = mutableStateOf<Long?>(null)
        rule.setContent {
            SrTheme {
                val holder = rememberSaveableStateHolder()
                if (opened.value == null) holder.SaveableStateProvider("search") {
                    Box(Modifier.height(room.value)) {
                        SearchScreen(text, index.value, BookActions(onBook = { opened.value = it.bookId }))
                    }
                }
            }
        }
        fun open(id: Long) {
            rule.onNodeWithContentDescription("Next page").performClick()
            rule.onNodeWithText("Volume $id").performClick()
            rule.waitForIdle()
            assertEquals(id, opened.value)
        }
        open(14)
        rule.runOnIdle { room.value = 820.dp; opened.value = null }
        rule.onNodeWithText("Volume 14").assertExists()
        open(19)
        rule.runOnIdle {
            index.value = SearchIndex(books.drop(7), emptyList(), emptyList())
            opened.value = null
        }
        rule.onNodeWithText("Volume 19").assertExists()
        rule.runOnIdle { room.value = 448.dp }
        rule.onNodeWithText("Volume 19").assertExists()
    }

    @Test fun clearFromAnUnfocusedSearchLetsHerTypeAgainImmediately() {
        val text = TextFieldState("volume")
        val index = SearchIndex(books, emptyList(), emptyList())
        val keyboard = object : SoftwareKeyboardController {
            var requested = false
            override fun show() { requested = true }
            override fun hide() {}
        }
        rule.setContent {
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                SrTheme { SearchScreen(text, index, BookActions()) }
            }
        }
        rule.onNodeWithContentDescription("Clear").performClick()
        rule.onNodeWithText("Volume 10").assertDoesNotExist()
        rule.onNodeWithContentDescription("Search").assertIsFocused().performTextInput("mary")
        rule.runOnIdle {
            assertTrue(keyboard.requested)
            assertEquals("mary", text.text.toString())
        }
    }
}
