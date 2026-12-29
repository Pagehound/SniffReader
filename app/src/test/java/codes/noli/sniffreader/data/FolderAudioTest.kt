package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.folder.ManifestBindings
import codes.noli.sniffreader.data.folder.storageIssue
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.data.folder.AudioScanner
import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.data.folder.CheckedTrack
import codes.noli.sniffreader.data.folder.FolderIssue
import codes.noli.sniffreader.data.folder.IndexedBook
import codes.noli.sniffreader.data.folder.TrackIndex
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.HeardEntity
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.FolderAudio
import codes.noli.sniffreader.domain.FolderBook
import codes.noli.sniffreader.domain.FolderTrack
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.TrackTags
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

@RunWith(AndroidJUnit4::class)
class FolderAudioTest {
    private fun track(path: String, id: String = path, tags: TrackTags = TrackTags(1_000_000)) = FolderTrack(path, id, 100, tags)
    private val book = FolderBook(listOf(track("Ann Author - First.m4b", "a")), "Books")
    private val id = book.itemId
    private val available = AudioScan(listOf(IndexedBook(book)))
    private var listing = available
    private var before: suspend () -> Unit = {}
    private var clears = 0
    private val scanner = object : AudioScanner {
        override fun clear() { clears++ }
        override suspend fun scan(tree: Tree, previous: List<String>, thorough: Boolean, progress: (Int, Int) -> Unit): AudioScan {
            progress(1, 2)
            before()
            return listing
        }
    }
    private val h = Harness(FakeCwa().apply { add(FakeCwa.Book(1, "First")) }, scanner = scanner)
    private suspend fun key() = h.accounts.current()!!.key
    private suspend fun connect() {
        assertTrue(h.library.useAudioFolder("tree:Books"))
        h.library.checkAudioFolder()
    }
    private suspend fun hear() { h.listening.heard(id, 345.0, h.begin(id)) }
    @After fun close() = h.close()

    @Test fun grouping() {
        val tracks = listOf(track("Ann Author - First/CD 2/01.mp3", "d"), track("Ann Author - First/CD 1/10.mp3", "c"),
            track("Ann Author - First/CD 1/2.mp3", "b"), track("Ann Author - First/CD 1/1.mp3", "a"))
        val all = tracks + tracks.map { it.copy(path = "second/" + it.path) } +
            listOf(track("A.mp3"), track("B.mp3"), track("A.M4B"), track("B.m4b"))
        val books = FolderAudio.group("Books", all, emptyList()).books
        assertEquals(5, books.size)
        val first = books.first()
        assertEquals("First", first.title)
        assertEquals("Ann Author", first.author)
        assertEquals(listOf("a", "b", "c", "d"), first.files.map { it.ino })
        assertEquals(3000.0, first.chapters.last().start, 0.0)
        val prior = listOf(first.files.map { it.ino })
        val moved = tracks.mapIndexed { i, f -> f.copy(path = "Other/$i.mp3") }
        assertEquals(first.itemId, FolderAudio.group("Elsewhere", moved, prior).books.single().itemId)
        val plain = tracks.mapIndexed { i, f -> f.copy(path = "Other/" + ('a' + i) + ".mp3") }
        assertEquals(first.itemId, FolderAudio.group("Elsewhere", plain, prior).books.single().itemId)
        assertTrue(FolderAudio.group("Books", tracks.drop(1), prior).books.isEmpty())
        assertTrue(FolderAudio.group("Books", tracks + FolderTrack("Ann Author - First/CD 1/3.mp3"), emptyList()).books.isEmpty())
        val tagged = (3 downTo 1).map { track("Part $it.mp3", "$it", TrackTags(1000, album = "Sea", number = it, total = 3)) }
        assertEquals(listOf("1", "2", "3"), FolderAudio.group("Books", tagged, emptyList()).books.single().files.map { it.ino })
        assertTrue(FolderAudio.group("Books", tagged.drop(1), emptyList()).books.isEmpty())
    }

    @Test fun corruptNumberedChapterWithholdsOnlyItsAlbumAtRootAndBesideOtherBooks() {
        for (path in listOf("", "Stories/")) {
            val chapters = listOf(1, 3).map { track("${path}0$it.mp3", tags = TrackTags(1000, album = "First", number = it)) }
            val loose = track("${path}A separate story.mp3")
            val other = listOf(1, 2).map { track("${path}Second - 0$it.mp3", tags = TrackTags(1000, album = "Second", number = it)) }
            val found = FolderAudio.group("Books", chapters + loose + other + FolderTrack("${path}02.mp3"), emptyList())
            assertEquals(setOf("A separate story", "Second"), found.books.map { it.title }.toSet())
            assertEquals(3, found.skipped)
            assertTrue(FolderAudio.group("Books", chapters + FolderTrack("${path}02.mp3"), emptyList()).books.isEmpty())
        }
    }

    @Test fun unreadableSecondDiscWithholdsBookDespiteCompletePerDiscTags() {
        val firstDisc = (1..2).map { track("Book/CD 1/0$it.mp3", tags = TrackTags(1000, album = "Book", number = it, total = 2)) }
        val other = track("Book/An unrelated recording.mp3", tags = TrackTags(1000, album = "Other"))
        val missing = FolderAudio.group("Books", firstDisc + other + FolderTrack("Book/CD 2/01.mp3"), emptyList())
        assertEquals(other, missing.books.single().tracks.single())
        assertEquals(3, missing.skipped)
        val untagged = firstDisc.map { it.copy(tags = it.tags.copy(album = "")) }
        val invalid = FolderTrack("Book/CD 2/01.mp3", tags = TrackTags(0, album = "Book", disc = 2))
        assertTrue(FolderAudio.group("Books", untagged + invalid, emptyList()).books.isEmpty())
        val second = track("Book/CD 2/01.mp3", tags = TrackTags(1000, album = "Book", number = 1, total = 1))
        val restored = FolderAudio.group("Books", firstDisc + second, emptyList())
        assertEquals(firstDisc + second, restored.books.single().tracks)
    }

    @Test fun failedTrackNumberPrecedingATotalAtRoot() {
        for (prefix in listOf("", "Volume 1 - ")) {
            val chapters = listOf(1, 3).map { track("${prefix}0$it of 03.mp3", tags = TrackTags(1000, album = "Book")) }
            val other = track("Other 01 of 03.mp3", tags = TrackTags(1000, album = "Other"))
            val missing = FolderAudio.group("Books", chapters + other + FolderTrack("${prefix}02 of 03.mp3"), emptyList())
            assertEquals(other, missing.books.single().tracks.single())
            assertEquals(3, missing.skipped)
        }
    }

    @Test fun invalidDurationRetainsAlbumEvidenceWithoutNumberedFilenames() {
        val first = track("Beginning.mp3", tags = TrackTags(1000, album = "Book", number = 1))
        val broken = FolderTrack("Ending.mp3", tags = TrackTags(0, album = "Book", number = 2))
        val other = track("Other.mp3", tags = TrackTags(1000, album = "Other", number = 1))
        val found = FolderAudio.group("Books", listOf(first, broken, other), emptyList())
        assertEquals(other, found.books.single().tracks.single())
        assertEquals(2, found.skipped)
    }

    @Test fun looseNumberedTitlesAndMultiDiscTotals() {
        val loose = listOf("1984.mp3", "Fahrenheit 451.mp3", "Catch 22.mp3", "One.mp3", "Two.mp3")
            .map { track(it, tags = TrackTags(5000, number = 1)) }
        val all = FolderAudio.group("Books", loose + FolderTrack("broken.mp3"), emptyList())
        assertEquals(5, all.books.size)
        assertEquals(1, all.skipped)
        val numbered = (1..4).map { n -> track("Book/CD ${1 + (n - 1) / 2}/$n.mp3", "$n", TrackTags(5000, number = n, total = 4)) }
        assertEquals(listOf("1", "2", "3", "4"), FolderAudio.group("Books", numbered.reversed(), emptyList()).books.single().files.map { it.ino })
        assertTrue(FolderAudio.group("Books", numbered.drop(1), emptyList()).books.isEmpty())
        val perDisc = numbered.mapIndexed { i, t -> t.copy(tags = t.tags.copy(number = (i % 2) + 1, total = 2)) }
        assertEquals(1, FolderAudio.group("Books", perDisc, emptyList()).books.size)
    }

    @Test fun storageFailuresAndStaleResults() = runBlocking {
        assertEquals(FolderIssue.PERMISSION, storageIssue(SecurityException()))
        assertEquals(FolderIssue.UNREADABLE, storageIssue(AudioUnavailable()))
        assertEquals(FolderIssue.UNREADABLE, storageIssue(java.io.FileNotFoundException()))
        assertNull(storageIssue(IllegalArgumentException()))
        connect()
        h.audio.setAudio(key(), id, DownloadState.GONE)
        listing = available.copy(current = { false })
        h.library.checkAudioFolder(true)
        assertEquals(DownloadState.GONE, h.recording(id).audio)
        assertEquals(FolderIssue.UNREADABLE, h.library.audioFolder.first()?.issue)
        listing = available
        h.library.checkAudioFolder(true)
        assertEquals(DownloadState.READY, h.recording(id).audio)
    }

    @Test fun refreshesRenamedFilesOnlyAfterPlaybackThenPairsByNewName() = runBlocking {
        h.signInAndSync()
        val unnamed = FolderBook(listOf(track("Recording.m4b", "a")), "Books")
        listing = AudioScan(listOf(IndexedBook(unnamed)))
        connect()
        hear()
        val old = h.recording(id).bookId
        assertTrue(old < 0)
        h.voice.on = id
        listing = AudioScan(issue = FolderIssue.PARTIAL)
        h.library.checkAudioFolder(true)
        assertEquals(DownloadState.READY, h.recording(id).audio)
        listing = available
        h.library.checkAudioFolder(true)
        assertEquals("Recording", h.recording(id).title)
        h.voice.on = null
        listing = AudioScan(listOf(IndexedBook(FolderBook(listOf(track("Sea.m4b", "a")), "Books"))))
        h.library.checkAudioFolder(true)
        assertEquals("Sea", h.dao.book(key(), old)?.title)
        listing = available
        h.library.checkAudioFolder(true)
        assertEquals(1L, h.recording(id).bookId)
        assertEquals("Ann Author", h.recording(id).authors)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
    }

    @Test fun replayCleansHourlyWorkWhenOnlyFolderSurvives() = runBlocking {
        h.signInAndSync()
        connect()
        h.accounts.clearBooks()
        val beforeBooks = h.queue.cancelledHourly
        h.library.sync()
        assertTrue(h.queue.cancelledHourly > beforeBooks)
        h.abs.add(FakeAbs.Item("solo", "Second"))
        h.addAudiobooks()
        h.absAccounts.clear()
        val beforeServer = h.queue.cancelledHourly
        h.library.sync()
        assertTrue(h.queue.cancelledHourly > beforeServer)
        assertEquals(DownloadState.READY, h.recording(id).audio)
    }

    @Test fun lateReadFailureCannotRetireTheNewCopyOrLibrary() = runBlocking {
        connect()
        val oldKey = key()
        val versions = ManifestBindings()
        val original = File(h.root, "original").apply { writeBytes(ByteArray(100) { it.toByte() }) }
        val manifest = original.inputStream().use { TrackIndex.build("old", 1, TrackTags(1000), it) }
        val token = versions.bind(manifest.id)
        var deleted = false
        val oldHandle = CheckedTrack(manifest, original.inputStream(), token) {
            versions.invalidate(token) { deleted = true }
        }
        // A new scan found the same bytes in another file while Media3 had the old one open.
        versions.replace(manifest.id) {}
        val replacement = versions.bind(manifest.id)
        RandomAccessFile(original, "rw").use { it.setLength(0) }
        val failure = oldHandle.use { handle ->
            assertThrows(AudioUnavailable::class.java) { handle.read(0, ByteArray(8), 0, 8) }
        }
        assertFalse(deleted)
        assertFalse(failure.current())
        h.audio.markUnavailable(oldKey, id, failure.current)
        assertEquals(DownloadState.READY, h.recording(id).audio)
        assertTrue(replacement())
        // The failure can also arrive between a successful sign-out and the next login.
        h.library.removeAudioFolder()
        versions.retire()
        connect()
        assertNotEquals(oldKey, key())
        h.audio.markUnavailable(oldKey, id) { true }
        h.audio.markUnavailable(key(), id, replacement)
        assertEquals(DownloadState.READY, h.recording(id).audio)
        h.audio.markUnavailable(key(), id, versions.bind(manifest.id))
        assertEquals(DownloadState.GONE, h.recording(id).audio)
    }

    @Test fun verifiedRandomAccess() = runBlocking {
        val file = File(h.root, "bytes").apply { writeBytes(ByteArray(TrackIndex.BLOCK * 2 + 13) { it.toByte() }) }
        suspend fun inspect() = file.inputStream().use { TrackIndex.build("here", 100, TrackTags(1000), it) }
        val old = inspect()
        val offset = TrackIndex.BLOCK + 7321L
        val b = ByteArray(7)
        CheckedTrack(old, file.inputStream()).use {
            assertEquals(7, it.read(offset, b, 0, b.size))
            assertEquals(offset.toByte(), b[0])
            assertEquals(3, it.read(file.length() - 3, b, 0, b.size))
        }
        RandomAccessFile(file, "rw").use { it.seek(offset); it.write(5) }
        assertNotEquals(old.id, inspect().id)
        var invalidated = false
        CheckedTrack(old, file.inputStream()) { invalidated = true }.use { assertThrows(AudioUnavailable::class.java) { it.read(offset + 1, b, 0, 1) } }
        assertTrue(invalidated)
    }

    @Test fun ebookRegrantBypassesRecentAudioPermissionFailureForTheSharedTreeOnly() = runBlocking {
        connect()
        hear()
        listing = AudioScan(issue = FolderIssue.PERMISSION)
        h.library.checkAudioFolder(true)
        assertEquals(DownloadState.GONE, h.recording(id).audio)
        listing = available
        h.library.checkAudioFolder(regranted = "tree:Other")
        assertEquals(DownloadState.GONE, h.recording(id).audio)
        assertTrue(h.library.useFolder("tree:Books"))
        h.library.checkAudioFolder(regranted = "tree:Books")
        assertNull(h.library.audioFolder.first()?.issue)
        assertEquals(DownloadState.READY, h.recording(id).audio)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
    }

    @Test fun folderOnlyAndSharedPermission() = runBlocking {
        connect()
        val key = key()
        assertTrue(h.recording(id).bookId < 0)
        assertTrue(h.heard(id).hydrated)
        assertTrue(h.library.library.first { it.books != null }.line is SyncLine.UpToDate)
        hear()
        assertTrue(h.library.useFolder("tree:Books"))
        assertEquals(key, key())
        h.library.signOut()
        assertTrue("tree:Books" in h.folder.kept)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
        h.library.useFolder("tree:Books")
        h.library.removeAudioFolder()
        assertTrue("tree:Books" in h.folder.kept)
        assertNull(h.audio.recording(key, id))
        h.library.signOut()
        assertTrue(h.folder.kept.isEmpty())
        assertNull(h.accounts.current())
    }

    @Test fun populatedV11AndBothSources() = runBlocking {
        h.signInAndSync()
        h.abs.add(FakeAbs.Item("solo", "Second"))
        h.addAudiobooks()
        val key = key()
        h.listening.heard("solo", 480.0, h.begin("solo"))
        val oldId = h.recording("solo").bookId
        connect()
        assertEquals(key, key())
        assertEquals(1L, h.recording(id).bookId)
        hear()
        h.listening.ask(id)
        h.listening.send(id)
        assertEquals(PushResult.NOTHING_TO_SEND, h.listening.push(key, id))
        assertEquals(SyncResult.OK, h.recordings.sync())
        assertFalse(h.heard(id).dirty)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
        assertFalse(h.queue.listening.contains(id))
        assertFalse(h.abs.requests.any { it.toString().contains(id) })
        assertEquals(oldId, h.recording("solo").bookId)
        assertEquals(480.0, h.heard("solo").seconds!!, 0.0)
        h.absAccounts.clear() // Interrupted sign-out, recovered next startup.
        h.library.sync()
        assertNull(h.audio.recording(key, "solo"))
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
        h.addAudiobooks()
        assertTrue(h.recording("solo").bookId < oldId)
        val clearedBeforeRemoval = clears
        h.accounts.forgetAudioFolder()
        h.library.sync()
        assertNull(h.audio.recording(key, id))
        assertNotNull(h.audio.recording(key, "solo"))
        assertNotNull(h.dao.book(key, 1))
        assertEquals(clearedBeforeRemoval + 1, clears)
    }

    @Test fun changingTheAudioFolderRetiresSharedFilesBeforeTheNewScan() = runBlocking {
        connect()
        val initialKey = key()
        hear()
        assertTrue(h.library.useFolder("tree:Books"))
        assertTrue(h.library.useAudioFolder("tree:Other"))
        assertTrue("tree:Books" in h.folder.kept)
        assertEquals(DownloadState.GONE, h.recording(id).audio)
        h.library.checkAudioFolder()
        assertEquals(DownloadState.READY, h.recording(id).audio)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
        assertEquals(initialKey, key())
    }

    @Test fun missingCardNeverDetachesOrLosesProof() = runBlocking {
        h.signInAndSync()
        connect()
        hear()
        val key = key()
        h.audio.setProof(key, id, 1, Proof.PROVEN, "one")
        h.audio.putHeard(HeardEntity(key, id, "one", 0, 1, byteArrayOf(1)))
        h.audio.upsertTie(TieEntity(key, id, pageRevision = 42))
        h.audio.changeAnalysis(h.recording(id).target, AnalysisMode.PAUSED, false)
        for (issue in FolderIssue.entries) {
            listing = AudioScan(issue = issue)
            h.library.checkAudioFolder(true)
            assertEquals(DownloadState.GONE, h.recording(id).audio)
            assertEquals(1L, h.recording(id).bookId)
            assertFalse(h.library.library.first { it.books != null }.books!!.single().audio!!.ready)
        }
        listing = available
        h.library.useAudioFolder("tree:Other")
        h.library.checkAudioFolder()
        assertFalse("tree:Books" in h.folder.kept)
        assertEquals(DownloadState.READY, h.recording(id).audio)
        assertEquals(345.0, h.heard(id).seconds!!, 0.0)
        assertEquals(Proof.PROVEN, h.recording(id).proof)
        assertEquals(AnalysisMode.PAUSED, h.recording(id).analysisMode)
        assertEquals(1, h.audio.countHeard(key, id, "one"))
        assertEquals(42L, h.audio.tie(key, id)?.pageRevision)
    }

    @Test fun finishedLocalBookDoesNotFinishNewEbook() = runBlocking {
        connect()
        h.listening.markFinished(h.recording(id).bookId)
        h.signInAndSync()
        assertEquals(1L, h.recording(id).bookId)
        assertEquals(ReadStatus.FINISHED, h.heard(id).status)
        assertNotEquals(ReadStatus.FINISHED, h.dao.state(key(), 1)?.status)
        h.library.signOut()
        assertTrue(h.recording(id).bookId < 0)
        h.library.removeAudioFolder()
        assertNull(h.accounts.current())
    }

    @Test fun changingDuringIndexing() = runBlocking {
        val started = CompletableDeferred<Unit>()
        before = { started.complete(Unit); awaitCancellation() }
        h.library.useAudioFolder("tree:Books")
        val check = async { h.library.checkAudioFolder() }
        started.await()
        h.library.removeAudioFolder()
        check.join()
        assertTrue(check.isCancelled)
        assertNull(h.accounts.current())
        assertTrue(h.folder.kept.isEmpty())
    }
}
