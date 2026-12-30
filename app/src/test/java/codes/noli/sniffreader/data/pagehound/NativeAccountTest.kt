package codes.noli.sniffreader.data.pagehound

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.HostedIssue
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.syncLine
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.account.SecretBox
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeAccountTest {
    private val h = Harness()
    private val never = object : SecretBox {
        override fun seal(plain: String): String = error("May not save an old password")
        override fun open(sealed: String): String = error("May not request an old password")
    }
    private val accounts = AccountStore(h.accountData, never, nativeOnly = true)
    private val audio = AbsAccountStore(h.accountData, never, nativeOnly = true)
    private val session = PagehoundSession("https://pagehound.invalid", "dev", "uid", "instance", 1, "new",
        download = true, analyze = true, manage = false, metadata = false)

    @After fun close() = h.close()

    private suspend fun connect(asUser: PagehoundSession = session) {
        h.accountData.edit {
            LibraryPrefs.make(it)
            it[PagehoundClient.SESSION] = Json.encodeToString(asUser)
        }
    }

    private suspend fun disconnect() {
        h.accountData.edit { it.remove(PagehoundClient.SESSION) }
        accounts.retireLogins()
    }

    @Test fun pagehoundFailuresDoNotAskForFolderAccess() = runBlocking {
        accounts.useFolder("content://test/books", "Books")
        connect()
        val mixed = accounts.session.first() as Session.SignedIn
        val local = SyncLine.UpToDate(42)
        val denied = HostedIssue(session.login, SyncResult.SIGN_IN_AGAIN)
        assertEquals(SyncLine.SignInAgain, mixed.syncLine(local, denied))
        assertEquals(SyncLine.PagehoundFailed, mixed.syncLine(local, HostedIssue(session.login, SyncResult.FAILED)))
        assertEquals(SyncLine.Offline, mixed.syncLine(local, HostedIssue(session.login, SyncResult.OFFLINE)))
        connect(session.copy(expired = true))
        val expired = accounts.session.first() as Session.SignedIn
        assertEquals(SyncLine.SignInAgain, expired.syncLine(local, null))
        connect(session.copy(login = "new login"))
        val current = accounts.session.first() as Session.SignedIn
        assertEquals(local, current.syncLine(local, denied))
        assertEquals(SyncLine.ChooseFolder, current.syncLine(SyncLine.ChooseFolder, null))
    }

    @Test fun mixedUpgradeKeepsCacheKeysAndGrantsAndNeverOpensOldCredentials() = runBlocking {
        val old = h.accounts.save("https://old.invalid", "Dev", "fixture-only")
        val listening = h.absAccounts.save("https://audio.invalid", "Dev", "fixture-only", "old-refresh")
        val offline = accounts.current()!!
        assertFalse(offline.hasServer)
        assertTrue(offline.legacy)
        assertEquals(old.key, offline.key)
        assertEquals(old.folder, offline.folder)
        assertEquals("", offline.password)
        assertEquals(listening.key, audio.current()!!.key)
        assertEquals("", audio.current()!!.password)
        assertNull(audio.refresh(listening))
        val original = h.files.epub(offline, 25).apply { writeText("original") }
        connect()
        val bound = accounts.current()!!
        assertFalse(accounts.isSameLibrary(offline))
        assertFalse(audio.isCurrent(listening))
        assertEquals(listening.key, audio.current()!!.key)
        val hosted = h.files.epub(bound, PAGEHOUND_IDS + 2)
        accounts.useFolder("content://test/books", "Books")
        accounts.chooseAudio("content://test/audio", "Tracks")
        val together = accounts.current()!!
        assertEquals("original", h.files.epub(together, 25).readText())
        assertEquals(original, h.files.epub(together, 25))
        assertEquals(hosted, h.files.epub(together, PAGEHOUND_IDS + 2))
        accounts.retireLogins()
        val p = h.accountData.data.first()
        assertNull(p[AccountStore.PASSWORD])
        assertNull(p[AbsAccountStore.PASSWORD])
        assertNull(p[AbsAccountStore.REFRESH])
        disconnect()
        val folders = accounts.current()!!
        assertNotEquals(old.key, folders.key)
        assertFalse(folders.legacy)
        assertNull(audio.current())
        assertEquals("Books", folders.tree!!.name)
        assertNotEquals(original, h.files.epub(folders, 25))
        assertEquals("Tracks", accounts.audioFolder.first()!!.name)
        assertFalse(accounts.isCurrent(together))
        accounts.removeFolder(folders.tree)
        assertFalse(accounts.current()!!.isFolder)
        connect(session.copy(binding = "returning"))
        assertEquals(old.folder, accounts.current()!!.folder)
        assertEquals("original", h.files.epub(accounts.current()!!, 25).readText())
        assertEquals(listening.key, audio.current()!!.key)
    }

    @Test fun interruptedActivationLeavesTheUnclaimedOfflineShelfIntact() = runBlocking {
        val book = h.accounts.save("https://old.invalid", "Dev", "fixture")
        val recording = h.absAccounts.save("https://audio.invalid", "Dev", "fixture", "refresh")
        accounts.retireLogins() // First boot removed legacy secrets before there was a confirmed owner.
        connect()
        disconnect() // Crash recovery rolled back the pending activation before the catalog committed.
        assertTrue(accounts.current()!!.legacy)
        assertEquals(book.key, accounts.current()!!.key)
        assertEquals(recording.key, audio.current()!!.key)
    }

    @Test fun aFolderWithOldAudiobooksKeepsItsGrantButSeparatesEachReadersPlaces() = runBlocking {
        h.accounts.useFolder("content://card/books", "Card")
        h.absAccounts.save("https://audio.invalid", "Dev", "fixture", "refresh")
        connect()
        accounts.retireLogins()
        val owner = accounts.current()!!
        val place = ReadingStateEntity(owner.key, 1, "local place", .8, ReadStatus.READING)
        h.dao.upsertState(place)
        disconnect()
        val guest = accounts.current()!!
        assertNotEquals(owner.key, guest.key)
        assertEquals(owner.tree, guest.tree)
        val other = session.copy(userId = "different", binding = "another")
        connect(other)
        val reader = accounts.current()!!
        assertNotEquals(guest.key, reader.key)
        assertNotEquals(owner.folder, reader.folder)
        assertEquals(owner.tree, reader.tree)
        assertNull(h.dao.state(reader.key, 1))
        val second = ReadingStateEntity(reader.key, 1, "another place", .1, ReadStatus.READING)
        h.dao.upsertState(second)
        disconnect()
        assertEquals(guest, accounts.current())
        connect(session.copy(binding = "back"))
        assertEquals(place, h.dao.state(accounts.current()!!.key, 1))
        disconnect()
        connect(other.copy(binding = "returning"))
        assertEquals(second, h.dao.state(accounts.current()!!.key, 1))
    }

    @Test fun onlyTheConfirmedDestinationCanReopenAnUnmatchedDownloadOrReviewItsPendingChanges() = runBlocking {
        val original = h.accounts.save("https://old.invalid", "Dev", "fixture")
        val cache = h.absAccounts.save("https://audio.invalid", "Dev", "fixture", "refresh")
        val key = original.key
        val copy = h.files.epub(original, 42).apply { writeText("unmatched offline copy") }
        h.dao.insertBook(BookEntity(key, 42, "text", "Private", "private", "Dev", null, 0,
            epubFile = copy.path, downloadState = DownloadState.READY))
        val page = ReadingStateEntity(key, 42, "saved locator", .6, ReadStatus.READING, dirty = true)
        h.dao.upsertState(page)
        val shelf = h.dao.insertCollection(CollectionEntity(accountKey = key, name = "Private"))
        h.dao.putCollectionBook(CollectionBookEntity(shelf, 42, Unsent.ADD))
        h.audio.insert(RecordingEntity(key, "voice", -1, "Private", "Dev", "", null, "", null, null, null,
            90.0, "", "", 1, 1, 1, audio = DownloadState.READY))
        val position = ListeningStateEntity(key, "voice", 21.0, ReadStatus.READING, dirty = true)
        h.audio.upsertState(position)
        val offline = OkHttpClient.Builder().addInterceptor { error("Migration cannot open a legacy connection") }.build()
        val store = PagehoundStore(h.db, PagehoundClient(offline, h.accountData, never))
        val migration = LegacyImport(h.db, h.files, store)
        val remote = PagehoundCatalog("empty", emptyList(), emptyList())
        val stale = accounts.current()!!
        connect()
        accounts.retireLogins()
        val committed = accounts.current()!!
        assertEquals(key, committed.key)
        disconnect()
        assertNull(accounts.current())
        assertNull(audio.current())
        val namespaces = mutableSetOf<String>()
        for (different in listOf(session.copy(userId = "second"), session.copy(instance = "replacement"),
            session.copy(generation = 2), session.copy(server = "https://another.invalid"))) {
            val other = different.copy(binding = "other")
            connect(other)
            accounts.retireLogins() // Repeated startup cannot reassign the old shelf.
            val isolated = accounts.current()!!
            assertTrue(namespaces.add(isolated.key))
            assertFalse(isolated.legacy)
            assertFalse(accounts.isSameLibrary(committed))
            assertNotEquals(original.folder, isolated.folder)
            assertNotEquals(cache.key, audio.current()!!.key)
            assertTrue(h.dao.books(isolated.key).isEmpty())
            assertTrue(h.dao.states(isolated.key).isEmpty())
            assertTrue(h.dao.collections(isolated.key).isEmpty())
            assertTrue(h.audio.recordings(isolated.key).isEmpty())
            assertTrue(h.audio.states(isolated.key).isEmpty())
            assertTrue(runCatching { migration.preview(isolated, other, remote) }.exceptionOrNull() is PagehoundError)
            assertTrue(runCatching { migration.preview(stale, other, remote) }.exceptionOrNull() is PagehoundError)
            disconnect()
            assertNull(accounts.current())
        }
        val returned = session.copy(username = "renamed", binding = "returning")
        connect(returned)
        val owner = accounts.current()!!
        assertEquals(key, owner.key)
        assertEquals("unmatched offline copy", h.files.epub(owner, 42).readText())
        assertEquals(page, h.dao.state(key, 42))
        assertEquals(position, h.audio.state(key, "voice"))
        assertEquals(Unsent.ADD, h.dao.collectionBook(shelf, 42)?.unsent)
        assertEquals(cache.key, audio.current()!!.key)
        val review = migration.preview(owner, returned, remote)
        assertEquals(2, review.rows.size)
        assertTrue(review.pending > 0)
    }

    @Test fun folderRemovalCannotRetirePagehoundAndFreshLoginCannotReuseOldIdentity() = runBlocking {
        connect()
        val first = accounts.current()!!
        val identity = audio.current()!!
        assertTrue(first.hasBooks)
        assertFalse(first.hasServer)
        val book = h.files.epub(first, PAGEHOUND_IDS + 2)
        accounts.useFolder("content://test/shared", "Both")
        accounts.chooseAudio("content://test/shared", "Both")
        val both = accounts.current()!!
        assertEquals(book, h.files.epub(both, PAGEHOUND_IDS + 2))
        accounts.removeFolder(both.tree!!)
        accounts.forgetAudioFolder()
        assertTrue(accounts.isSameLibrary(first))
        assertEquals(book, h.files.epub(accounts.current()!!, PAGEHOUND_IDS + 2))
        disconnect()
        assertNull(accounts.current())
        assertNull(audio.current())
        connect()
        assertNotEquals(first.libraryId, accounts.current()!!.libraryId)
        assertFalse(accounts.isSameLibrary(first))
        assertFalse(accounts.isCurrent(first))
        assertEquals(session.binding, identity.id)
    }

    @Test fun folderOnlyAndAudioOnlyRemainAvailableWithoutPagehound() = runBlocking {
        h.absAccounts.save("https://audio.invalid", "dev", "offline", "sample")
        assertTrue(accounts.current()!!.legacy)
        assertFalse(accounts.current()!!.hasBooks)
        val a = accounts.current()!!
        accounts.retireLogins()
        assertTrue(accounts.isCurrent(a))
        assertNotNull(audio.current())
        accounts.useFolder("content://test/books", "Books")
        assertTrue(accounts.current()!!.isFolder)
        assertTrue(accounts.current()!!.hasBooks)
        assertTrue(accounts.isSameLibrary(a))
    }
}
