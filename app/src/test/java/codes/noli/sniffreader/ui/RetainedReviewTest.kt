package codes.noli.sniffreader.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.pagehound.*
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w674dp-h896dp-port-notnight-300dpi")
class RetainedReviewTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val h = Harness()
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val client = PagehoundClient(OkHttpClient.Builder().addInterceptor { error("No network") }.build(), h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val session = PagehoundSession("https://new.invalid", "dev", "dev", "test", 1, "owner", true, false, false, false)
    private val library = Library(emptyList(), emptyMap(), SyncLine.UpToDate(0), 0, "OK")

    @After fun close() = h.close()

    private fun asReader(who: PagehoundSession) = runBlocking {
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(who) }
        accounts.retireLogins()
        MainState(Session.SignedIn(accounts.current()!!, false), library, Settings(), 0, hosted = who)
    }

    private fun await(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun returnThroughSettingsCopiesOnlyAfterConfirmationAndOnlyForTheOwner() {
        val key = runBlocking { h.accounts.save("https://old.invalid", "dev", "fixture").key }
        val state = mutableStateOf(asReader(session))
        val bytes = byteArrayOf(1, 2, 3)
        val hash = NativeMedia.digest(3, bytes.inputStream())
        val item = jsonObject("""{"id":"a","library":"books","kind":"audio","generation":"${NativeMedia.generation(listOf(hash))}",
            "tracks":[{"sha256":"$hash","bytes":3,"seconds":10}],"pairRevision":0,
            "place":{"revision":0,"seconds":0,"finished":false,"updated":0,"spine":0,"paragraph":0,"anchor":null}}""")
        val snapshot = PagehoundCatalog("a", listOf(jsonObject("""{"id":"books","name":"Books"}""")), listOf(item), account = session)
        runBlocking {
            val files = AudioText.files(listOf(AudioFile("one", 10.0, 3, 0.0)))
            h.audio.insert(RecordingEntity(key, "old", -1, "Orchard", "Writer", "Reader", null, "", null, null, null,
                10.0, "", files, 0, 0, 0, audio = DownloadState.READY))
            h.audio.upsertState(ListeningStateEntity(key, "old", 5.0, ReadStatus.READING, dirty = true))
            store.install(session, snapshot)
        }
        val importer = LegacyImport(h.db, h.files, store).also { it.audioTrack = { _, _ -> bytes.inputStream() } }
        var expired = true
        val places = RetainedPlaces(h.db, accounts, client, importer, h.queue, Mutex(), {
            if (expired) {
                expired = false
                throw PagehoundError(410)
            }
            snapshot
        }) {}
        rule.setContent { SrTheme { MainScreen(state.value, SignInState(), "1", true, MainActions(), retainedPlaces = places) } }
        rule.onNodeWithContentDescription("Settings").performClick()
        repeat(2) { attempt ->
            rule.onNodeWithText("Review saved places").performClick()
            if (attempt == 0) {
                await("The library changed during comparison. Compare again.")
                assertEquals(0, h.queue.changes.size)
                rule.onNodeWithText("Compare again").performClick()
            }
            await("Orchard")
            rule.onNodeWithText("Copy 1 place to Pagehound").assertDoesNotExist()
            rule.onNodeWithText("Orchard").performClick()
            rule.onNodeWithText("0:00:05").assertExists()
            rule.onNodeWithText("Use this device").performClick()
            rule.onNodeWithText("Copy 1 place to Pagehound").assertExists()
            assertEquals(0, h.queue.changes.size)
            if (attempt == 0) rule.onNodeWithContentDescription("Back").performClick()
            else rule.onNodeWithText("Copy 1 place to Pagehound").performClick()
            await("Review saved places")
        }
        assertEquals(listOf(key), h.queue.changes)
        val saved = runBlocking { h.db.pagehound().pending(session.binding).single() }
        assertEquals("import", saved.kind)
        assertEquals(5.0, saved.body.num("seconds"), 0.0)
        state.value = asReader(session.copy(userId = "someone", binding = "other", login = "other"))
        rule.onNodeWithText("Review saved places").assertDoesNotExist()
        rule.onNodeWithText("Sign out").assertExists()
    }
}
