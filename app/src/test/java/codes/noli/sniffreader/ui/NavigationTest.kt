package codes.noli.sniffreader.ui

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import codes.noli.sniffreader.domain.Places
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.pagehound.SharedPair
import codes.noli.sniffreader.data.pagehound.ProgressEdition
import codes.noli.sniffreader.data.pagehound.ProgressOptions
import codes.noli.sniffreader.data.pagehound.jsonObject
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.domain.Audio
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.BookCollection
import kotlinx.coroutines.flow.MutableStateFlow
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.ReadStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Finding the way from Home to a book and back. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w674dp-h896dp-port-notnight-300dpi")
class NavigationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private fun book(id: Long, title: String, series: Boolean = true, status: ReadStatus = ReadStatus.NOT_STARTED) = LibraryBook(id, title, title.lowercase(), listOf("Mary Shaw"),
        seriesId = if (series) 7 else null, seriesName = if (series) "The Letters" else null, seriesIndex = if (series) id.toDouble() else null, downloaded = true, status = status)
    private val books = listOf(book(1, "Dead Reckoning", status = ReadStatus.FINISHED), book(2, "Slack Water"), book(3, "Emma", series = false))
    private val state = mutableStateOf(MainState(Session.SignedIn(Account("https://x", "reader", "p", "d"), false), Library(books, emptyMap(), SyncLine.UpToDate(0), 0, "OK"), Settings(), 0))
    private val calls = ArrayList<String>()

    private fun pair(job: String, revision: Int = 1, pairRevision: Int = 1) = SharedPair.shown(
        "reader", jsonObject("""{"id":"e","pair":"a","pairRevision":$pairRevision,"analysis":{"id":"$job","revision":$revision,"state":"running"}}"""),
        jsonObject("""{"id":"a","pair":"e","pairRevision":8}"""), null
    )

    @Test fun previousDownloadNeedsConfirmationAndOnlyRemovesTheEbook() {
        rule.setContent {
            val info = EditionUi(ebookSource = "Previous library", removePreviousEpub = { calls += "previous"; calls.size == 2 })
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info })) {
                SrTheme { BookScreen(books[2], true, BookActions(onRemove = { calls += "both" })) }
            }
        }
        more(); gone("Remove downloads"); tap("Remove previous download")
        shows("Remove previous download?"); tap("Cancel")
        assertEquals(emptyList<String>(), calls)
        more(); tap("Remove previous download"); tap("Remove previous download")
        shows("Couldn’t remove this copy. Close the book and try again.")
        tap("Remove previous download")
        rule.waitForIdle()
        gone("Remove previous download?")
        assertEquals(listOf("previous", "previous"), calls)
    }

    private fun sharedBook(editions: Boolean = false): androidx.compose.runtime.MutableState<SharedPair> {
        val target = mutableStateOf(pair("one"))
        val joined = books[0].copy(audio = Audio("voice", emptyList(), 120.0))
        rule.setContent {
            val shown = target.value
            val job = RemoteAnalysisUi("Analyzing", actions = listOf(JobAction("Cancel", true) {
                calls += "cancel ${shown.job}"
            }))
            val info = EditionUi(ebookSource = "Pagehound", audioSource = "Pagehound", remote = job, sharedPair = shown,
                onSeparate = { calls += "separate ${shown.ebookRevision}" })
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info })) {
                SrTheme { BookScreen(joined, true, BookActions(), showEditions = editions) }
            }
        }
        return target
    }

    @Test fun pagehoundGenreEntryExplainsWhyAFormatCannotBeSaved() {
        val hosted = books[1].copy(bookId = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 1)
        val actions = DetailActions(onGenre = { _, genre, _ -> calls += genre })
        rule.setContent {
            SrTheme { DetailsScreen(hosted, listOf(hosted), emptyList(), actions, {}, DetailStep.GENRE) }
        }
        type("Audiobook")
        rule.onNodeWithText("Add").assertIsNotEnabled()
        shows("Choose a genre such as Mystery or History.")
        type("Cozy")
        tap("Add")
        assertEquals(listOf("Cozy"), calls)
    }

    private fun mode(name: String) {
        rule.onNodeWithContentDescription(name).performClick()
        rule.waitForIdle()
    }

    @Test fun streamingWithNoFilesNeedsOneTapAndUsesTheFreshConsentStamp() {
        val book = mutableStateOf(books[1].copy(downloaded = false, absent = true, audio = Audio("ph:-21", emptyList(), 120.0)))
        val pair = pair("ready")
        val ready = mutableStateOf(false)
        val request = AlongRequest(pair, "login", 1, Places.TOGETHER, "ph:-21")
        val fetch = AlongPreparation(request, true) {
            calls += "prepare"
            book.value = book.value.copy(downloaded = true, absent = false)
            ready.value = true
            true
        }
        rule.setContent {
            val info = EditionUi(ready = ready.value, places = Places.TOGETHER, tied = true,
                sharedPair = pair, preparation = fetch, alongStamp = if (ready.value) "confirmed" else null)
            val shelf = ShelfUi(edition = { info }, onReadAlong = { id, start -> calls += "$id $start ${info.alongStamp}" })
            SrTheme {
                AlongHost(shelf, { book.value }, "book") {
                    BookScreen(book.value, true, BookActions())
                }
            }
        }
        mode("Read Along")
        // Edition readiness arrives before the independently observed recording. A different
        // proven recording must not consume the tap either.
        shows("Checking narration timings…")
        assertEquals(listOf("prepare"), calls)
        rule.runOnIdle { book.value = book.value.copy(audio = Audio("ph:-22", emptyList(), 120.0, proof = Proof.PROVEN)) }
        shows("Checking narration timings…")
        assertEquals(listOf("prepare"), calls)
        rule.runOnIdle { book.value = book.value.copy(audio = Audio("ph:-21", emptyList(), 120.0, proof = Proof.PROVEN)) }
        rule.waitForIdle()
        assertEquals(listOf("prepare", "2 CURRENT confirmed"), calls)
        assertEquals(false, book.value.audio!!.here)
        mode("Read Along")
        assertEquals(listOf("prepare", "2 CURRENT confirmed", "2 CURRENT confirmed"), calls)
    }

    @Test fun streamingOfflineRetryStartsWithoutASecondConfirmation() {
        val book = books[1].copy(audio = Audio("ph:-21", emptyList(), 120.0, proof = Proof.PROVEN))
        val online = mutableStateOf(false)
        val ready = mutableStateOf(false)
        val request = AlongRequest(pair("ready"), "login", 1, Places.ASK, "ph:-21")
        rule.setContent {
            val fetch = AlongPreparation(request, online.value) { calls += "prepare"; ready.value = true; true }
            val info = EditionUi(ready = ready.value, places = Places.ASK, preparation = fetch)
            val shelf = ShelfUi(edition = { info }, onReadAlong = { _, start -> calls += start.name })
            SrTheme { AlongHost(shelf, { book }, "book") { BookScreen(book, online.value, BookActions()) } }
        }
        mode("Read Along")
        rule.onNodeWithText("Try again").assertIsNotEnabled()
        rule.runOnIdle { online.value = true }
        tap("Try again")
        gone("Start")
        assertEquals(listOf("prepare", "CURRENT"), calls)
    }

    @Test fun cancelOrChangeOfRecordingDuringPreparationCannotOpenTheReader() {
        val book = books[1].copy(audio = Audio("ph:-21", emptyList(), 120.0))
        val target = mutableStateOf(AlongRequest(pair("first"), "login", 1, Places.TOGETHER, "ph:-21"))
        rule.setContent {
            val fetch = AlongPreparation(target.value, true) {
                try { kotlinx.coroutines.awaitCancellation() } finally { calls += "cancel" }
            }
            val info = EditionUi(ready = false, places = Places.TOGETHER, preparation = fetch)
            val shelf = ShelfUi(edition = { info }, onReadAlong = { _, _ -> calls += "opened" })
            SrTheme { AlongHost(shelf, { book }, "book") { BookScreen(book, true, BookActions()) } }
        }
        mode("Read Along")
        shows("Checking narration timings…")
        back()
        mode("Read Along")
        rule.runOnIdle { target.value = AlongRequest(pair("second"), "login", 1, Places.TOGETHER, "ph:-22") }
        gone("Checking narration timings…")
        assertEquals(listOf("cancel", "cancel"), calls)
    }

    @Test fun pairedButtonsRespectConsentConflictAndKeepApart() {
        val book = books[1].copy(audio = Audio("voice", emptyList(), 120.0, here = true))
        val info = mutableStateOf(EditionUi(ready = true, places = Places.TOGETHER, onPlaces = { calls += "changed" }))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info.value },
                onReadAlong = { id, start -> calls += "$id $start" })) {
                SrTheme { BookScreen(book, false, BookActions(onStep = { _, step -> calls += step.name },
                    onListen = { calls += "listen" })) }
            }
        }
        for (name in listOf("Read", "Listen", "Read Along")) { gone(name); mode(name) }
        assertEquals(listOf("READ", "listen", "2 CURRENT"), calls)
        info.value = info.value.copy(places = Places.ASK)
        mode("Read Along"); gone("Start")
        assertEquals(listOf("READ", "listen", "2 CURRENT", "2 CURRENT"), calls)
        info.value = info.value.copy(places = Places.APART)
        mode("Read Along"); shows("Keep separate"); back()
        info.value = info.value.copy(places = Places.TOGETHER, conflict = ShelfTask("Choose a place") { calls += "review" })
        mode("Read Along"); tap("Choose a place")
        assertEquals(listOf("READ", "listen", "2 CURRENT", "2 CURRENT", "review"), calls)
    }

    @Test fun homeStartsDirectlyWhenTiedAndRoutesDifferentPlacesToTheChooser() {
        val book = books[1].copy(pageProgress = .4, audio = Audio("voice", emptyList(), 600.0,
            at = 120.0, status = ReadStatus.READING, here = true))
        val info = mutableStateOf(EditionUi(ready = true, places = Places.ASK, tied = true,
            startAtPage = true, startAtAudio = true))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info.value },
                onReadAlong = { _, start -> calls += start.name }, onAlongSetup = { calls += "choose" })) {
                SrTheme { LeadBook(book, true, {}, {}, {}) }
            }
        }
        mode("Read Along")
        assertEquals(listOf("CURRENT"), calls)
        info.value = info.value.copy(tied = false, startAtCurrent = false)
        mode("Read Along")
        assertEquals(listOf("CURRENT", "choose"), calls)
    }

    @Test fun differentPlacesRequireAChoiceAndBackLeavesBothAlone() {
        val book = books[1].copy(pageProgress = .4, audio = Audio("voice", emptyList(), 600.0,
            at = 120.0, status = ReadStatus.READING, here = true))
        val info = EditionUi(ready = true, places = Places.ASK, tied = false,
            startAtPage = true, startAtAudio = true, startAtCurrent = false)
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info },
                onReadAlong = { _, start -> calls += start.name })) {
                SrTheme { BookScreen(book, true, BookActions()) }
            }
        }
        mode("Read Along")
        shows("Start from the page"); shows("Start from the audio"); gone("Start")
        back()
        assertEquals(emptyList<String>(), calls)
        mode("Read Along"); tap("Start from the audio")
        assertEquals(listOf("AUDIO"), calls)
    }

    @Test fun pausedPlayerCanReadOrReadAlongWithoutRestartingAudio() {
        val book = books[0].copy(status = ReadStatus.READING, audio = Audio("i", emptyList(), 1000.0, here = true))
        val info = mutableStateOf(EditionUi(ready = true, places = Places.ASK, alongStamp = "matched"))
        val playing = talking().copy(on = false)
        val options = MainActions(onRead = { calls += "read $it" },
            onAlong = { id, start, stamp -> calls += "$id $start $stamp" },
            audio = AudioActions(onListen = { calls += "restart" }, onToggle = { calls += "play" }, onClose = { calls += "close" }))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info.value })) {
                SrTheme { MainScreen(state.value.copy(library = state.value.library.copy(books = listOf(book))),
                    SignInState(), "1", true, options, audio = AudioState(playing = playing, open = book.bookId)) }
            }
        }
        rule.onNodeWithContentDescription("Listen").assertIsSelected()
        mode("Read"); mode("Read Along")
        info.value = info.value.copy(ready = false, remote = RemoteAnalysisUi("Analyzing", 42))
        mode("Read Along"); shows("Analyzing · 42%"); back()
        rule.onNodeWithContentDescription("Play").assertExists()
        assertEquals(listOf("read 1", "1 CURRENT matched"), calls)
    }

    @Test fun analysisDownloadsTheSelectedRecordingAndShowsItsProgressInPlace() {
        val recording = mutableStateOf(Audio("ph:-33", emptyList(), 120.0))
        val allowed = mutableStateOf(true)
        rule.setContent {
            val audio = recording.value
            val job = RemoteAnalysisUi(if (allowed.value) "Get audiobook" else "Downloads unavailable",
                required = if (allowed.value) RequiredDownload.AUDIOBOOK else null)
            val info = EditionUi(audioDownload = allowed.value, remote = job, sharedPair = pair("job"))
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info })) {
                SrTheme {
                    BookScreen(books[1].copy(audio = audio), true, BookActions(),
                        download = if (audio.onItsWay) AudioDownload("dev", audio.itemId, 42, 100, true) else null,
                        audioActions = AudioActions(onGet = { calls += "get $it" }, onRemove = { calls += "cancel $it" }))
                }
            }
        }
        mode("Read Along")
        tap("Get audiobook")
        rule.runOnIdle { recording.value = recording.value.copy(onItsWay = true) }
        shows("42%"); gone("Get audiobook"); tap("Cancel download")
        rule.runOnIdle { recording.value = recording.value.copy(onItsWay = false, failed = true) }
        tap("Try again")
        rule.runOnIdle { allowed.value = false }
        gone("Try again"); gone("Get audiobook"); shows("Downloads unavailable")
        assertEquals(listOf("get ph:-33", "cancel ph:-33", "get ph:-33"), calls)
    }

    @Test fun analysisGetsMissingTextWithoutOpeningTheReader() {
        val job = RemoteAnalysisUi("Get ebook", required = RequiredDownload.EBOOK)
        val joined = books[1].copy(downloaded = false, absent = true, audio = Audio("ph:-21", emptyList(), 120.0))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(remote = job) })) {
                SrTheme { BookScreen(joined, true, BookActions(onStep = { b, step -> calls += "${b.bookId} $step" })) }
            }
        }
        mode("Read Along")
        tap("Get book")
        assertEquals(listOf("2 GET"), calls)
    }

    @Test fun sharedCollectionsDoNotPretendTheLibraryIsEmptyOrOfferEdits() {
        val shared = BookCollection(7, "Family", true, books)
        rule.setContent { SrTheme { BookCollectionsScreen(books[0], listOf(shared), CollectionActions(), {}) } }
        rule.onNodeWithText("Shared collections are read-only here.", substring = true).assertExists()
        shows("Also in Family, shared with you.")
        tap("New collection")
        shows("Create")
    }

    @Test fun retryFromActivityChecksPagehound() {
        state.value = state.value.copy(library = state.value.library.copy(line = SyncLine.PagehoundFailed))
        startWith(folder, books)
        rule.onNodeWithContentDescription("Activity").performClick()
        tap("Couldn’t sync Pagehound · tap to retry")
        assertEquals(listOf("check"), calls)
    }

    @Test fun reconnectFromFiltersRestoresTheLibraryChoices() {
        val ph = codes.noli.sniffreader.data.pagehound.PagehoundSession("https://books.invalid", "reader", "u", "i", 1, "b",
            download = true, analyze = false, manage = false, metadata = false)
        state.value = state.value.copy(session = folder, hosted = ph,
            library = state.value.library.copy(line = SyncLine.SignInAgain, binding = ph.binding))
        rule.setContent { SrTheme {
            MainScreen(state.value, SignInState(), "1", false, MainActions(onSignInAgain = { calls += "reconnect" }))
        } }
        tap("Sign in again")
        browse("Filters")
        gone("Private")
        tap("Sign in to see libraries")
        assertEquals(listOf("reconnect", "reconnect"), calls)
        rule.runOnIdle {
            state.value = state.value.copy(hosted = ph.copy(privateLibrariesV1 = true, login = "new",
                uploadOptions = codes.noli.sniffreader.data.pagehound.UploadOptions(emptyList(), enabled = true)),
                library = state.value.library.copy(line = SyncLine.UpToDate(1)))
        }
        gone("Sign in to see libraries")
        shows("All books"); shows("Shared"); shows("Private")
    }

    @Test fun sortStaysOpenUntilShowResults() {
        start(); browse("Sort books")
        tap("Date added"); shows("Sort books")
        tap("Show results"); shows("Books"); gone("Sort books")
    }

    @Test fun finishedPlayerWaitsForHostedReturnAndNeverRunsLocalUndo() {
        val id = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 5
        val joined = books[0].copy(bookId = id, audio = Audio("ph:-7", emptyList(), 120.0))
        val player = talking().copy(itemId = "ph:-7", bookId = id, ended = true)
        val pending = mutableStateOf(true)
        val show = state.value.copy(session = server, library = state.value.library.copy(books = listOf(joined)))
        rule.setContent {
            val called = if (pending.value) null else ShelfTask("Back to your page") { calls += "restore" }
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(previousPage = called) })) {
                SrTheme { MainScreen(show, SignInState(), "1", true,
                    MainActions(audio = AudioActions(onPageBack = { calls += "local" })),
                    audio = AudioState(playing = player, open = id, pageBefore = { error("Device-only note") })) }
            }
        }
        rule.waitForIdle()
        gone("Back to your page")
        rule.runOnIdle { pending.value = false }
        rule.waitForIdle()
        tap("Back to your page")
        assertEquals(listOf("restore"), calls)
    }

    @Test fun bookMoreReturnsToAnEarlierHostedPageOnce() {
        val joined = books[0].copy(audio = Audio("voice", emptyList(), 120.0))
        val info = EditionUi(previousPage = ShelfTask("Back to your page", "Section 2") { calls += "restore" })
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { info })) {
                SrTheme { BookScreen(joined, true, BookActions()) }
            }
        }
        gone("Back to your page")
        more()
        rule.onNodeWithText("Section 2").assertExists()
        rule.onNodeWithText("Back to your page").performClick()
        rule.waitForIdle()
        gone("Back to your page")
        assertEquals(listOf("restore"), calls)
    }

    @Test fun confirmationCannotCancelAReplacementOrAnotherRevision() {
        val target = sharedBook()
        rule.onNodeWithText("Read Along analysis").performClick()
        for (next in listOf(pair("two"), pair("two", 2), pair("two", 2, 2))) {
            rule.onNodeWithText("Cancel").performClick()
            rule.onNodeWithText("Cancel?").assertExists()
            rule.runOnIdle { target.value = next }
            rule.onNodeWithText("Cancel?").assertDoesNotExist()
            assertEquals(emptyList<String>(), calls)
        }
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel two"), calls)
    }

    @Test fun separatingRequiresTheSamePairAndJobAtConfirmation() {
        val target = sharedBook(editions = true)
        rule.onNodeWithText("Separate editions").performClick()
        rule.onNodeWithText("Separate on Pagehound").assertExists()
        rule.runOnIdle { target.value = pair("one", pairRevision = 3) }
        rule.onNodeWithText("Separate on Pagehound").assertDoesNotExist()
        rule.onNodeWithText("Separate editions").performClick()
        rule.runOnIdle { target.value = pair("two", pairRevision = 3) }
        rule.onNodeWithText("Separate on Pagehound").assertDoesNotExist()
        assertEquals(emptyList<String>(), calls)
        rule.onNodeWithText("Separate editions").performClick()
        rule.onNodeWithText("Separate on Pagehound").performClick()
        assertEquals(listOf("separate 3"), calls)
    }

    private fun progress(book: LibraryBook) = ProgressOptions(book.bookId, "fixture", null, book.audio?.itemId,
        if (book.hasText) ProgressEdition("e", "text", book.status, 1) else null,
        book.audio?.let { ProgressEdition("a", "recording", it.status, 1) })

    private fun progressShelf() = ShelfUi(edition = { id ->
        EditionUi(progress = state.value.library.books?.firstOrNull { it.bookId == id }?.let(::progress))
    })

    private fun start() = rule.setContent {
        CompositionLocalProvider(LocalShelfUi provides progressShelf()) {
        SrTheme { MainScreen(state.value, SignInState("https://x"), "1", true, MainActions(onRead = { calls += "read $it" }, onGetBook = { calls += "get $it" }, onRemove = { calls += "remove $it" },
            collections = CollectionActions({ n, b -> calls += "create $n $b" }, { id, n -> calls += "rename $id $n" }, { calls += "delete $it" }, { id, b, i -> calls += "set $id $b $i" }),
            details = DetailActions({ b, g, on -> calls += "genre $b $g $on" }, { a, b, _ -> calls += "rename $a to $b" }, { genre, _ -> calls += "delete $genre" }, { b, n, i -> calls += "series $b $n $i" }))) }
        }
    }
    private fun startWith(session: Session, books: List<LibraryBook>? = null) {
        state.value = state.value.copy(session = session, library = state.value.library.copy(books = books))
        rule.setContent { CompositionLocalProvider(LocalShelfUi provides progressShelf()) {
            SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(onChooseFolder = { calls += "folder" }, onSave = { calls += "lookups ${it.openLibrary}" }, onStopFolder = { calls += "stop" }, onSync = { calls += "check" }, onPrivacy = { calls += "privacy"; calls.count { it == "privacy" } == 1 })) }
        } }
        rule.waitForIdle()
    }
    private val folder = Session.SignedIn(Account("folder", "", "", "d", codes.noli.sniffreader.data.account.Tree("t", "My books", 1)), false)

    // ---- the first start ----

    private val heard = mutableStateOf(AudioState())
    private val signIn = mutableStateOf(SignInState())
    private val server = Session.SignedIn(Account("https://x", "reader", "p", "d"), false)
    private fun first() {
        state.value = state.value.copy(session = Session.SignedOut, library = state.value.library.copy(books = null))
        rule.setContent { SrTheme {
            MainScreen(state.value, signIn.value, "1", true, MainActions(
                onSignInAgain = { signIn.value = SignInState(open = true) },
                onCancelSignIn = { signIn.value = SignInState() },
                onPick = { text, audio -> calls += "folder $text $audio" },
                onConnect = { a, u, p -> calls += "pagehound $a $u $p" },
                audio = AudioActions(onListen = { calls += "listen $it" }, onChooseFolder = { calls += "audio folder" },
                    onStopFolder = { calls += "forget audio" }, onClose = { calls += "close" }, onToggle = { calls += "toggle" })
            ), audio = heard.value)
        } }
        rule.waitForIdle()
    }
    private fun connected() {
        state.value = state.value.copy(session = server, library = state.value.library.copy(books = books))
        signIn.value = SignInState()
        rule.waitForIdle()
    }
    private fun fill(what: String, text: String) { rule.onNodeWithContentDescription(what).performTextReplacement(text); rule.waitForIdle() }
    private fun arrow() { rule.onNodeWithContentDescription("Back").performClick(); rule.waitForIdle() }
    private fun gone(text: String) = rule.onNodeWithText(text).assertDoesNotExist()

    @Test fun pagehoundSignInSuppliesBothFormats() {
        first()
        tap("Sign in to Pagehound")
        fill("Server address", "https://books.example.com")
        fill("Username", "reader")
        fill("Password", "pw")
        tap("Sign in")
        assertEquals(listOf("pagehound https://books.example.com reader pw"), calls)
        connected()
        shows("Recently added")
        gone("Sign in to Pagehound")
    }

    @Test fun folderCanIncludeEitherOrBothFormats() {
        first()
        tap("Open a folder")
        tap("Ebooks only")
        tap("Audiobooks only")
        tap("Ebooks and audiobooks")
        assertEquals(listOf("folder true false", "folder false true", "folder true true"), calls)
        arrow()
        shows("Sign in to Pagehound")
        tap("Open a folder")
        back()
        shows("Sign in to Pagehound")
    }

    @Test fun setupRetainsAddressButNeverRestoresThePassword() {
        val saved = StateRestorationTester(rule)
        saved.setContent { SrTheme { SignInScreen(SignInState(), { _, _, _ -> calls += "login" }) } }
        fill("Server address", "books.example.com")
        fill("Username", "reader")
        fill("Password", "pw")
        saved.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        shows("books.example.com")
        shows("reader")
        rule.onNodeWithText("Sign in").assertIsNotEnabled()
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun signInCancelReturnsToTheSameShelf() {
        first()
        tap("Sign in to Pagehound")
        arrow()
        shows("Open a folder")
        connected()
        tap("Library")
        signIn.value = SignInState(again = true)
        rule.waitForIdle()
        shows("Sign in to Pagehound")
        back()
        shows("Books")
    }

    private fun more() { rule.onNodeWithContentDescription("More").performClick(); rule.waitForIdle() }
    private fun filters() { rule.onNodeWithContentDescription("Filters").performClick(); rule.waitForIdle() }
    private fun browse(tab: String) {
        rule.onNode(hasText("Library") and isSelectable()).performClick()
        if (tab == "Filters" || tab == "Sort books") filters()
        if (tab != "Filters") tap(tab)
    }

    private fun talking(question: codes.noli.sniffreader.domain.ServerListening? = null) = codes.noli.sniffreader.listen.Playing("i", books[0].bookId, books[0].title, listOf("A"), listOf("N"), null, emptyList(), 1000.0, 100.0, question = question)
    private fun openPlayerStrip() {
        // The Home book can now be the unfinished recording too. Tap the strip itself.
        rule.onNode(hasText("15 min left") and hasClickAction()).performClick()
        rule.waitForIdle()
    }
    private fun withAudio() = state.value.library.books!!.map { if (it.bookId == books[0].bookId) it.copy(audio = codes.noli.sniffreader.domain.Audio("i", listOf("N"), 1000.0, 1, 100.0, ReadStatus.READING, reachable = true)) else it }

    @Test fun `an audiobook without an ebook shows only its own download and keeps progress across a retry`() {
        val recording = Audio("i", listOf("N"), 1000.0, 500_000_000, onItsWay = true)
        val book = books.last().copy(bookId = -2L, hasText = false, downloaded = false, audio = recording)
        fun show(a: Audio, online: Boolean = true) {
            state.value = state.value.copy(online = online, library = state.value.library.copy(books = listOf(book.copy(audio = a))))
        }
        show(recording)
        var saved = AudioDownload(server.account.key, "i", 125_000_000, recording.size, active = false)
        val active = saved.copy(active = true, saved = 200_000_000)
        val work = MutableStateFlow<AudioDownload?>(active.copy(accountKey = "another"))
        val audio = AudioState(downloading = work, savedAudio = { _, _ -> saved })
        val actions = AudioActions(onGet = { calls += "retry $it" }, onListen = { calls += "play" })
        rule.setContent { SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(audio = actions), audio = audio) } }
        rule.onNodeWithText("Downloading 40%", substring = true).assertDoesNotExist()
        work.value = active
        rule.onNodeWithText("Downloading 40%", substring = true).performClick(); shows("40%"); shows("200 MB of 500 MB")
        show(recording, online = false)
        work.value = null
        shows("Waiting for Wi-Fi"); shows("25%"); shows("125 MB of 500 MB")
        show(recording)
        work.value = active.copy(itemId = "other")
        shows("Download queued"); shows("25%"); gone("40%")
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        saved = saved.copy(saved = 150_000_000)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        shows("30%"); shows("150 MB of 500 MB")
        show(recording.copy(onItsWay = false, failed = true))
        shows("Download failed"); shows("30%"); tap("Try again")
        show(recording)
        work.value = active.copy(saved = recording.size - 1)
        shows("99%"); gone("100%")
        show(recording.copy(onItsWay = false, here = true))
        shows("On this device"); gone("99%"); gone("Cancel download")
        back(); gone("Download 99%")
        assertEquals(listOf("retry i"), calls)
    }

    @Test fun `an unread ebook leads to Analyze as soon as both downloads are present`() {
        val pair = books.last().copy(audio = codes.noli.sniffreader.domain.Audio("recording", listOf("N"), 1000.0))
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(pair)))
        val audio = AudioState(analysis = { key, id, _ -> MutableStateFlow(Analysis(AnalysisTarget(key, id, "recording", 0), AnalysisStage.AVAILABLE, 0)) })
        val actions = AudioActions(onAnalysis = { target, action -> calls += "$action ${target.bookId}" })
        rule.setContent { SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(audio = actions), audio = audio) } }
        tap("Emma"); more(); tap("Audiobook"); gone("Analyze")
        shows("Download the audiobook to analyze this pair.")
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(pair.copy(audio = pair.audio!!.copy(here = true)))))
        rule.waitForIdle()
        tap("Analyze")
        assertEquals(listOf("START ${pair.bookId}"), calls)
    }

    @Test fun `analysis notification waits for the library and opens just that pair without playing`() {
        val pair = withAudio().first().let { it.copy(audio = it.audio!!.copy(here = true)) }
        val t = AnalysisTarget(server.account.key, pair.bookId, "i", 0)
        val job = MutableStateFlow(Analysis(t, AnalysisStage.RUNNING, 47))
        heard.value = AudioState(openAnalysis = "i", onAnalysisOpened = { heard.value = heard.value.copy(openAnalysis = null) },
            analysis = { _, _, _ -> job })
        state.value = state.value.copy(library = state.value.library.copy(books = null))
        val actions = AudioActions(onAnalysis = { target, action -> calls += "$action ${target.itemId}" }, onListen = { calls += "play" })
        rule.setContent { SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(audio = actions), audio = heard.value) } }
        rule.waitForIdle()
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(pair)))
        rule.waitForIdle()
        shows("47%"); tap("Pause")
        job.value = Analysis(t.copy(revision = 1), AnalysisStage.PAUSED, 47)
        rule.waitForIdle()
        tap("Cancel"); back(); shows("Resume"); tap("Resume")
        assertEquals(listOf("PAUSE i", "RESUME i"), calls)
        back(); shows("Home")
    }

    @Test fun `with a question about her phone the strip leads to it`() {
        first(); connected(); state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        heard.value = heard.value.copy(playing = talking(codes.noli.sniffreader.domain.ServerListening(500.0, false))); rule.waitForIdle()
        rule.onNodeWithContentDescription("Play").performClick(); rule.waitForIdle(); shows("Go there"); shows("Stay here")
    }

    @Test fun anotherBooksStripOnlyAppearsWhileItIsPlaying() {
        first(); connected()
        state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        heard.value = AudioState(playing = talking())
        rule.waitForIdle()
        tap("Library"); tap("Emma")
        rule.onNodeWithContentDescription("Play").assertDoesNotExist()
        heard.value = AudioState(playing = talking().copy(on = true))
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed().assertHasClickAction()
        shows("Dead Reckoning")
        heard.value = AudioState(playing = talking())
        rule.onNodeWithContentDescription("Play").assertDoesNotExist()
        gone("Dead Reckoning")
    }

    @Test fun libraryExitsPlayerWithoutChangingAudioAndBackKeepsPausedStrip() {
        first(); connected()
        state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        heard.value = AudioState(playing = talking().copy(on = true))
        rule.waitForIdle()
        openPlayerStrip()
        tap("Library")
        rule.onNode(hasText("Library") and isSelectable()).assertIsSelected()
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed()
        rule.onNodeWithContentDescription("Close player").assertDoesNotExist()
        openPlayerStrip()
        heard.value = AudioState(playing = talking())
        rule.waitForIdle()
        back()
        rule.onNodeWithContentDescription("Play").assertIsDisplayed()
        openPlayerStrip()
        tap("Library")
        rule.onNodeWithContentDescription("Play").assertIsDisplayed()
        assertEquals(emptyList<String>(), calls)
        rule.onNodeWithContentDescription("Close player").performClick()
        assertEquals(listOf("close"), calls)
    }

    @Test fun libraryReturnDismissesTheActivitySheet() {
        first(); connected()
        rule.onNodeWithContentDescription("Activity").performClick()
        shows("Sync now")
        heard.value = AudioState(openLibrary = true, onLibraryOpened = {
            heard.value = heard.value.copy(openLibrary = false)
        })
        rule.waitForIdle()
        gone("Sync now")
        rule.onNode(hasText("Library") and isSelectable()).assertIsSelected()
    }

    @Test fun returningFromReaderGoesStraightToBooksEvenOverANestedSeries() {
        first(); connected()
        state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        browse("Series"); tap("The Letters"); tap("Slack Water")
        val player = talking()
        heard.value = AudioState(playing = player, openLibrary = true, onLibraryOpened = {
            calls += "library"
            heard.value = heard.value.copy(openLibrary = false)
        })
        rule.waitForIdle()
        rule.onNode(hasText("Library") and isSelectable()).assertIsSelected()
        rule.onNodeWithContentDescription("Play").assertIsDisplayed()
        tap("Emma")
        back()
        rule.onNode(hasText("Library") and isSelectable()).assertIsSelected()
        assertEquals(listOf("library"), calls)
    }

    @Test fun acknowledgedReaderFinishRetiresOnlyTheMatchingPlayerPage() {
        first(); connected(); state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        heard.value = heard.value.copy(playing = talking())
        rule.waitForIdle()
        openPlayerStrip()
        rule.onNodeWithContentDescription("Sleep timer").assertExists()
        val handled = mutableListOf<Long>()
        fun returned(id: Long) {
            heard.value = heard.value.copy(playing = null, finishedPlayer = id, onFinishHandled = {
                handled += id
                heard.value = heard.value.copy(finishedPlayer = null)
            })
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(2_000)
            rule.waitForIdle()
        }
        returned(books[1].bookId)
        rule.onNodeWithContentDescription("Listen").assertHasClickAction()
        rule.onNodeWithContentDescription("Bookmarks").assertExists()
        returned(books[0].bookId)
        // Home can offer Listen for this same pair. Only the full player's ribbon retires.
        rule.onNodeWithContentDescription("Bookmarks").assertDoesNotExist()
        rule.onNodeWithContentDescription("Settings").assertExists()
        shows("Library")
        assertEquals(listOf(books[1].bookId, books[0].bookId), handled)
    }

    @Test fun `the player's page after Android ended the app`() {
        first(); connected(); state.value = state.value.copy(library = state.value.library.copy(books = withAudio()))
        heard.value = heard.value.copy(playing = talking()); rule.waitForIdle(); rule.onNodeWithContentDescription("Play").assertExists(); rule.onNodeWithText("Contents").assertDoesNotExist()
        openPlayerStrip(); rule.onNodeWithContentDescription("Sleep timer").assertExists()
        fun headphones() = rule.onNodeWithContentDescription("Listen")
        headphones().assertIsSelected().assertHasNoClickAction()
        heard.value = heard.value.copy(playing = null)
        rule.waitForIdle()
        headphones().assertHasNoClickAction()
        rule.mainClock.advanceTimeBy(2_000)
        rule.waitForIdle()
        gone("Listen")
        headphones().assertHasClickAction().performClick()
        rule.waitForIdle()
        assertEquals("listen ${books[0].bookId}", calls.last())
        headphones().assertHasNoClickAction()
        heard.value = heard.value.copy(playing = talking().copy(on = true))
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(2_000)
        headphones().assertHasNoClickAction()
    }

    @Test fun unpairedRecordingKeepsItsRecoveryButton() {
        val only = withAudio().first().copy(hasText = false)
        rule.setContent {
            SrTheme { ListenScreen(only, only.audio!!, null, Settings().listening,
                AudioActions(onListen = { calls += "listen $it" }), {}) }
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(2_000)
        rule.onNodeWithContentDescription("Listen").assertDoesNotExist()
        tap("Listen")
        assertEquals(listOf("listen ${only.bookId}"), calls)
    }

    @Test fun ebookStatusOnHome() = ebookStatus("home")
    @Test fun ebookStatusOnBook() = ebookStatus("book")
    @Test fun ebookStatusOnPlayer() = ebookStatus("player")

    private fun ebookStatus(screen: String) {
        val joined = withAudio().first().copy(status = ReadStatus.READING, downloaded = false)
        val book = mutableStateOf(joined)
        val online = mutableStateOf(true)
        val permitted = mutableStateOf(true)
        rule.setContent {
            val b = book.value
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(ebookDownload = permitted.value) })) {
                SrTheme {
                    when (screen) {
                        "home" -> LeadBook(b, online.value, {}, {}, {})
                        "book" -> BookScreen(b, online.value, BookActions())
                        "player" -> ListenScreen(b, b.audio!!, talking(), Settings().listening, AudioActions(), {}, online = online.value)
                    }
                }
            }
        }
        fun assertLine(line: String, actionable: Boolean) {
            val read = rule.onNodeWithContentDescription("Read")
            read.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, line))
            if (actionable) read.assertIsEnabled() else read.assertIsNotEnabled()
            rule.onNodeWithText(line).assertIsDisplayed().assertHasNoClickAction()
            gone("Read")
        }
        assertLine("Downloading ebook", false)
        online.value = false
        assertLine("Ebook download waiting for Wi-Fi", false)
        online.value = true
        book.value = joined.copy(failed = true)
        assertLine("Ebook download failed", true)
        book.value = joined.copy(absent = true)
        assertLine("Ebook not downloaded", true)
        permitted.value = false
        assertLine("Ebook unavailable", false)
        book.value = joined.copy(downloaded = true)
        gone("Ebook unavailable")
        rule.onNodeWithContentDescription("Read").assertIsEnabled()
    }

    @Test fun `a folder's book, and its settings`() {
        startWith(folder, books); tap("Library"); tap("Emma"); more(); shows("Mark finished"); gone("Remove downloads"); back(); back()
        rule.onNodeWithContentDescription("Settings").performClick(); rule.waitForIdle(); shows("My books"); rule.onNodeWithText("Automatic downloads").assertDoesNotExist(); rule.onNodeWithText("Sign out").assertDoesNotExist()
        tap("Change folder"); tap("Stop using folder"); assertEquals(listOf("folder"), calls); shows("Cancel"); tap("Stop using folder"); assertEquals(listOf("folder", "stop"), calls)
    }

    @Test fun `the privacy policy opens, and without a browser its address shows`() {
        startWith(folder, books); rule.onNodeWithContentDescription("Settings").performClick(); rule.waitForIdle(); tap("Device"); tap("Privacy"); assertEquals(listOf("privacy"), calls); rule.onNodeWithText("github.com/Pagehound/SniffReader/blob/main/PRIVACY.md").assertDoesNotExist()
        tap("Privacy"); shows("github.com/Pagehound/SniffReader/blob/main/PRIVACY.md")
    }

    @Test fun `the folder is gone, with and without books`() {
        startWith(folder, books); state.value = state.value.copy(library = state.value.library.copy(line = SyncLine.ChooseFolder)); rule.waitForIdle(); tap("Choose your folder again")
        state.value = state.value.copy(library = state.value.library.copy(books = emptyList())); rule.waitForIdle(); tap("Choose folder"); assertEquals(listOf("folder", "folder"), calls)
    }

    @Test fun homeStaysOnHomeWhenTheFirstSeriesArrives() {
        val singles = listOf(books[2], book(4, "Persuasion", series = false, status = ReadStatus.READING))
        startWith(folder, singles)
        shows("Recently added")
        rule.onAllNodesWithText("Persuasion").assertCountEquals(1)
        state.value = state.value.copy(library = state.value.library.copy(books = books))
        rule.waitForIdle()
        shows("Recently added")
        browse("Series")
        shows("The Letters")
    }

    private fun tap(text: String) { rule.onNodeWithText(text).performClick(); rule.waitForIdle() }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
    private fun shows(text: String) = rule.onNodeWithText(text).assertExists()

    @Test fun `series, book, its series again, and back up`() {
        start(); browse("Series"); tap("The Letters"); shows("Mary Shaw \u00b7 2 books, 1 finished")
        tap("Dead Reckoning"); more(); shows("Mark unfinished"); gone("Mark unread"); gone("Mark finished")
        tap("Book 1 \u00b7 The Letters"); shows("Mary Shaw \u00b7 2 books, 1 finished") // The same page, not a second one on top.
        back(); shows("Series")
    }

    @Test fun `back from a book goes to the tab and list she came from`() {
        start(); browse("Filters"); tap("Progress"); tap("Not started"); tap("Show results"); tap("Emma"); shows("Read")
        rule.onNodeWithContentDescription("Back").performClick(); rule.waitForIdle()
        rule.onNodeWithText("Dead Reckoning").assertDoesNotExist(); shows("Emma")
    }

    @Test fun clearChangesOnlyFormatAndProgressAndStaysInsideTheSeries() {
        start(); browse("Series"); tap("The Letters")
        filters(); tap("Progress"); tap("In progress"); tap("Back to filters")
        tap("Format"); tap("Both formats"); tap("Show results")
        shows("No matches"); shows("The Letters")
        filters(); tap("Clear filters")
        shows("All formats"); shows("Any progress")
        tap("Show results")
        shows("The Letters"); shows("Dead Reckoning"); shows("Slack Water")
        back(); shows("Series")
    }

    @Test fun clearFiltersPreservesSearchAndClearingSearchStaysIndependent() {
        start(); tap("Library"); mode("Search")
        fill("Search", "Emma")
        filters(); tap("Progress"); tap("Finished"); tap("Show results")
        shows("Nothing found for “Emma”.")
        filters(); tap("Clear filters"); tap("Show results")
        rule.onAllNodesWithText("Emma").assertCountEquals(2)
        mode("Clear")
        gone("Emma")
    }

    @Test fun `the big button follows the book`() {
        start(); tap("Library"); tap("Emma"); tap("Read"); more(); tap("Remove downloads")
        state.value = state.value.copy(library = state.value.library.copy(books = books.map { if (it.bookId == 3L) it.copy(downloaded = false, absent = true) else it }))
        rule.waitForIdle(); rule.onNodeWithText("Remove from device").assertDoesNotExist(); tap("Get book")
        assertEquals(listOf("read 3", "remove 3", "get 3"), calls)
    }

    @Test fun `a book that's gone from the server closes its page`() {
        start(); tap("Library"); tap("Emma")
        state.value = state.value.copy(library = state.value.library.copy(books = books.dropLast(1)))
        rule.waitForIdle(); shows("Books")
    }

    @Test fun `author and genre pages, and from a book to its author`() {
        state.value = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(books.map { it.copy(tags = listOf("Romance")) })))
        start(); browse("Genres"); tap("Romance"); shows("3 books"); tap("Emma"); more(); tap("Mary Shaw"); shows("3 books, 1 finished")
        tap("The Letters"); shows("Mary Shaw \u00b7 2 books, 1 finished"); back(); shows("3 books, 1 finished"); back(); shows("Editions"); back(); back(); shows("Genres")
    }

    private fun type(text: String) { rule.onNodeWithContentDescription("Name").performTextReplacement(text); rule.waitForIdle() }

    @Test fun `collections, from a book and from Home`() {
        start(); tap("Collections"); shows("New collection")
        tap("Library"); tap("Emma"); more(); tap("Collections"); tap("New collection"); type(" "); rule.onNodeWithText("Create").assertIsNotEnabled(); type("Beach"); tap("Create")
        state.value = state.value.copy(library = state.value.library.copy(collections = listOf(BookCollection(4, "Beach", false, listOf(books[2])), BookCollection(5, "Work", false, emptyList()), BookCollection(6, "Family", true, books)))); rule.waitForIdle()
        rule.onNodeWithText("Family").assertDoesNotExist(); tap("Beach"); tap("Work"); back(); shows("Editions"); back()
        tap("Collections"); tap("Beach"); shows("1 book"); tap("Rename"); type("WORK"); rule.onNodeWithText("Save").assertIsNotEnabled(); type("Sun"); tap("Save")
        tap("Delete"); tap("Keep it"); tap("Delete"); tap("Delete collection"); shows("Home")
        tap("Family"); shows("Shared with you"); rule.onNodeWithText("Rename").assertDoesNotExist(); tap("Emma"); shows("Editions"); back(); shows("Shared with you")
        assertEquals(listOf("create Beach 3", "set 4 3 false", "set 5 3 true", "rename 4 Sun", "delete 4"), calls)
    }

    @Test fun `a book's genres, series and number`() {
        start(); tap("Library"); tap("Slack Water"); more(); tap("Details"); tap("Horror"); tap("New genre"); type("Cozy"); tap("Add"); shows("Genres")
        tap("Number"); rule.onNodeWithContentDescription("Number").performTextReplacement("two"); rule.waitForIdle(); rule.onNodeWithText("Save").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Number").performTextReplacement("1"); rule.waitForIdle(); shows("Dead Reckoning is number 1 too."); rule.onNodeWithContentDescription("Number").performTextReplacement("2,5"); rule.waitForIdle(); tap("Save")
        tap("Series"); tap("Not in a series"); tap("Series"); tap("New series"); type("the letters"); rule.onNodeWithText("Create").assertIsNotEnabled(); back(); shows("Not in a series"); back(); shows("Genres"); tap("Series"); tap("New series"); type("Winter"); tap("Create"); shows("Genres"); back(); shows("Editions")
        assertEquals(listOf("genre 2 Horror true", "genre 2 Cozy true", "series 2 The Letters 2.5", "series 2 null null", "series 2 Winter null"), calls)
    }

    @Test fun `a genre's page can rename, join and delete it`() {
        state.value = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(books.map { it.copy(tags = listOf("Romance") + if (it.bookId == 3L) listOf("Fantasy") else emptyList()) })))
        start(); browse("Genres"); tap("Romance"); tap("Rename"); back(); shows("3 books"); tap("Rename"); type("fantasy"); shows("You already have \u201cFantasy\u201d. The two become one."); tap("Save"); tap("Delete"); tap("Delete genre")
        assertEquals(listOf("rename Romance to Fantasy", "delete Romance"), calls); shows("Genres")
    }

    @Test fun `back to the same page of a list, and a closed page starts afresh`() {
        val many = (10L..60L).map { book(it, "Book $it", series = false).copy(tags = listOf("Romance")) }
        state.value = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(many)))
        fun next() { rule.onNodeWithContentDescription("Next page").performClick(); rule.waitForIdle() }
        fun onPage(n: Int) = rule.onNode(androidx.compose.ui.test.hasText("$n / ", substring = true)).assertExists()
        fun openOne() { rule.onAllNodesWithText("Book ", substring = true)[0].performClick(); rule.waitForIdle(); shows("Editions") }
        start(); tap("Library"); next(); next(); onPage(3); openOne(); back(); onPage(3)
        browse("Genres"); tap("Romance"); next(); onPage(2); openOne(); back(); onPage(2); back(); tap("Romance"); onPage(1)
    }

    @Test fun `where the books are, and back closes that list`() {
        state.value = state.value.copy(library = state.value.library.copy(books = books.map { if (it.bookId == 3L) it.copy(downloaded = false, absent = true) else it }))
        start()
        browse("Filters"); tap("Source")
        shows("Not on this device")
        back()
        gone("Not on this device")
        tap("Source")
        tap("Not on this device")
        tap("Show results")
        shows("Emma")
        gone("Slack Water")
        browse("Filters")
        tap("Progress"); tap("Finished")
        tap("Show results")
        shows("No matches")
        state.value = state.value.copy(library = state.value.library.copy(books = books))
        rule.waitForIdle()
        shows("Dead Reckoning")
    }

    @Test fun `after Rename, New collection and a step in Details it's still the same page of the list`() {
        val many = (10L..60L).map { book(it, "Book $it", series = false).copy(ownGenres = listOf("Romance") + if (it == 10L) (1..30).map { n -> "Mine $n" } else emptyList()) }
        state.value = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(many), collections = (1L..30L).map { BookCollection(it, "List $it", false, emptyList()) }))
        fun next() { rule.onNodeWithContentDescription("Next page").performClick(); rule.waitForIdle() }
        fun onPage(n: Int) = rule.onNode(androidx.compose.ui.test.hasText("$n / ", substring = true)).assertExists()
        start(); browse("Genres"); tap("Romance"); next(); tap("Rename"); back(); onPage(2); rule.onAllNodesWithText("Book ", substring = true)[0].performClick(); rule.waitForIdle()
        more(); tap("Collections"); next(); tap("New collection"); back(); onPage(2); back(); more(); tap("Details"); next(); tap("New genre"); back(); onPage(2)
        back(); back(); onPage(2); tap("Rename"); type("Love"); tap("Save")
        state.value = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(many.map { b -> b.copy(ownGenres = listOf("Love") + b.ownGenres!!.drop(1)) }))); rule.waitForIdle(); shows("Love"); onPage(2)
    }

    @Test fun `a renamed genre's page is the page of the new name`() {
        fun lib(vararg own: String) = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(books.map { it.copy(ownGenres = own.toList()) })))
        state.value = lib("Romance"); start(); browse("Genres"); tap("Romance"); tap("Rename"); type("Love"); tap("Save"); state.value = lib("Love"); rule.waitForIdle(); tap("Emma")
        state.value = lib("Love", "Romance"); rule.waitForIdle(); back(); shows("Love"); rule.onNodeWithText("Romance").assertDoesNotExist(); back(); tap("Romance"); state.value = lib("Love"); rule.waitForIdle(); shows("Genres")
    }

    @Test fun `the open page of a series stays when the server learns of it`() {
        fun lib(id: Long) = state.value.copy(library = state.value.library.copy(books = books.map { if (it.bookId == 3L) it.copy(seriesId = id, seriesName = "Winter", seriesIndex = 1.0) else it }))
        state.value = lib(-5); start(); browse("Series"); tap("Winter"); shows("Mary Shaw \u00b7 1 book"); state.value = lib(12); rule.waitForIdle(); shows("Mary Shaw \u00b7 1 book")
    }

    @Test fun `the page of a genre stays open when she renames it`() {
        fun lib(tag: String) = state.value.copy(library = state.value.library.copy(books = codes.noli.sniffreader.domain.Genres.fill(books.map { it.copy(ownGenres = listOf(tag)) })))
        state.value = lib("Romance"); start(); browse("Genres"); tap("Romance"); tap("Rename"); type(" Love  stories "); tap("Save"); state.value = lib("Love stories"); rule.waitForIdle(); shows("Rename"); shows("Love stories"); back(); shows("Genres")
    }

    @Test fun `back closes the list of orders, not the app`() {
        start(); browse("Sort books"); shows("Date added"); back(); rule.onNodeWithText("Date added").assertDoesNotExist(); shows("Filters"); back(); shows("Books")
    }

    @Test fun switchViewsDirectlyWhileAnalysisStaysInActivity() {
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(tasks = listOf(ShelfTask("Matching narration")))) {
                SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions()) }
            }
        }
        tap("Library")
        gone("Matching narration")
        tap("Authors"); shows("Mary Shaw")
        tap("Series"); shows("The Letters")
        tap("Books"); shows("Slack Water")
        gone("Matching narration")
        rule.onNodeWithContentDescription("Activity").performClick()
        shows("Matching narration")
    }

    @Test fun unreadFilterKeepsNumberWarningsForFinishedBooks() {
        start(); browse("Filters"); tap("Progress"); tap("Not started"); tap("Show results")
        tap("Series"); tap("The Letters"); gone("Dead Reckoning")
        tap("Slack Water"); more(); tap("Details"); tap("Number")
        rule.onNodeWithContentDescription("Number").performTextReplacement("1"); rule.waitForIdle()
        shows("Dead Reckoning is number 1 too.")
    }

    @Test fun settingsTabsReturnFromConfirmationsAndSaveOnlyTheChosenOption() {
        val initial = Settings()
        val saved = mutableStateOf(initial)
        val restore = StateRestorationTester(rule)
        restore.setContent {
            SrTheme { SettingsScreen(SettingsInfo("https://books.example.com", "reader", "1", "Synced", true,
                unsent = true, audioFolder = codes.noli.sniffreader.data.AudioFolderInfo("Recordings", checked = 1)),
                saved.value, { saved.value = it }, {}, { calls += "sign out" }, {},
                audioActions = AudioActions(onStopFolder = { calls += "stop audio" })) }
        }
        tap("Sign out"); shows("Some changes haven’t reached Pagehound yet. Sync before signing out to keep them.")
        tap("Cancel")
        tap("Stop using audio folder"); tap("Keep folder")
        tap("Listening"); tap("15 s")
        assertEquals(initial.copy(listening = initial.listening.copy(skip = 15)), saved.value)
        tap("Read Along"); tap("Gentle")
        assertEquals(initial.copy(listening = initial.listening.copy(skip = 15, analyzeOnBattery = true)), saved.value)
        restore.emulateSavedInstanceStateRestore()
        shows("Mark the paragraph")
        tap("Reading"); shows("Next page button")
        tap("Device"); shows("Export logs")
        tap("Library"); shows("Sign out")
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun previousAudioOnlyEditionKeepsItsOwnDetailsAndIsNeverPresentedAsAnEbook() {
        val current = books[1].copy(audio = Audio("ph:-7", emptyList(), 7200.0))
        val previous = current.copy(bookId = -4, hasText = false, downloaded = false,
            audio = Audio("retired", emptyList(), 7200.0), status = ReadStatus.FINISHED)
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { id ->
                EditionUi(audioSource = if (id == previous.bookId) "Previous library" else "Pagehound")
            })) {
                SrTheme { BookScreen(current, true, BookActions(onBook = { calls += "details ${it.bookId}" }),
                    copies = listOf(previous)) }
            }
        }
        shows("Ebook and audiobook")
        tap("Editions")
        tap("Audiobook · Previous library")
        assertEquals(listOf("details -4"), calls)
    }

    @Test fun aFinishOnAnotherCopyExplainsTheShelfWithoutMarkingTheCurrentEdition() {
        val current = books[1].copy(bookId = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 1,
            audio = Audio("ph:-7", emptyList(), 7200.0))
        val old = books[1].copy(status = ReadStatus.FINISHED)
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(progress = progress(current)) })) {
                SrTheme { BookScreen(current, true, BookActions(onProgress = {
                    calls += "${it.action} ${it.scope} ${it.shown.book}"; true
                }), copies = listOf(old)) }
            }
        }
        shows("Ebook and audiobook · Finished in another copy")
        more()
        gone("Mark unread")
        assertEquals(emptyList<String>(), calls)
        tap("Mark ebook finished")
        assertEquals(listOf("FINISH EBOOK ${current.bookId}"), calls)
    }

    @Test fun pairedResetShowsTheSavedPageAfterPausingAndCanWaitPastTheNextCheckpoint() {
        val current = books[0].copy(audio = Audio("ph:-7", emptyList(), 7200.0, status = ReadStatus.READING))
        val options = mutableStateOf(progress(current))
        val saved = options.value.let {
            it.copy(page = it.page!!.copy(localRevision = 2), audio = it.audio!!.copy(localRevision = 3))
        }
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(progress = options.value) })) {
                SrTheme { BookScreen(current, true, BookActions(onPrepareReset = { choice ->
                    calls += "pause ${choice.shown.recording}"
                    choice.copy(shown = saved)
                }, onProgress = { choice ->
                    calls += "${choice.scope} ${choice.shown.page!!.localRevision} ${choice.shown.audio!!.localRevision}"
                    true
                })) }
            }
        }
        more(); tap("Manage editions"); tap("Reset ebook progress")
        shows("Your saved page will be cleared. Bookmarks stay.")
        assertEquals(listOf("pause ph:-7"), calls)
        gone("Couldn’t reset progress. Check the current editions and try again.")
        rule.onNodeWithText("Reset progress").assertIsNotEnabled()
        rule.runOnIdle { options.value = saved }
        rule.onNodeWithText("Reset progress").assertIsEnabled()
        rule.mainClock.advanceTimeBy(11_000)
        tap("Reset progress")
        assertEquals(listOf("pause ph:-7", "EBOOK 2 3"), calls)
    }

    @Test fun pairedResetNamesBothEditionsAndCannotChangeScopeAfterConfirmation() {
        val current = books[0].copy(audio = Audio("ph:-7", emptyList(), 7200.0, status = ReadStatus.READING))
        val options = mutableStateOf(progress(current))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { EditionUi(progress = options.value) })) {
                SrTheme { BookScreen(current, true, BookActions(onProgress = {
                    calls += "${it.action} ${it.scope}"; true
                })) }
            }
        }
        more()
        gone("Mark unread"); gone("Reset both editions")
        shows("Mark ebook unfinished"); shows("Mark audiobook finished")
        gone("Mark both editions finished"); gone("Mark both editions unfinished")
        tap("Manage editions"); tap("Reset audiobook progress")
        shows("Listening will start from the beginning. Bookmarks stay.")
        tap("Cancel"); tap("Reset ebook progress")
        shows("Your saved page will be cleared. Bookmarks stay.")
        back(); tap("Reset both editions")
        shows("Your saved page and listening position will be cleared. Bookmarks stay.")
        rule.runOnIdle { options.value = options.value.copy(audio = options.value.audio!!.copy(generation = "other")) }
        gone("Reset both editions")
        assertEquals(emptyList<String>(), calls)
        tap("Cancel"); tap("Reset both editions"); tap("Reset both editions")
        assertEquals(listOf("RESET BOTH"), calls)
    }

    @Test fun folderFilterKeepsItsOwnSeriesAndGenreActions() {
        val local = books[1].copy(genres = listOf("Coastal"))
        val remote = local.copy(bookId = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 1,
            audio = Audio("ph:-7", emptyList(), 7200.0), genres = listOf("Fantasy"))
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(local, remote),
            copies = codes.noli.sniffreader.data.ShelfCopies(mapOf(local.bookId to remote.bookId))))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { id ->
                EditionUi(ebookSource = if (id == local.bookId) "Folder" else "Pagehound")
            })) {
                SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(
                    onRead = { calls += "read $it" }, details = DetailActions(onDeleteGenre = { name, ids ->
                        calls += "delete $name $ids"
                    }))) }
            }
        }
        browse("Filters"); tap("Source"); tap("Folder"); tap("Show results")
        tap("Series"); tap("The Letters"); tap("Read"); back()
        tap("Genres"); tap("Coastal"); shows("Slack Water")
        tap("Delete"); tap("Delete genre")
        assertEquals(listOf("read 2", "delete Coastal [2]"), calls)
    }

    @Test fun localReadingKeepsTheHostedListenAction() = continueAcrossCopies(null)
    @Test fun oldRecordingDoesNotReplaceHostedListening() =
        continueAcrossCopies(Audio("retired", emptyList(), 7200.0, here = true))

    @Test fun moreRecentListeningLeadsHomeWithoutChangingTheReadingDestination() = continueAcrossCopies(null, true)

    private fun continueAcrossCopies(oldAudio: Audio?, listenedLast: Boolean = false) {
        val local = books[1].copy(status = ReadStatus.READING, locator = "page", progress = .28, pageProgress = .28,
            audio = oldAudio, lastOpenedAt = if (listenedLast) 10L else 30L)
        val other = books[2].copy(status = ReadStatus.READING, progress = .15, lastOpenedAt = 20L)
        val listenedAt = if (listenedLast) 30L else 10L
        val remote = books[1].copy(bookId = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 1,
            downloaded = false, absent = true, status = ReadStatus.READING, lastOpenedAt = listenedAt,
            audio = Audio("ph:-7", emptyList(), 7200.0, at = 720.0, status = ReadStatus.READING,
                reachable = true, latest = true, lastListenedAt = listenedAt))
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(local, remote, other),
            copies = codes.noli.sniffreader.data.ShelfCopies(mapOf(local.bookId to remote.bookId))))
        rule.setContent {
            SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(
                onRead = { calls += "read $it" }, audio = AudioActions(onListen = { calls += "listen $it" }))) }
        }
        shows(if (listenedLast) "10%" else "28%"); mode("Read"); mode("Listen"); back()
        browse("Series"); tap("The Letters"); tap("Continue")
        tap("Slack Water"); tap("Continue reading another copy")
        assertEquals(listOf("read 2", "listen ${remote.bookId}", "read 2", "read 2"), calls)
    }

    @Test fun oneSearchResultCanStillOpenItsOriginalFolderCopy() {
        val local = books[1]
        val hosted = local.copy(bookId = codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS + 1,
            audio = Audio("ph:-7", emptyList(), 7200.0))
        state.value = state.value.copy(library = state.value.library.copy(books = listOf(local, hosted),
            copies = codes.noli.sniffreader.data.ShelfCopies(mapOf(local.bookId to hosted.bookId))))
        rule.setContent {
            CompositionLocalProvider(LocalShelfUi provides ShelfUi(edition = { id ->
                EditionUi(ebookSource = if (id == local.bookId) "Folder" else "Pagehound")
            })) {
                SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(onRead = { calls += "read $it" })) }
            }
        }
        rule.onNodeWithContentDescription("Search").performClick(); rule.waitForIdle()
        rule.onNodeWithContentDescription("Search").performTextInput("slack"); rule.waitForIdle()
        rule.mainClock.advanceTimeBy(700); rule.waitForIdle()
        rule.onAllNodesWithText("Slack Water").assertCountEquals(1)
        tap("Slack Water"); shows("Ebook and audiobook"); tap("Editions")
        shows("Other copies"); tap("Folder"); shows("Ebook"); tap("Read")
        assertEquals(listOf("read 2"), calls)
    }

    @Test fun `search keeps what she typed while she looks at a book`() {
        start(); rule.onNodeWithContentDescription("Search").performClick(); rule.waitForIdle()
        rule.onNodeWithContentDescription("Search").performTextInput("slack"); rule.waitForIdle(); rule.mainClock.advanceTimeBy(700); rule.waitForIdle()
        tap("Slack Water"); shows("Read"); back(); shows("Slack Water"); rule.onNodeWithText("Dead Reckoning").assertDoesNotExist()
        rule.onNodeWithContentDescription("Clear").performClick(); rule.waitForIdle(); rule.mainClock.advanceTimeBy(700); rule.waitForIdle(); rule.onNodeWithText("Slack Water").assertDoesNotExist()
    }
}
