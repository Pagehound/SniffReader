package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.AudioFolderInfo
import codes.noli.sniffreader.data.folder.FolderIssue
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isDisplayed
import codes.noli.sniffreader.domain.Places
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.captureRoboImage
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.RunningAnalysis
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.ListeningSettings
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.Shape
import codes.noli.sniffreader.domain.Sound
import codes.noli.sniffreader.domain.WaveformBook
import codes.noli.sniffreader.domain.WaveformNews
import codes.noli.sniffreader.domain.WaveformRef
import codes.noli.sniffreader.domain.WaveformStatus
import codes.noli.sniffreader.domain.sharedLevels
import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.listen.StopAfter
import codes.noli.sniffreader.listen.VoiceTrouble
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.domain.BookCollection
import codes.noli.sniffreader.domain.BookSort
import codes.noli.sniffreader.domain.BookFormat
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.Shelf
import codes.noli.sniffreader.domain.Shelves
import codes.noli.sniffreader.domain.Where
import codes.noli.sniffreader.domain.sortTitle
import androidx.compose.ui.test.onAllNodesWithText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Use the unscaled device density and visible bounds, including on paged screens.
 * A row may contain another action (for example, a book and its Read button). */
internal fun ComposeTestRule.captureScreen(path: String) {
    onRoot().captureRoboImage(path)
    val min = with(density) { 56.dp.roundToPx() }
    val targets = onAllNodes(hasClickAction()).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }
    for ((i, node) in targets.withIndex()) {
        val box = node.boundsInRoot
        org.junit.Assert.assertTrue("$path squeezed $box: ${node.config}", box.width >= min && box.height >= min)
        val ancestors = generateSequence(node.parent) { it.parent }.map { it.id }.toSet()
        for (other in targets.take(i)) {
            if (other.id !in ancestors) org.junit.Assert.assertFalse(
                "$path overlap $box and ${other.boundsInRoot}: ${node.config} and ${other.config}",
                box.overlaps(other.boundsInRoot)
            )
        }
    }
}

/**
 * Go 7 screenshot baseline at 674 x 896 dp, 300 dpi and a font scale of 0.85.
 * Titles are public-domain or made up; covers are drawn here.
 */
abstract class Screens(private val folder: String, private val textSize: Float) {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val now = 1_800_000_000_000

    @Before fun setUp() {
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(ApplicationProvider.getApplicationContext()).coroutineContext(Dispatchers.Unconfined).build())
    }

    /** As if Pagehound had measured this one. The values are the ones every Pagehound app is tested with. */
    private fun ShelfUi.measured(itemId: String) = copy(
        waveform = { if (it == itemId) WaveformRef(it, "g", "/v1/waveforms/1") else null },
        waveforms = KnownWaveforms(itemId to Shape("g", Sound.bars(sharedLevels()))),
    )

    /** Pagehound is still drawing them. */
    private fun ShelfUi.drawing(status: WaveformStatus, titles: List<String>) = copy(
        recordings = titles.mapIndexed { i, title -> heard(title).let { it.audio!!.itemId + i to WaveformBook("r$i", it.bookId, title, false) } }.toMap(),
        news = object : WaveformNews by WaveformNews.None { override val status = MutableStateFlow<WaveformStatus?>(status) },
        canRetryWaveforms = true, onBook = {}, onActivity = {},
    )
    @Composable private fun ActivitySheet(status: WaveformStatus) {
        val jobs = listOf(ShelfTask("Slack Water", "Pagehound\nMatching narration (42%)", heard("Slack Water").bookId) {})
        CompositionLocalProvider(LocalShelfUi provides ShelfUi(tasks = jobs, lastSync = "Dec 30, 2026, 9:41 AM")
            .drawing(status, listOf("The Drowned Bell", "Harbour Songs", "Slack Water", "Salt and Iron Weather"))) {
            HomeScreen(library(b = heard), Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE, HomeActions(), now,
                panelState = remember { mutableStateOf(HomePanel.ACTIVITY) })
        }
    }
    private fun activity(name: String, status: WaveformStatus) = shot(name) { ActivitySheet(status) }
    private val later get() = System.currentTimeMillis() + 24 * 3_600_000L + 60_000
    @Test fun activityWaveforms() {
        activity("activity-waveforms", WaveformStatus(13, 47, 33, "r0", 1140, failed = mapOf("r1" to later)))
        rule.onNodeWithText("Drawing now", substring = true).assertExists()
        org.junit.Assert.assertEquals(1, rule.onAllNodesWithText("Slack Water", substring = false).fetchSemanticsNodes().count { it.boundsInRoot.top > 0 && "Matching" in it.config.toString() })
    }
    @Test fun activityManyFailures() = activity("activity-waveforms-failed", WaveformStatus(1, 6, 1, "r0", 50, failed = (4..7).associate { "r$it" to later }))

    /** Every retry can still be reached, on a page of its own if it has to be. */
    @Test fun activityWaveformsLargest() {
        largest("activity-waveforms-largest", "Sync now") { ActivitySheet(WaveformStatus(13, 47, 33, "r0", 1140, failed = mapOf("r1" to later))) }
        reaches("Try again")
    }
    private fun reaches(label: String) {
        findPage(label)
        val button = rule.onNodeWithText(label).fetchSemanticsNode()
        org.junit.Assert.assertTrue("$label is cut off: ${button.boundsInRoot}", button.boundsInRoot.height >= button.size.height - 1 &&
            button.boundsInRoot.bottom <= rule.onRoot().fetchSemanticsNode().boundsInRoot.bottom - with(rule.density) { 41.dp.toPx() })
    }
    /** Nothing between the summary and the failure, which has every line there can be. */
    @Test fun activityFailuresLargestStayReachable() {
        val status = mutableStateOf(WaveformStatus(13, 47, 33, resting = true, failed = mapOf("r2" to later)))
        largest("activity-waveforms-resting-largest", "Sync now") { ActivitySheet(status.value) }
        reaches("Try again")
        rule.runOnIdle { status.value = WaveformStatus(1, 6, 1, resting = true, failed = (4..7).associate { "r$it" to later }) }
        rule.waitForIdle()
        while (rule.onNodeWithContentDescription("Previous page").isDisplayed() && !rule.onNodeWithText("Sync now").isDisplayed()) rule.onNodeWithContentDescription("Previous page").performClick()
        reaches("Try all again")
    }

    @Composable private fun NotedPlayer(status: WaveformStatus) {
        val b = heard("Slack Water")
        val ui = ShelfUi(edition = { EditionUi(ready = false, places = Places.TOGETHER) }).drawing(status, listOf("Slack Water"))
            .let { it.copy(recordings = mapOf(b.audio!!.itemId to it.recordings.values.single())) }
        CompositionLocalProvider(LocalShelfUi provides ui) { ListenScreen(b, b.audio!!, playing(b.title), ListeningSettings(), AudioActions(), {}) }
    }
    private fun noted(name: String, status: WaveformStatus) = shot(name) { NotedPlayer(status) }
    @Test fun playerWaitingForTheHoursLargest() {
        largest("pagehound-player-hours-largest", "See progress") { NotedPlayer(WaveformStatus(3, 6, 3, resting = true)) }
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed()
        rule.onNodeWithContentDescription("Sleep timer").assertIsDisplayed()
    }
    @Test fun playerWithoutAWaveform() = noted("pagehound-player-drawing", WaveformStatus(3, 6, 3, "r0"))
    /** The longest of the reasons. */
    @Test fun playerWaitingForTheHours() {
        noted("pagehound-player-hours", WaveformStatus(3, 6, 3, resting = true))
        rule.onNodeWithText("See progress", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed()
    }

    private fun shot(name: String, measured: String = "", content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(
                canDownloadEbooks = true, canDownloadAudio = true, onRate = { _, _, _ -> },
                edition = { EditionUi(ready = false, places = Places.TOGETHER) },
            ).measured(measured)) { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { content() } } }
        }
        rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}$name.png")
        if (rule.onAllNodesWithContentDescription("Next page").fetchSemanticsNodes().isEmpty()) everythingShows(name)
    }

    /** Nothing scrolls. A row without room isn't cut off by Compose, it's gone, and only the tree still knows it. */
    private fun everythingShows(name: String) {
        val bottom = rule.onRoot().fetchSemanticsNode().boundsInRoot.bottom - with(rule.density) { 40.dp.toPx() }
        val nodes = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("words or a button") { androidx.compose.ui.semantics.SemanticsProperties.Text in it.config || androidx.compose.ui.semantics.SemanticsActions.OnClick in it.config }, useUnmergedTree = true).fetchSemanticsNodes()
        val gone = nodes.filter { !it.layoutInfo.isPlaced || it.size.height < 2 || it.boundsInRoot.bottom > bottom || it.boundsInRoot.height < it.size.height - 2 }
        org.junit.Assert.assertTrue("$name doesn't show: ${gone.map { "${it.config} ${it.boundsInRoot} ${it.size}" }.joinToString("\n")}", gone.isEmpty())
    }

    private fun cover(title: String, shade: Int): String {
        val f = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "${title.hashCode()}.png")
        val b = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(Color.rgb(shade, shade, shade))
            val ink = if (shade > 128) Color.BLACK else Color.WHITE
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 46f; typeface = Typeface.SERIF; textAlign = Paint.Align.CENTER }
            title.split(' ').forEachIndexed { i, w -> drawText(w, 160f, 130f + i * 56, p) }
            p.style = Paint.Style.STROKE; p.strokeWidth = 6f; drawCircle(160f, 390f, 40f, p)
        }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f.path
    }

    private var id = 0L
    private fun book(title: String, author: String, series: String? = null, index: Double? = null, status: ReadStatus = ReadStatus.NOT_STARTED,
        progress: Double = 0.0, server: Long? = null, cover: Boolean = true): LibraryBook {
        id++
        return LibraryBook(id, title, sortTitle(title), listOf(author), seriesId = series?.hashCode()?.toLong(), seriesName = series, seriesIndex = index,
            coverPath = if (cover) cover(title, (id * 67 % 256).toInt()) else null, downloaded = true, addedAt = id, status = status,
            progress = progress, serverTimestamp = server)
    }

    private val books = listOf(
        book("Dead Reckoning", "Mary Shaw", "The Tidewater Letters", 1.0, ReadStatus.FINISHED, 1.0, 10),
        book("Slack Water", "Mary Shaw", "The Tidewater Letters", 2.0, ReadStatus.READING, 0.3633, 90),
        book("The Long Fetch", "Mary Shaw", "The Tidewater Letters", 3.0),
        book("Landfall", "Mary Shaw", "The Tidewater Letters", 4.0),
        book("Ember", "Ida Crane", "Ash and Lantern", 1.0, ReadStatus.FINISHED, 1.0, 8),
        book("Cinder", "Ida Crane", "Ash and Lantern", 1.5, ReadStatus.FINISHED, 1.0, 9),
        book("A Kingdom of Smoke and Very Long Titles", "Ida Crane", "Ash and Lantern", 2.0),
        book("The Hollow Hour", "T. Vale", "Bellwether", 10.0),
        book("Foxglove", "June Hart", "The Quiet Orchard", 1.0, ReadStatus.FINISHED, 1.0, 5),
        book("Windfall", "June Hart", "The Quiet Orchard", 2.0, ReadStatus.FINISHED, 1.0, 6),
        book("Moby-Dick", "Herman Melville"), book("Emma", "Jane Austen", cover = false), book("Middlemarch", "George Eliot"),
        book("Dracula", "Bram Stoker"), book("Persuasion", "Jane Austen"),
    )

    private fun library(line: SyncLine = SyncLine.UpToDate(now - 125_000), b: List<LibraryBook>? = books) =
        Library(b, books.filter { it.seriesId != null }.associate { it.seriesId!! to sortTitle(it.seriesName!!) }, line, now, "OK")

    private fun home(name: String, library: Library, measured: String, tab: HomeTab = HomeTab.HOME) =
        shot(name, measured) { HomeScreen(library, Settings(), tab, Shelf.ALL, Where.ANYWHERE, HomeActions(), now) }
    private fun home(name: String, library: Library, tab: HomeTab = HomeTab.HOME, sort: BookSort = BookSort.RECENT, shelf: Shelf = Shelf.ALL, where: Where = Where.ANYWHERE) =
        shot(name) { HomeScreen(library, Settings(bookSort = sort), tab, shelf, where, HomeActions(), now) }

    private fun folder(name: String, line: SyncLine, b: List<LibraryBook> = books, tab: HomeTab = HomeTab.HOME, unreadable: Int = 0) =
        shot(name) { HomeScreen(library(line, b).copy(unreadable = List(unreadable) { "$it.epub" }), Settings(), tab, Shelf.ALL, Where.ANYWHERE, HomeActions(), now, folder = true) }

    @Test fun start() = shot("start") { StartScreen({}, {}) }
    /** Android's largest text. Nothing scrolls, so everything has to be there. */
    private fun largest(name: String, last: String, content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(
                canDownloadEbooks = true, canDownloadAudio = true, onRate = { _, _, _ -> },
                edition = { EditionUi(ready = false, places = Places.TOGETHER) },
            )) { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { content() } } }
        }; rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}$name.png")
        val b = rule.onNodeWithText(last).fetchSemanticsNode(); org.junit.Assert.assertTrue("$last is cut off", b.boundsInRoot.height >= b.size.height - 1 && b.boundsInRoot.bottom <= rule.onRoot().fetchSemanticsNode().boundsInRoot.bottom - 41)
    }


    @Test fun startLargest() = largest("start-largest", "Open a folder") { StartScreen({}, {}) }
    @Test fun setupBooksLargest() = largest("setup-books-largest", "Audiobooks only") { FolderSetupScreen(null, { _, _ -> }, {}) }
    @Test fun setupBooks() = shot("setup-books") { FolderSetupScreen(null, { _, _ -> }, {}) }
    @Test fun startNote() = shot("start-note") { FolderSetupScreen(FolderNote.NOT_CHOSEN, { _, _ -> }, {}) }
    @Test fun startNoPicker() = shot("start-no-picker") { FolderSetupScreen(FolderNote.NO_PICKER, { _, _ -> }, {}) }
    @Test fun homeSingles() = folder("home-singles", SyncLine.Adding(12, 340), books.filter { it.seriesId == null }.mapIndexed { i, b -> if (i == 1) b.copy(status = ReadStatus.READING, progress = .42) else b })
    @Test fun homeFolderAgain() = folder("home-folder-again", SyncLine.ChooseFolder)
    @Test fun homeFolderUnreadable() = folder("home-folder-unreadable", SyncLine.FolderUnreadable)
    @Test fun homeFolderGetting() = folder("home-folder-empty-adding", SyncLine.Adding(1, 340), emptyList())
    @Test fun homeFolderEmpty() = folder("home-folder-empty", SyncLine.UpToDate(now), emptyList())
    @Test fun homeFolderLocked() = folder("home-folder-empty-locked", SyncLine.UpToDate(now), emptyList(), unreadable = 5)
    @Test fun homeFolderGone() = folder("home-folder-empty-gone", SyncLine.ChooseFolder, emptyList())
    @Test fun homeSeries() = home("home-series", library(), HomeTab.SERIES)
    /** Six books on the Go 7. Narrow screens show fewer instead of shrinking targets. */
    @Test fun sixCoversPerPage() {
        home("home-books", library(), HomeTab.BOOKS)
        rule.onNodeWithText(if (folder.isEmpty()) "1 / 3" else "1 / 4").assertExists()
    }
    @Test fun homeBooksByAuthor() = home("home-books-author", library(SyncLine.Downloading(3, 25)), HomeTab.BOOKS, BookSort.AUTHOR)
    /** Every tap target on Home that is only text must still be 56 dp wide. */
    @Test fun textTargetsAreWideEnough() {
        home("home-books-title", library(b = tagged), HomeTab.BOOKS, BookSort.TITLE)
        for (name in listOf("Home", "Library", "Collections")) {
            val tab = if (folder.isEmpty()) rule.onNode(hasText(name) and isSelectable())
            else rule.onNodeWithContentDescription(name)
            tab.assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
            if (name == "Library") tab.assertIsSelected()
            if (folder.isNotEmpty()) rule.onNode(hasText(name) and isSelectable()).assertDoesNotExist()
        }
        val filter = rule.onNodeWithContentDescription("Filters").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp).fetchSemanticsNode().boundsInRoot
        val search = rule.onNodeWithContentDescription("Search").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(search.right, filter.left, 1f)
        org.junit.Assert.assertEquals(search.top, filter.top, 1f)
        for (tab in listOf("Series", "Authors", "Genres", "Books")) {
            val choice = if (folder.isEmpty()) rule.onNode(hasText(tab) and isSelectable()) else rule.onNodeWithContentDescription(tab)
            val bounds = choice.assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp).fetchSemanticsNode().boundsInRoot
            if (tab == "Books") choice.assertIsSelected()
            org.junit.Assert.assertTrue("$tab overlaps Filters", bounds.top >= filter.bottom)
        }
    }
    @Test fun libraryIconsAtLargestText() {
        RuntimeEnvironment.setFontScale(2f)
        val active = mutableStateOf(HomeTab.BOOKS)
        rule.setContent {
            SrTheme {
                Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) {
                    HomeScreen(library(b = tagged), Settings(), active.value, Shelf.ALL, Where.ANYWHERE,
                        HomeActions(onTab = { active.value = it }), now)
                }
            }
        }
        val filter = rule.onNodeWithContentDescription("Filters").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp).fetchSemanticsNode().boundsInRoot
        val search = rule.onNodeWithContentDescription("Search").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(search.right, filter.left, 1f)
        org.junit.Assert.assertEquals(search.top, filter.top, 1f)
        for (name in listOf("Books", "Authors", "Series", "Genres")) {
            rule.onNode(hasText(name) and isSelectable()).assertDoesNotExist()
            val choice = rule.onNodeWithContentDescription(name)
            choice.assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp).performClick()
            val bounds = choice.assertIsSelected().fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertTrue("$name overlaps Filters", bounds.top >= filter.bottom)
        }
        rule.captureScreen("src/test/screenshots/${folder}home-genres-largest.png")
    }

    private val tagged = codes.noli.sniffreader.domain.Genres.fill(books.mapIndexed { i, b -> b.copy(tags = listOf(listOf("Fantasy"), listOf("Mystery"), listOf("Classics", "Romance"))[if (b.seriesId == null) 2 else i % 2]) })
    /** Someone drawn, not a real person. */
    private fun face(name: String): String {
        val f = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "face-${name.hashCode()}.png"); val b = Bitmap.createBitmap(300, 380, Bitmap.Config.ARGB_8888)
        Canvas(b).apply { drawColor(Color.rgb(205, 205, 205)); val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(60, 60, 60); drawOval(30f, 260f, 270f, 520f, p); p.color = Color.rgb(120, 120, 120); drawCircle(150f, 160f, 80f, p) }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; return f.path
    }
    @Test fun homeAuthorPhotos() = home("home-authors-photos", library(b = tagged).copy(photos = listOf("Mary Shaw", "Ida Crane", "Jane Austen").associateWith(::face)), HomeTab.AUTHORS)
    @Test fun homeAuthors() = home("home-authors", library(b = tagged), HomeTab.AUTHORS)
    @Test fun homeGenres() = home("home-genres", library(b = tagged), HomeTab.GENRES)
    @Test fun homeSorting() {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { HomeScreen(library(b = tagged), Settings(), HomeTab.BOOKS, Shelf.ALL, Where.ANYWHERE, HomeActions(), now) } } }
        rule.onNodeWithContentDescription("Filters").performClick(); rule.onNodeWithText("Sort books").performClick(); rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}home-books-sorting.png")
    }
    @Test fun author() = shot("author") { AuthorScreen(Shelves.authors(tagged + book("The Lamplighter", "Mary Shaw"), SeriesRules.shelves(tagged, emptyMap())).first { it.name == "Mary Shaw" }, BookActions()) }
    @Test fun genre() = shot("genre") { GenreScreen(Shelves.genres(tagged).first(), emptyList(), DetailActions(), BookActions()) }
    private val collections = listOf(BookCollection(1, "Beach reads", false, books.drop(7).take(5)), BookCollection(2, "Books that made me cry on the train", false, books.take(9).sortedWith(Shelves.inShelf)),
        BookCollection(3, "Family", true, books.takeLast(2)), BookCollection(4, "For winter", false, emptyList()))
    @Test fun homeCollections() = home("home-collections", library(b = tagged).copy(collections = collections), HomeTab.COLLECTIONS)
    @Test fun collection() = shot("collection") { CollectionScreen(collections[1], emptyList(), CollectionActions(), BookActions()) }
    @Test fun collectionShared() = shot("collection-shared") { CollectionScreen(collections[2], emptyList(), CollectionActions(), BookActions()) }
    @Test fun collectionEmpty() = shot("collection-empty") { CollectionScreen(collections[3], emptyList(), CollectionActions(), BookActions()) }
    @Test fun collectionDelete() = shot("collection-delete") { CollectionScreen(collections[0], emptyList(), CollectionActions(), BookActions(), askAtStart = true) }
    @Test fun bookCollections() = shot("book-collections") { BookCollectionsScreen(books[8], collections, CollectionActions(), {}) }
    @Test fun bookCollectionsNone() = shot("book-collections-none") { BookCollectionsScreen(books[8], emptyList(), CollectionActions(), {}) }
    @Test fun collectionName() = shot("collection-name") { NameScreen("New collection", "Create", "", listOf("Beach reads"), {}) {} }
    @Test fun collectionNameTaken() {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { NameScreen("Rename For winter", "Save", "For winter", listOf("Beach reads"), {}) {} } } }
        rule.onNodeWithContentDescription("Name").performTextReplacement("beach reads"); rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}collection-name-taken.png")
    }
    @Test fun genreDelete() = shot("genre-delete") { GenreScreen(Shelves.genres(tagged).first(), emptyList(), DetailActions(), BookActions(), askAtStart = true) }
    private fun details(name: String, b: LibraryBook, step: DetailStep = DetailStep.ALL) = shot(name) { DetailsScreen(b, tagged, SeriesRules.shelves(tagged, emptyMap()), DetailActions(), {}, step) }
    @Test fun details() = details("details", tagged[1].copy(genres = listOf("Mystery", "Historical Fiction")))
    @Test fun detailsSingle() = details("details-single", tagged[10])
    @Test fun detailsSeries() = details("details-series", tagged[1], DetailStep.SERIES)
    @Test fun detailsNumber() = details("details-number", tagged[1], DetailStep.NUMBER)
    private fun search(name: String, typed: String) = shot(name) {
        val series = SeriesRules.shelves(tagged, emptyMap())
        SearchScreen(androidx.compose.foundation.text.input.TextFieldState(typed), codes.noli.sniffreader.domain.SearchIndex(tagged.mapIndexed { i, b -> if (i == 3) b.copy(downloaded = false, absent = true) else b }, series, Shelves.authors(tagged, series)), BookActions())
    }
    @Test fun searchEmpty() = search("search-empty", "")
    @Test fun searchResults() = search("search-results", "tidewatr")
    @Test fun searchAuthor() = search("search-author", "jane")
    @Test fun searchNothing() = search("search-nothing", "submarine")

    private val mixed get() = books.mapIndexed { i, b -> if (i in listOf(2, 7, 13)) b.copy(downloaded = false, absent = true, removed = i == 7) else b }
    @Test fun homeUnread() = home("home-books-unread", library(b = mixed), HomeTab.BOOKS, shelf = Shelf.NOT_STARTED)
    @Test fun homeElsewhere() = home("home-books-elsewhere", library(b = mixed), HomeTab.BOOKS, where = Where.ELSEWHERE)
    @Test fun homeEverywhere() = home("home-books-everywhere", library(b = mixed), HomeTab.BOOKS)
    @Test fun homeRead() = home("home-books-read", library(), HomeTab.BOOKS, shelf = Shelf.FINISHED)
    @Test fun homeWhere() {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { HomeScreen(library(b = mixed), Settings(), HomeTab.BOOKS, Shelf.ALL, Where.ELSEWHERE, HomeActions(), now) } } }
        rule.onNodeWithContentDescription("Filters").performClick(); rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}home-books-where.png")
    }
    @Test fun homeUnreadEmpty() = home("home-books-unread-empty", library(b = books.map { it.copy(status = ReadStatus.FINISHED) }), HomeTab.BOOKS, shelf = Shelf.NOT_STARTED)

    private val about = "When the last ferry leaves without her brother, Nell Harrow has one night, one lantern and eleven letters to find out why. ".repeat(9).trim()
    private fun page(name: String, b: LibraryBook, online: Boolean = true) = shot(name) { BookScreen(b.copy(description = about), online, BookActions()) }
    private fun shelf(b: List<LibraryBook> = mixed, name: String = "The Tidewater Letters") = SeriesRules.shelves(b, emptyMap()).first { it.name == name }
    @Test fun series() = shot("series") { SeriesScreen(shelf(), true, BookActions()) }
    @Test fun sixSeriesVolumes() {
        val volumes = books.take(4) + listOf(
            book("The Crossing", "Mary Shaw", "The Tidewater Letters", 5.0),
            book("Home Waters", "Mary Shaw", "The Tidewater Letters", 6.0),
        )
        shot("series-six") { SeriesScreen(shelf(volumes), true, BookActions()) }
        if (folder.isEmpty()) rule.onNodeWithText("Home Waters").assertIsDisplayed()
    }
    @Test fun seriesGet() = shot("series-get") { SeriesScreen(shelf(mixed.map { if (it.title == "Slack Water") it.copy(status = ReadStatus.FINISHED) else it }), true, BookActions()) }
    @Test fun bookReading() = page("book-reading", books[1])
    @Test fun bookNew() = page("book-new", books[6])
    @Test fun bookFinished() = page("book-finished", books[0])
    @Test fun bookAbsent() = page("book-absent", mixed[7])
    @Test fun bookWaiting() = page("book-waiting", books[14].copy(downloaded = false), online = false)
    @Test fun bookFolder() = shot("book-folder") { BookScreen(books[1], true, BookActions(onRemove = null)) }
    @Test fun bookPlain() = shot("book-plain") { BookScreen(books[11], true, BookActions()) }

    @Test fun homeNextInSeries() = home("home-hero-next", library(SyncLine.Offline, books.filter { it.status != ReadStatus.READING }))
    @Test fun homeNoHero() = home("home-no-hero", library(SyncLine.SomeFailed(1), books.filter { it.seriesId == null }), HomeTab.BOOKS)
    @Test fun homeSignInAgain() {
        var reconnects = 0
        shot("home-sign-in-again") {
            HomeScreen(library(SyncLine.SignInAgain), Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE,
                HomeActions(onSignInAgain = { reconnects++ }), now)
        }
        rule.onNodeWithContentDescription("Settings").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
        rule.onNodeWithText("Sign in again").assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}activity-sign-in-again.png")
        rule.onNodeWithText("Sign in again").assertHeightIsAtLeast(56.dp).performClick()
        org.junit.Assert.assertEquals(2, reconnects)
    }

    @Test fun homeSignInAgainEmpty() = home("home-sign-in-again-empty", library(SyncLine.SignInAgain, emptyList()))

    @Test fun homeSignInAgainLargest() = largest("home-sign-in-again-largest", "Sign in again") {
        HomeScreen(library(SyncLine.SignInAgain), Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE, HomeActions(), now)
    }
    @Test fun homeNoSpace() = home("home-no-space", library(SyncLine.NoSpace))
    @Test fun homeGetting() = home("home-empty-checking", library(SyncLine.Checking, emptyList()))
    @Test fun homeEmptyOffline() = home("home-empty-offline", library(SyncLine.Offline, emptyList()))
    @Test fun homeEmpty() = home("home-empty", library(b = emptyList()))

    @Test fun signInUnprotected() {
        shot("sign-in-unprotected") { SignInScreen(SignInState("http://books.example.com"), { _, _, _ -> }) }
        rule.onNodeWithText("Use the HTTPS address for your Pagehound server.").assertIsDisplayed()
    }
    @Test fun signIn() = shot("sign-in") { SignInScreen(SignInState("https://books.example.com"), { _, _, _ -> }) }
    @Test fun signInBusy() = shot("sign-in-busy") { SignInScreen(SignInState("https://books.example.com", "reader", SignInStage.CONNECTING), { _, _, _ -> }) }
    @Test fun signInError() = shot("sign-in-error") {
        SignInScreen(SignInState("https://books.example.com", "reader", error = "The server didn't accept that username and password."), { _, _, _ -> })
    }

    @Test fun signInAgainError() {
        // After a refused password the form must stay, even though she is still signed in.
        val session = codes.noli.sniffreader.data.account.Session.SignedIn(codes.noli.sniffreader.data.account.Account("https://books.example.com", "reader", "x", "d"), expired = true)
        val state = MainState(session, library(SyncLine.SignInAgain), Settings(), now)
        shot("sign-in-again-error") {
            MainScreen(state, SignInState("https://books.example.com", "reader", error = "The server didn't accept that username and password.", again = true), "0.1.0", true, MainActions())
        }
        rule.onNodeWithText("The server didn't accept that username and password.").assertExists()
        rule.onNodeWithText("Library").assertDoesNotExist()
    }
    // ---- audiobooks ----

    private fun square(title: String, shade: Int): String {
        val f = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "sq-${title.hashCode()}.png")
        val b = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(Color.rgb(shade, shade, shade))
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (shade > 128) Color.BLACK else Color.WHITE; textSize = 60f; typeface = Typeface.SERIF; textAlign = Paint.Align.CENTER }
            title.split(' ').take(4).forEachIndexed { i, w -> drawText(w, 240f, 150f + i * 72, p) }
        }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f.path
    }
    private val chapters = List(12) { AudioChapter(it * 3600.0, listOf("Opening Credits", "The Harbour", "Low Tide", "Letters: The First", "A Lantern in the Fog", "006", "The Ferry", "Eleven Letters", "Nell", "The Long Way Round", "Slack Water", "End Credits")[it]) }
    private fun audio(at: Double? = null, here: Boolean = true, latest: Boolean = false, title: String = "x", status: ReadStatus = if (at != null) ReadStatus.READING else ReadStatus.NOT_STARTED) =
        Audio("item-$title", listOf("Nora Voice"), 43_200.0, 737_000_000, at, status, here = here, reachable = true, latest = latest, coverPath = square(title, 60), chaptersText = AudioText.chapters(chapters))
    private fun only(title: String, author: String, series: String? = null, index: Double? = null, at: Double? = null, here: Boolean = true) =
        book(title, author, series, index).copy(hasText = false, downloaded = false, absent = true, coverPath = square(title, (title.length * 37) % 256), audio = audio(at, here, title = title), status = if (at != null) ReadStatus.READING else ReadStatus.NOT_STARTED, progress = (at ?: 0.0) / 43_200)
    private val heard by lazy {
        val b = books.map { b -> when (b.title) {
            "Slack Water" -> b.copy(audio = audio().copy(coverPath = square(b.title, 60)), locator = """{"title":"Letters: The First"}""", pageProgress = b.progress)
            "Dead Reckoning", "Cinder", "Moby-Dick", "Foxglove" -> b.copy(audio = audio(here = false))
            else -> b
        } }
        b + only("The Drowned Bell", "T. Vale", "Bellwether", 9.0) + only("Harbour Songs", "Mary Shaw", here = false) + only("Salt and Iron Weather", "June Hart", here = false)
    }
    private fun heard(title: String) = heard.first { it.title == title }

    @Test fun homeAudio() {
        home("audio-home", library(b = heard))
        rule.onNodeWithText("Recently added").assertIsDisplayed()
        for (mode in listOf("Read", "Listen", "Read Along")) {
            rule.onNodeWithContentDescription(mode).assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
            val word = rule.onNodeWithText(mode, useUnmergedTree = true)
            if (folder.isEmpty()) word.assertIsDisplayed() else word.assertDoesNotExist()
        }
    }
    @Test fun homeAudioLargest() {
        largest("audio-home-largest", "Slack Water") {
            HomeScreen(library(b = heard), Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE, HomeActions(), now)
        }
        val badges = listOf("Audiobook", "Not on this device").flatMap { name ->
            rule.onAllNodesWithContentDescription(name, useUnmergedTree = true).fetchSemanticsNodes()
        }
        org.junit.Assert.assertTrue("Missing badges", badges.size >= 4)
        badges.forEachIndexed { i, badge ->
            for (other in badges.take(i)) org.junit.Assert.assertFalse(
                "Overlapping badges", badge.boundsInRoot.overlaps(other.boundsInRoot)
            )
        }
        // At 2× text, the Go 7 can still fit destination names but no longer fits the mode names.
        for (name in listOf("Read", "Listen", "Read Along")) {
            rule.onNodeWithContentDescription(name).assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
            rule.onNodeWithText(name, useUnmergedTree = true).assertDoesNotExist()
        }
        for (name in listOf("Home", "Library", "Collections")) {
            val tab = if (folder.isEmpty()) rule.onNode(hasText(name) and isSelectable())
            else rule.onNodeWithContentDescription(name)
            tab.assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
            if (name == "Home") tab.assertIsSelected()
        }
    }
    @Test fun homeAudioHeard() = home("audio-home-heard", library(b = heard.map { if (it.title == "Slack Water") it.copy(audio = audio(14_500.0, latest = true, title = it.title)) else it }), "item-Slack Water")
    @Test fun homeAudioOnly() = home("audio-home-only", library(b = heard.map { if (it.title == "The Drowned Bell") only("The Drowned Bell", "T. Vale", "Bellwether", 9.0, at = 9000.0) else if (it.title == "Slack Water") it.copy(status = ReadStatus.NOT_STARTED) else it }))
    @Test fun homeAudioBooks() = home("audio-books", library(b = heard), HomeTab.BOOKS, BookSort.NEWEST)
    @Test fun homeAudioMenu() {
        RuntimeEnvironment.setFontScale(textSize)
        rule.setContent { SrTheme { Box(Modifier.fillMaxSize().padding(top = 40.dp, bottom = 41.dp)) { HomeScreen(library(b = heard), Settings(bookSort = BookSort.NEWEST), HomeTab.BOOKS, Shelf.ALL, Where.ANYWHERE, HomeActions(), now, formatState = mutableStateOf(BookFormat.AUDIOBOOK)) } } }
        rule.onNodeWithContentDescription("Filters").performClick(); rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}audio-books-where.png")
    }
    @Test fun audioBook() = page("audio-book", heard("Slack Water"))
    @Test fun audioBookApart() = page("audio-book-apart", heard("Slack Water").copy(audio = audio(26_500.0, latest = true, title = "Slack Water")))
    @Test fun audioBookOnly() = page("audio-book-only", heard("The Drowned Bell"))
    @Test fun audioBookHeard() = shot("audio-book-heard", "item-The Drowned Bell") { BookScreen(only("The Drowned Bell", "T. Vale", at = 30_000.0).copy(description = about), true, BookActions()) }
    @Test fun audioBookGet() = page("audio-book-get", heard("Slack Water").copy(downloaded = false, absent = true, status = ReadStatus.NOT_STARTED, progress = 0.0, audio = audio(here = false, title = "Slack Water")))
    @Test fun audioBookOffline() = page("audio-book-offline", heard("Harbour Songs"), online = false)
    @Test fun audioSeries() = shot("audio-series") { SeriesScreen(shelf(heard, "Bellwether"), true, BookActions()) }
    private val transfer = AudioDownload("key", "item-The Drowned Bell", 317_000_000, 737_000_000, active = true)

    @Test fun audiobookDownloadHome() {
        val b = heard("The Drowned Bell")
        val library = library(b = heard.map { if (it == b) it.copy(audio = it.audio!!.copy(here = false, onItsWay = true)) else it })
        var opened = 0L
        val running = androidx.compose.runtime.mutableStateOf<RunningAnalysis?>(null)
        shot("download-home") {
            HomeScreen(library, Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE, HomeActions(onAudio = { opened = it }), now,
                running = running.value, download = transfer)
        }
        rule.onNodeWithText("Downloading 43%", substring = true).assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        org.junit.Assert.assertEquals(b.bookId, opened)
        running.value = RunningAnalysis("Slack Water", analysis(AnalysisStage.RUNNING))
        rule.onNodeWithContentDescription("Activity").performClick()
        rule.waitForIdle()
        rule.captureScreen("src/test/screenshots/${folder}download-and-analysis.png")
        rule.onNodeWithText("Analyzing 56%", substring = true).performClick()
        org.junit.Assert.assertEquals(2L, opened)
        rule.onNodeWithText("Downloading 43%", substring = true).assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        org.junit.Assert.assertEquals(b.bookId, opened)
    }

    @Test fun audiobookDownloadBook() = shot("download-book") {
        val b = heard("Slack Water")
        BookScreen(b.copy(description = about, audio = b.audio!!.copy(here = false, onItsWay = true)), true, BookActions(),
            download = transfer.copy(itemId = b.audio.itemId))
    }

    @Test fun audiobookDownloadDetail() {
        val b = heard("Slack Water")
        val recording = b.audio!!.copy(here = false, onItsWay = true)
        val d = androidx.compose.runtime.mutableStateOf(transfer.copy(itemId = recording.itemId))
        var canceled = ""
        shot("download-audiobook") {
            AudiobookScreen(b, recording, d.value.active, AudioActions(onRemove = { canceled = it }), {}, download = d.value)
        }
        rule.onNodeWithText("43%").assertIsDisplayed()
        rule.onNodeWithText("317 MB of 737 MB").assertIsDisplayed()
        d.value = d.value.copy(active = false)
        rule.waitForIdle()
        rule.onNodeWithText("Waiting for Wi-Fi").assertIsDisplayed()
        rule.onNodeWithText("43%").assertIsDisplayed()
        rule.onNodeWithText("Cancel download").assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        org.junit.Assert.assertEquals(recording.itemId, canceled)
    }

    private fun analysis(stage: AnalysisStage, percent: Int = 56) = Analysis(AnalysisTarget("key", 2, "item-x", 0), stage, percent)
    @Test fun analysisHome() {
        var opened = 0L
        shot("analysis-home") {
            HomeScreen(library(b = heard), Settings(), HomeTab.HOME, Shelf.ALL, Where.ANYWHERE, HomeActions(onAudio = { opened = it }), now,
                running = RunningAnalysis("Slack Water", analysis(AnalysisStage.RUNNING)))
        }
        rule.onNodeWithText("Analyzing 56%", substring = true).assertHeightIsAtLeast(56.dp).performClick()
        org.junit.Assert.assertEquals(2L, opened)
    }

    @Test fun analysisBook() = shot("analysis-book") {
        BookScreen(heard("Slack Water").copy(description = about), true, BookActions(), together = true, analysis = analysis(AnalysisStage.PAUSED))
    }

    @Test fun analysisPauseResumeCancel() {
        val state = androidx.compose.runtime.mutableStateOf(analysis(AnalysisStage.AVAILABLE, 0))
        val changes = mutableListOf<AnalysisAction>()
        shot("audio-page") {
            val b = heard("Slack Water")
            val recording = if (state.value.stage == AnalysisStage.AVAILABLE) b.audio!! else b.audio!!.copy(proof = codes.noli.sniffreader.domain.Proof.PROVEN)
            AudiobookScreen(b, recording, true, AudioActions(onAnalysis = { _, action -> changes += action }), {}, analysis = state.value)
        }
        fun tap(label: String) { rule.onNodeWithText(label).assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick() }
        fun show(name: String) {
            rule.waitForIdle()
            rule.captureScreen("src/test/screenshots/${folder}analysis-$name.png")
            everythingShows(name)
        }
        tap("Analyze")
        state.value = analysis(AnalysisStage.CHARGE, 0)
        rule.onNodeWithText("Plug in to analyze this book.").assertIsDisplayed()
        state.value = analysis(AnalysisStage.RUNNING)
        show("running")
        tap("Pause")
        state.value = analysis(AnalysisStage.PAUSED)
        show("paused")
        tap("Resume")
        state.value = analysis(AnalysisStage.CHARGE)
        tap("Cancel")
        show("cancel")
        tap("Keep analysis")
        tap("Cancel")
        tap("Discard analysis")
        org.junit.Assert.assertEquals(listOf(AnalysisAction.START, AnalysisAction.PAUSE, AnalysisAction.RESUME, AnalysisAction.CANCEL), changes)
        state.value = analysis(AnalysisStage.COMPLETE, 100)
        rule.onNodeWithText("Analysis complete").assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertDoesNotExist()
    }

    @Test fun audioPageTogether() = shot("audio-page-together") { heard("Slack Water").let { AudiobookScreen(it, it.audio!!.copy(proof = codes.noli.sniffreader.domain.Proof.PROVEN), true, AudioActions(), {}, wayBack = codes.noli.sniffreader.domain.AudioNote(18_720.0, ReadStatus.READING), analysis = analysis(AnalysisStage.RUNNING)) } }
    @Test fun audioPageDifferent() = shot("audio-page-different") { heard("Slack Water").let { AudiobookScreen(it, it.audio!!.copy(proof = codes.noli.sniffreader.domain.Proof.DIFFERENT), true, AudioActions(), {}) } }
    @Test fun audioBookTogether() = shot("audio-book-together") { BookScreen(heard("Slack Water").copy(description = about), true, BookActions(), together = true) }
    @Test fun audioPageServer() = shot("audio-page-server") { heard("Harbour Songs").let { AudiobookScreen(it, it.audio!!, true, AudioActions(), {}) } }

    private fun playing(title: String = "The Drowned Bell", at: Double = 9_120.0, on: Boolean = true) = heard(title).let { Playing(it.audio!!.itemId, it.bookId, it.title, it.authors, it.audio!!.narrators, it.coverPath, chapters, 43_200.0, at, on) }
    private fun voice(name: String, p: Playing, title: String = "The Drowned Bell", settings: ListeningSettings = ListeningSettings(), contents: Boolean = false, panel: Boolean = false) =
        shot(name) { heard(title).let { ListenScreen(it, it.audio!!, p, settings, AudioActions(), {}, contentsAtStart = contents, panelAtStart = panel) } }
    @Test fun voiceOn() { voice("audio-voice", playing()); rule.onNodeWithContentDescription("30 seconds back").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp); rule.onNodeWithContentDescription("Sleep timer").assertIsDisplayed() }
    @Test fun voiceWithoutCover() = shot("audio-voice-title") {
        val b = heard("The Drowned Bell").copy(coverPath = null)
        ListenScreen(b, b.audio!!.copy(coverPath = null), playing(), ListeningSettings(), AudioActions(), {})
    }

    @Test fun readAlongDownload() {
        val b = heard("Slack Water").let { it.copy(audio = it.audio!!.copy(here = false)) }
        val job = RemoteAnalysisUi("Ready to stream", required = RequiredDownload.AUDIOBOOK,
            actions = listOf(JobAction("Analyze again", true) {}))
        shot("pagehound-needs-audio") {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(
                edition = { EditionUi(remote = job, ebookSource = "Pagehound", audioSource = "Pagehound") }
            )) { BookScreen(b, true, BookActions()) }
        }
        findPage("Read Along analysis")
        rule.onNodeWithText("Read Along analysis").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Get audiobook").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/${folder}pagehound-get-audio.png")
    }

    @Test fun ratingAndClearApplyImmediately() {
        val b = heard("Slack Water").copy(description = about)
        val current = mutableStateOf<Int?>(4)
        val writes = mutableListOf<Int?>()
        shot("pagehound-book") {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(
                edition = { EditionUi(rating = current.value, ready = true, tied = true, places = Places.TOGETHER,
                    remote = RemoteAnalysisUi("Matching narration", 42, "Pagehound is checking the new recording.")) },
                onReadAlong = { _, _ -> }, onRate = { id, audio, stars ->
                    org.junit.Assert.assertEquals(b.bookId, id)
                    org.junit.Assert.assertFalse(audio)
                    writes.add(stars)
                    current.value = stars
                }
            )) { BookScreen(b, true, BookActions()) }
        }
        rule.onNodeWithText("Your rating").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "4 of 5")).performClick()
        rule.captureScreen("src/test/screenshots/${folder}pagehound-rating.png")
        rule.onNodeWithContentDescription("3 stars").performClick()
        rule.onNodeWithContentDescription("3 stars").assertIsSelected()
        rule.onNodeWithText("Clear rating").performClick()
        rule.onNodeWithText("Done").performClick()
        org.junit.Assert.assertEquals(listOf(3, null), writes)
        rule.onNodeWithText("Rate this book").assertIsDisplayed()
        findPage("Read Along update")
        rule.onNodeWithText("Read Along update").performClick()
        rule.onNodeWithText("Your current match is still available.").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/${folder}pagehound-job.png")
    }

    @Test fun liveBookmarkUsesTheTapNotTheLastDisplayTick() {
        val b = heard("Slack Water")
        var at = 102.0
        var saved: Double? = null
        val marks = mutableStateOf(listOf(SavedMark("m", true, "Chapter six · 42:00")))
        shot("pagehound-player") {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(
                capture = { _, audio ->
                    org.junit.Assert.assertTrue(audio)
                    val tapped = at
                    MarkCapture(elapsed(tapped), true, audio = true) {
                        saved = tapped
                        marks.value += SavedMark("new", true, elapsed(tapped), pending = true)
                        true
                    }
                }, bookmarks = { marks.value },
            ).measured(b.audio!!.itemId)) { ListenScreen(b, b.audio!!, playing(b.title, at = 9_100.0), ListeningSettings(), AudioActions(), {}) }
        }
        rule.onNodeWithContentDescription("Bookmarks").performClick()
        rule.onNodeWithText("01:42").assertIsDisplayed()
        at = 110.0
        rule.onNodeWithText("Add bookmark here").performClick()
        rule.onNodeWithText("Sync pending").assertIsDisplayed()
        val added = rule.onNodeWithText("Audiobook, 01:42").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val old = rule.onNodeWithText("Audiobook, Chapter six · 42:00").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(added.bottom <= old.top)
        org.junit.Assert.assertEquals(102.0, saved)
        rule.captureScreen("src/test/screenshots/${folder}pagehound-bookmarks.png")
        rule.runOnIdle { marks.value = marks.value.map { it.copy(pending = false) } }
        rule.onNodeWithText("Sync pending").assertDoesNotExist()
        rule.onNodeWithText("Audiobook, 01:42").assertIsDisplayed()
    }

    @Test fun pairedPlayerDownloadingEbook() {
        val b = heard("Slack Water").copy(downloaded = false)
        shot("pagehound-player-downloading") {
            ListenScreen(b, b.audio!!, playing(b.title), ListeningSettings(), AudioActions(), {})
        }
        rule.onNodeWithText("Downloading ebook").assertIsDisplayed()
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed()
    }

    @Test fun voicePaused() = voice("audio-voice-paused", playing(on = false), settings = ListeningSettings(skip = 10))
    @Test fun voiceQuestion() { voice("audio-voice-question", playing(on = false).copy(question = ServerListening(18_720.0, false))); rule.onNodeWithText("Stay here").assertIsDisplayed() }
    @Test fun voiceContents() {
        voice("audio-voice-contents", playing(), contents = true)
        val header = rule.onNodeWithText("Contents").fetchSemanticsNode().boundsInRoot
        for (action in listOf("Previous chapter", "Next chapter")) {
            val button = rule.onNodeWithText(action).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertTrue(header.bottom <= button.top)
        }
    }
    @Test fun voicePanel() { voice("audio-voice-panel", playing().copy(stopAfter = StopAfter.CHAPTER), settings = ListeningSettings(speed = 1.2f), panel = true); rule.onNodeWithText("60 min").assertIsDisplayed() }
    @Test fun voiceTrouble() = voice("audio-voice-format", playing(on = false).copy(trouble = VoiceTrouble.FORMAT))
    @Test fun voiceOffline() = voice("audio-voice-offline", playing("Slack Water", on = false).copy(trouble = VoiceTrouble.OFFLINE, chapters = emptyList()), "Slack Water")
    @Test fun voiceStrip() {
        val session = codes.noli.sniffreader.data.account.Session.SignedIn(codes.noli.sniffreader.data.account.Account("https://books.example.com", "reader", "x", "d"), expired = false)
        shot("audio-strip", "item-The Drowned Bell") { MainScreen(MainState(session, library(b = heard), Settings(bookSort = BookSort.NEWEST), now), SignInState(), "1.1.0", true, MainActions(), audio = AudioState(playing())) }
        rule.onNodeWithContentDescription("Pause").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
    }

    @Test fun voiceStripPaused() {
        val session = codes.noli.sniffreader.data.account.Session.SignedIn(codes.noli.sniffreader.data.account.Account("https://books.example.com", "reader", "x", "d"), expired = false)
        shot("audio-strip-paused", "item-The Drowned Bell") { MainScreen(MainState(session, library(b = heard), Settings(bookSort = BookSort.NEWEST), now), SignInState(), "1.1.0", true, MainActions(), audio = AudioState(playing(on = false))) }
        rule.onNodeWithContentDescription("Close player").assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
    }

    /** She only listens. */
    private val alone by lazy { heard.filter { !it.hasText } }
    @Test fun onlyHome() = home("only-home", library(b = alone).copy(audioOnly = true))
    @Test fun onlyBooks() = home("only-books", library(SyncLine.Checking, alone).copy(audioOnly = true), HomeTab.BOOKS)
    @Test fun onlyEmpty() = home("only-empty", library(b = emptyList()).copy(audioOnly = true))
    @Test fun onlySettings() = shot("only-settings") { SettingsScreen(SettingsInfo("", "", "1.1.0", "Last checked Dec 26, 2026, 9:41 AM", true, audioOnly = true), Settings(), {}, {}, {}, {}) }
    @Test fun bothSignOut() = shot("settings-sign-out-both") { SettingsScreen(info.copy(audioFolder = localAudio), Settings(), {}, {}, {}, {}, confirmAtStart = true) }
    @Test fun bothFolderStop() = shot("settings-folder-stop-both") { SettingsScreen(books4.copy(audioFolder = localAudio), Settings(), {}, {}, {}, {}, confirmAtStart = true) }

    private fun tab(name: String) {
        rule.onNodeWithText(name).assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        rule.waitForIdle()
    }
    /** It doesn't scroll either: what doesn't fit goes on a second page. */
    private val localAudio = AudioFolderInfo("Audiobooks", found = 23, skipped = 2, checked = 1)

    @Test fun audioFolderSettings() {
        shot("audio-folder") { SettingsScreen(info.copy(server = "", username = "", audioFolder = localAudio), Settings(), {}, {}, {}, {}) }
        findPage("Check now")
        rule.onNodeWithText("Check now").assertHeightIsAtLeast(56.dp).assertIsDisplayed()
        findPage("Change audio folder")
        rule.onNodeWithText("Change audio folder").assertHeightIsAtLeast(56.dp).assertIsDisplayed()
        findPage("Stop using audio folder")
        rule.onNodeWithText("Stop using audio folder").assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        rule.onNodeWithText("Keep folder").assertIsDisplayed()
        rule.captureScreen("src/test/screenshots/${folder}audio-folder-stop.png")
    }
    @Test fun audioFolderAndServer() = shot("audio-folder-server") {
        SettingsScreen(info.copy(audioFolder = localAudio.copy(current = 7, total = 42)), Settings(), {}, {}, {}, {}, onSync = {})
    }
    @Test fun audioFolderBook() = shot("audio-folder-book") {
        val book = heard("Slack Water")
        AudiobookScreen(book, book.audio!!.copy(itemId = "folder:id", here = true), false, AudioActions(), {}, folder = localAudio)
    }
    @Test fun audioFolderMissing() = shot("audio-folder-missing") {
        val book = heard("Slack Water")
        AudiobookScreen(book, book.audio!!.copy(itemId = "folder:id", here = false), false, AudioActions(), {}, folder = localAudio.copy(issue = FolderIssue.PERMISSION))
    }

    @Test fun expiredAccount() = shot("settings-expired") {
        CompositionLocalProvider(LocalShelfUi provides ShelfUi(onSignInAgain = {})) {
            SettingsScreen(info, Settings(), {}, {}, {}, {}, onSync = {})
        }
    }

    @Test fun expiredAccountLargest() {
        var reconnects = 0
        var syncs = 0
        var signOuts = 0
        largest("settings-expired-largest", "Sign out") {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(onSignInAgain = { reconnects++ })) {
                SettingsScreen(info, Settings(), {}, {}, { signOuts++ }, {}, onSync = { syncs++ })
            }
        }
        for (action in listOf("Sign in again", "Sync now", "Sign out")) {
            rule.onNodeWithText(action).assertIsDisplayed().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp).performClick()
        }
        rule.onNodeWithText("Sign out of Pagehound?").assertIsDisplayed()
        org.junit.Assert.assertEquals(1, reconnects)
        org.junit.Assert.assertEquals(1, syncs)
        org.junit.Assert.assertEquals(0, signOuts)
    }

    @Test fun audioSettings() {
        val settings = androidx.compose.runtime.mutableStateOf(Settings(listening = ListeningSettings(auto = codes.noli.sniffreader.domain.AutoAudio.ALL)))
        shot("settings-account") {
            SettingsScreen(info.copy(onPower = {}, audioSize = { 38_600_000_000L }, freeSpace = { 44_100_000_000L }),
                settings.value, { settings.value = it }, {}, {}, {}, onSync = {}, onReviewPlaces = {})
        }
        tab("Listening")
        rule.captureScreen("src/test/screenshots/${folder}audio-settings.png")
        findPage("Automatic downloads")
        tab("Read Along")
        rule.onNodeWithText("When switching formats").assertIsDisplayed()
        val choices = listOf("Ask me", "Keep together", "Keep separate").map {
            rule.onNodeWithText(it).assertIsDisplayed().assertHeightIsAtLeast(56.dp).fetchSemanticsNode().boundsInRoot
        }
        org.junit.Assert.assertTrue(choices.zipWithNext().all { (first, next) ->
            first.bottom <= next.top || first.right <= next.left
        })
        rule.captureScreen("src/test/screenshots/${folder}audio-settings-2.png")
        findPage("Analysis on battery")
        findPage("Gentle")
        rule.onNodeWithText("Gentle").assertHeightIsAtLeast(56.dp).assertIsDisplayed().performClick()
        org.junit.Assert.assertTrue(settings.value.listening.analyzeOnBattery)
        org.junit.Assert.assertEquals(codes.noli.sniffreader.domain.AutoAudio.ALL, settings.value.listening.auto)
        tab("Reading")
        rule.captureScreen("src/test/screenshots/${folder}settings-reading.png")
        findPage("Pictures from the internet")
        tab("Device")
        rule.captureScreen("src/test/screenshots/${folder}settings-device.png")
        findPage("Export logs")
    }
    /** While the voice reads there's less room. */
    @Test fun audioSettingsPlaying() {
        shot("settings-playing") {
            Column {
                Box(Modifier.weight(1f)) {
                    SettingsScreen(info.copy(onPower = {}), Settings(listening = ListeningSettings(analyzeOnBattery = true)), {}, {}, {}, {})
                }
                VoiceStrip(playing(), 1f, {}) {}
            }
        }
        tab("Listening")
        rule.captureScreen("src/test/screenshots/${folder}audio-settings-playing.png")
        findPage("Automatic downloads")
        tab("Read Along")
        rule.captureScreen("src/test/screenshots/${folder}audio-settings-playing-2.png")
        findPage("Gentle")
    }
    @Test fun settingsWithAudio() { shot("settings-audio") { SettingsScreen(info.copy(audioFolder = localAudio), Settings(), {}, {}, {}, {}) }; assertFits() }
    @Test fun settingsFolderWithAudio() { shot("settings-folder-audio") { SettingsScreen(books4.copy(unreadable = listOf("Novels/A Kingdom of Smoke and Very Long Titles - Ida Crane.epub", "b.epub", "c.epub", "d.epub", "e.epub"), audioFolder = localAudio), Settings(), {}, {}, {}, {}, onSync = {}) }; assertFits() }

    @Test fun homePlacesMissing() = home("home-places-missing", library(SyncLine.PlacesMissing))

    private val info = SettingsInfo("https://books.example.com", "reader", "0.1.0", "Last synced Dec 22, 2026, 9:41 AM", refreshAvailable = true)
    private val books4 = info.copy(server = "", username = "", folder = "Books", lastSync = "Last checked Dec 22, 2026, 9:41 AM")
    @Test fun settingsFolder() = shot("settings-folder") { SettingsScreen(books4, Settings(openLibrary = false), {}, {}, {}, {}, onSync = {}) }
    @Test fun settingsFolderStop() = shot("settings-folder-stop") { SettingsScreen(books4, Settings(), {}, {}, {}, {}, confirmAtStart = true) }
    /** It doesn't scroll, so everything has to be there without. */
    @Test fun settingsFits() { shot("settings") { SettingsScreen(info, Settings(), {}, {}, {}, {}) }; assertFits() }
    @Test fun settingsFolderFits() { shot("settings-folder-unreadable") { SettingsScreen(books4.copy(unreadable = listOf("Novels/A Kingdom of Smoke and Very Long Titles - Ida Crane.epub", "b.epub", "c.epub", "d.epub", "e.epub")), Settings(), {}, {}, {}, {}, onSync = {}) }; assertFits() }
    private fun findPage(label: String) {
        repeat(5) {
            if (rule.onNodeWithText(label).isDisplayed()) return
            rule.onNodeWithContentDescription("Next page").performClick()
        }
        rule.onNodeWithText(label).assertIsDisplayed()
    }
    private fun assertFits() { tab("Device"); findPage("Export logs"); val b = rule.onNodeWithText("Export logs").fetchSemanticsNode(); org.junit.Assert.assertTrue("Export logs is cut off", b.boundsInRoot.height >= b.size.height && b.boundsInRoot.bottom <= rule.onRoot().fetchSemanticsNode().boundsInRoot.bottom - 41) }
    @Test fun settingsSignOutUnsent() = shot("settings-sign-out-unsent") { SettingsScreen(info.copy(unsent = true), Settings(), {}, {}, {}, {}, confirmAtStart = true) }
    @Test fun settingsSignOut() = shot("settings-sign-out") { SettingsScreen(info.copy(refreshAvailable = false), Settings(), {}, {}, {}, {}, confirmAtStart = true) }
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w674dp-h896dp-port-notnight-300dpi")
class ScreenshotTest : Screens("", 0.85f)
