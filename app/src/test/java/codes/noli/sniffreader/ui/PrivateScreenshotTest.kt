package codes.noli.sniffreader.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asImageBitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.pagehound.Destination
import codes.noli.sniffreader.data.pagehound.UploadOptions
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.jsonObject
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Shelf
import codes.noli.sniffreader.domain.Where
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w674dp-h896dp-port-notnight-mdpi")
class PrivateScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val book = LibraryBook(PAGEHOUND_IDS + 1, "The Orchard", "orchard", listOf("Mira Lane"),
        downloaded = true, audio = Audio("ph:-4", listOf("Iris Hall"), 3600.0))
    private val info = EditionUi(ebookSource = "Pagehound", audioSource = "Pagehound",
        ebook = HostedFormat("e", "Private", true, 1, actions = listOf("share")),
        recording = HostedFormat("a", "Household", false, 0, actions = listOf("withdraw")),
        textOnly = book.copy(audio = null), audioOnly = book.copy(hasText = false, downloaded = false))

    @Test fun privateEditions() {
        rule.setContent {
            SrTheme {
                CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info }, onShare = { _, _ -> })) {
                    BookScreen(book, true, BookActions(onBack = {}), showEditions = true)
                }
            }
        }
        rule.onNodeWithText("Private ebook").assertIsDisplayed()
        rule.onNodeWithText("Audiobook in Household").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/private-editions.png")
    }

    @Test fun missingActionsLeaveTheEditionLabelsReadOnly() {
        val passive = info.copy(ebook = info.ebook!!.copy(actions = emptyList()))
        rule.setContent {
            SrTheme {
                CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { passive },
                    onShare = { _, _ -> error("Sharing was unavailable") })) {
                    BookScreen(book, true, BookActions(), showEditions = true)
                }
            }
        }
        rule.onNodeWithText("Private ebook").assertIsDisplayed().assertHasNoClickAction()
    }

    @Test fun usingMyEditionNeedsAnExplicitConfirmation() {
        var joined = false
        val next = ShelfTask("Audiobook in Private · The Orchard", "Read by Sam") { joined = true }
        val available = info.copy(replacements = listOf(next))
        rule.setContent {
            SrTheme {
                CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { available })) {
                    BookScreen(book, true, BookActions(), showEditions = true)
                }
            }
        }
        rule.onNodeWithText("Use my edition").performClick()
        rule.onNodeWithText(next.title).performClick()
        rule.onNodeWithText("Change my match?").assertIsDisplayed()
        assertTrue(!joined)
        rule.onNodeWithText("Use my edition").performClick()
        assertTrue(joined)
    }

    @Test fun privateFilters() {
        rule.setContent {
            SrTheme {
                var scope by remember { mutableStateOf(LibraryScope.ALL) }
                CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info }, onScope = { scope = it },
                    scope = scope, onUpload = {})) {
                    HomeScreen(Library(listOf(book), emptyMap(), SyncLine.UpToDate(1), 1, "OK"),
                        Settings(), HomeTab.BOOKS, Shelf.ALL, Where.ANYWHERE, HomeActions(), 2)
                }
            }
        }
        rule.onNodeWithContentDescription("Filters").performClick()
        rule.onNodeWithText("All books").assertIsSelected()
        rule.onNodeWithText("Private").performClick().assertIsSelected()
        rule.captureScreen("src/test/screenshots/private-filters.png")
        rule.onNodeWithText("Shared").performClick().assertIsSelected()
    }

    @Test fun pausedPrivateDoesNotSelectTheOnlySharedLibrary() {
        val home = Destination("home", "Household", false)
        val options = UploadOptions(listOf(home), defaultPrivate = true, enabled = true)
        rule.setContent {
            SrTheme { Column {
                ScreenHeader("Upload book", {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    var chosen by remember { mutableStateOf(options.initial(false, null)) }
                    Destinations(options, chosen, fixed = false) { chosen = it }
                }
            } }
        }
        rule.onNodeWithText("Household").assertIsNotSelected().performClick()
        rule.onNodeWithText("Everyone in Household can open this book.").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w375dp-h812dp-port-notnight-mdpi") fun privateMatch() {
        RuntimeEnvironment.setFontScale(2f)
        val choices = mutableListOf<String>()
        val match = jsonObject("""{"kind":"audio","title":"The Orchard","author":"Mira Lane","name":"Household","duplicate":false}""")
        rule.setContent {
            SrTheme { Column {
                ScreenHeader(matchHeading(match), {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    MatchChoice(match) { action, _ -> choices.add(action) }
                }
            } }
        }
        assertTrue(choices.isEmpty())
        rule.captureScreen("src/test/screenshots/private-match-large.png")
        rule.onNodeWithText("Keep private").assertIsDisplayed().assertIsFocused().performClick()
        assertEquals(listOf("keep_private"), choices)
    }

    private fun artwork(audio: Boolean): androidx.compose.ui.graphics.ImageBitmap {
        val bitmap = Bitmap.createBitmap(160, if (audio) 160 else 240, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
        Canvas(bitmap).apply {
            drawColor(Color.BLACK)
            paint.textSize = 19f
            drawText(if (audio) "Orchard Road" else "The Orchard", 80f, 30f, paint)
            drawCircle(80f, height * 0.50f, 35f, paint)
            drawRect(77f, height * 0.50f, 83f, height * 0.77f, paint)
            paint.textSize = 14f
            drawText("Mira Lane", 80f, height - 12f, paint)
        }
        return bitmap.asImageBitmap()
    }

    @Test fun privateMatchWithArt() {
        val match = jsonObject("""{"kind":"audio","title":"Orchard Road","author":"Mira Lane","name":"Household","duplicate":false}""")
        val image = artwork(true)
        rule.setContent {
            SrTheme { Column {
                ScreenHeader(matchHeading(match), {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    MatchChoice(match, art = { PreviewJacket(true, image) }) { _, _ -> error("Unexpected") }
                }
            } }
        }
        rule.onNodeWithText("Keep private").assertIsFocused()
        rule.captureScreen("src/test/screenshots/private-match.png")
    }

    @Test fun privateWithdraw() {
        val review = jsonObject("""{"action":"withdraw","name":"Household",
            "message":"Everyone in Household loses access, including you.","canConfirm":true,
            "editions":[{"title":"The Orchard","author":"Mira Lane","kind":"epub","status":"ready","metadata":{}}]}""")
        rule.setContent {
            SrTheme { Column {
                ScreenHeader(reviewHeading(review), {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    ShareReview(review, {}, { error("Unexpected") }) {}
                }
            } }
        }
        rule.onNodeWithText("Withdraw from Household?").assertIsDisplayed()
        rule.onNodeWithText("Withdraw from Household").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/private-withdraw.png")
    }

    @Test fun missingEdition() {
        val problem = publicationProblem(codes.noli.sniffreader.data.pagehound.PagehoundError(404), false)
        rule.setContent {
            SrTheme { Column {
                ScreenHeader("Manage editions", {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    EditionUnavailable(problem) {}
                }
            } }
        }
        rule.onNodeWithText("Close").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/private-unavailable.png")
    }

    @Test fun privateSeries() = reviewSeries(capture = true)

    @Test @Config(qualifiers = "w1440dp-h800dp-land-notnight-mdpi")
    fun privateSeriesWide() = reviewSeries(capture = false)

    @Test fun privateSeriesArt() = reviewSeries(capture = true, covers = true)

    private fun reviewSeries(capture: Boolean, covers: Boolean = false) {
        val portrait = if (covers) artwork(false) else null
        val square = if (covers) artwork(true) else null
        val review = jsonObject("""{"action":"share","decisionId":"review","name":"Household","library":"home",
            "message":"You lose access if you leave Household.",
            "canConfirm":true,"editions":[{"title":"The Orchard","author":"Mira Lane","kind":"epub","status":"ready",
            "metadata":{"series":[{"name":"Seasons","sequence":"1"}],"translator":"A. Martin"}},
            {"title":"Orchard Road","author":"Mira Lane","kind":"audio","status":"duplicate","existing":"a"}]}""")
        var opened = ""
        rule.setContent {
            SrTheme { Column {
                ScreenHeader("Review sharing", {})
                PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                    ShareReview(review, {}, { error("Unexpected confirmation") },
                        art = { _, audio -> PreviewJacket(audio, if (audio) square else portrait) }) { opened = it }
                }
            } }
        }
        val edition = rule.onNodeWithText("The Orchard").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithText("Translated by A. Martin").assertIsDisplayed()
        val warning = rule.onNodeWithText("You lose access if you leave Household.")
            .fetchSemanticsNode().boundsInRoot
        val confirm = rule.onNodeWithText("Share with Household").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(edition.bottom <= warning.top && warning.bottom <= confirm.top)
        if (capture) rule.captureScreen("src/test/screenshots/private-share${if (covers) "-art" else ""}.png")
        rule.onNodeWithText("Already in Household").performClick()
        assertEquals("a", opened)
    }
}
