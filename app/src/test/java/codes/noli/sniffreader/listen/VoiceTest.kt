package codes.noli.sniffreader.listen

import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.data.folder.IndexedBook
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.domain.FolderBook
import codes.noli.sniffreader.domain.FolderTrack
import codes.noli.sniffreader.domain.TrackTags
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.FakeAbs
import codes.noli.sniffreader.data.FakeCwa
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.pagehound.NativePositions
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundStore
import codes.noli.sniffreader.data.pagehound.ProgressAction
import codes.noli.sniffreader.data.pagehound.ProgressCheckpoint
import codes.noli.sniffreader.data.pagehound.ProgressScope
import codes.noli.sniffreader.domain.ReadStatus
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/** The saved second is the truth, and the player only a copy. */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class VoiceTest {
    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }
    private val h = Harness(cwa)
    private val abs = h.abs.apply { add(FakeAbs.Item("one", "First"), FakeAbs.Item("solo", "Alone", tracks = 4), FakeAbs.Item("other", "Another")) }
    /** Its time only moves when the test says so. */
    private val time = TestCoroutineScheduler()
    private val main = StandardTestDispatcher(time)
    private val scope = CoroutineScope(main + SupervisorJob())
    private val player = FakePlayer()
    private lateinit var voice: Voice
    /** What the device was asked for. */
    private val nights = ArrayList<String>()
    private val asleep = object : Asleep { override val choosable = true; override fun begin() { nights += "begin" }; override fun end() { nights += "end" } }

    @Before fun ready() {
        Dispatchers.setMain(main)
        runBlocking { h.signInAndSync(); h.runDownloads(); h.addAudiobooks() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AudioStore(context, File(h.root, "audio"), h.audio, h.absClient, h.accounts, h.absAccounts, h.files, h.dao, h.queue) { h.settings.listening().auto }
        voice = Voice(context, scope, h.dao, h.audio, h.accounts, h.absAccounts, h.listening, store, h.settings, asleep) { player }
    }

    @After fun close() { scope.cancel(); Dispatchers.resetMain(); h.close() }

    private fun test(block: suspend () -> Unit) = runBlocking { block() }
    /** The database and the network have their own threads. */
    private suspend fun until(what: String, condition: suspend () -> Boolean) {
        repeat(400) { time.runCurrent(); if (condition()) return; Thread.sleep(10) }
        throw AssertionError("never: $what. ${voice.now.value?.copy(chapters = emptyList())}, player at ${player.index}/${player.ms} ${player.playWhenReady}, ${h.heard("one")}")
    }
    private val now get() = voice.now.value
    private suspend fun id(title: String) = h.db.library().books(h.key).first { it.title == title }.bookId
    private suspend fun listen(title: String) { voice.listen(id(title)); until("$title plays") { now?.on == true && now?.title == title && player.playWhenReady } }
    /** The voice reads for so long. */
    private suspend fun reads(seconds: Int) { settle(); repeat(seconds / 10) { player.ms += 10_000; pass(10_000); settle() } }
    private fun pass(ms: Long) { ShadowSystemClock.advanceBy(Duration.ofMillis(ms)); time.advanceTimeBy(ms); time.runCurrent() }
    /** What was begun is done. */
    private suspend fun settle() { do { time.runCurrent(); Thread.sleep(2); time.runCurrent() } while (voice.isBusy) }

    /** Whatever the voice has begun has to be over: its locks are given back on the main thread, and that's the one the test holds up. */
    private suspend fun push() { repeat(3) { settle() }; h.listening.push(h.key, "one") }
    private suspend fun sync() { repeat(3) { settle() }; h.recordings.sync() }

    @Test fun `reading samples the live playhead without pausing and then respects the saved pause`() = test {
        listen("First")
        reads(10)
        player.ms += 4_321
        suspend fun sample(fromPlayer: Boolean) = scope.async {
            voice.readingPoint(h.recording("one"), fromPlayer)
        }.let { result ->
            until("playback sampled") { result.isCompleted }
            result.await()?.second
        }
        assertEquals(14.321, sample(true)!!, .001)
        assertTrue(player.playWhenReady)
        assertEquals(10.0, h.heard("one").seconds!!, .001)
        voice.turnedPage(id("First"))
        assertNull(sample(false))
        voice.pause()
        until("paused") { now?.on == false }
        player.ms += 2_000
        assertEquals(14.321, sample(true)!!, .001)
        voice.skip(30)
        until("paused skip") { now?.at == 44.321 }
        assertEquals(44.321, sample(false)!!, .001)
        assertFalse(player.playWhenReady)
    }

    @Test fun `it begins where she was, and saves where it is`() = test {
        abs.elsewhere("one", 300.0); sync()
        listen("First"); assertEquals(300_000, player.ms)
        reads(10); until("310 is saved") { h.heard("one").seconds == 310.0 }
        assertEquals(310.0, now!!.at, 0.0); assertEquals(0, h.queue.listening.count { it == "one" })
        player.ms += 4_000; voice.pause(); until("the pause is saved and sent") { h.heard("one").seconds == 314.0 && "one" in h.queue.listening && now?.on == false }
        assertFalse(player.playWhenReady); assertNull(h.listening.playing)
    }

    @Test fun `what the server says at the last moment still counts`() = test {
        abs.elsewhere("one", 700.0); listen("First"); assertEquals(700_000, player.ms)
    }

    @Test fun `a server that answers after the voice has begun doesn't lose its place`() = test {
        abs.elsewhere("one", 100.0); sync(); abs.elsewhere("one", 900.0)
        abs.override = { r -> if (r.method == "GET" && r.target.endsWith("/progress/one")) { abs.override = { null }; Thread.sleep(1_600) }; null }
        listen("First"); assertEquals(100_000, player.ms); reads(10); until("the late answer waits") { h.heard("one").conflict?.seconds == 900.0 }; repeat(20) { settle(); Thread.sleep(5) }
        push(); assertEquals(900.0, abs.place("one")!!.seconds, 0.0)
        voice.pause(); until("she's asked") { now?.question?.seconds == 900.0 }
    }

    @Test fun `the first place ever arrives late, and she's asked about it`() = test {
        abs.elsewhere("one", 900.0)
        abs.override = { r -> if (r.method == "GET" && r.target.endsWith("/progress/one")) { abs.override = { null }; Thread.sleep(1_600) }; null }
        listen("First"); assertEquals(0, player.ms); until("it waits") { h.heard("one").conflict?.seconds == 900.0 }; reads(20); assertTrue(now!!.on)
        voice.pause(); until("she's asked") { now?.question?.seconds == 900.0 }
    }

    @Test fun `an answer only counts for the place she saw`() = test {
        listen("First"); reads(20); voice.pause(); until("paused") { now?.on == false }; push(); voice.skip(30); until("moved") { h.heard("one").seconds == 50.0 }
        abs.elsewhere("one", 500.0); push(); until("asked") { now?.question?.seconds == 500.0 }; val shown = now!!.question!!
        abs.elsewhere("one", 700.0); push(); voice.answer(shown, false); repeat(20) { settle() }
        until("asked again") { now?.question?.seconds == 700.0 }; assertFalse(now!!.on); push(); assertEquals(700.0, abs.place("one")!!.seconds, 0.0)
    }

    @Test fun `her phone goes on during a pause, and she skips from there`() = test {
        listen("First"); reads(20); voice.pause(); until("paused") { now?.on == false }; push()
        abs.elsewhere("one", 500.0); sync(); until("she sees it") { now?.at == 500.0 }
        voice.skip(30); until("30 s on from there") { h.heard("one").seconds == 530.0 && now?.at == 530.0 }
        abs.elsewhere("one", 530.0); sync(); voice.chapter(-1); until("the start of that chapter") { h.heard("one").seconds == 500.0 }
    }

    @Test fun `another time to stop replaces the first one`() = test {
        listen("First"); voice.stopAfter(StopAfter.MIN_60); settle(); reads(20); voice.stopAfter(StopAfter.MIN_15); settle()
        repeat(92) { if (now!!.on) reads(10) }
        until("stopped after 15 min") { now?.on == false }; assertTrue(h.heard("one").seconds!! < 960)
    }

    @Test fun `with another device elsewhere it asks before it plays`() = test {
        listen("First"); reads(20); until("saved") { h.heard("one").seconds == 20.0 }; voice.close(); until("closed") { now == null }
        push(); runBlocking { h.listening.heard("one", 40.0, h.begin("one")) }; abs.elsewhere("one", 600.0)
        voice.listen(1); until("the question") { now?.question != null }
        assertFalse(player.playWhenReady); assertEquals(40.0, now!!.at, 0.0)
        voice.answer(now!!.question!!, true); until("it plays there") { now?.on == true }; assertEquals(600_000, player.ms); assertNull(now!!.question)
    }

    @Test fun progressWaitsForTheFinalFractionOfASecondAndIgnoresLatePlayerCallbacks() = test {
        listen("First")
        reads(10)
        player.ms += 4_321
        val expected = h.heard("one").localRevision
        val result = scope.async {
            voice.beforeProgress("one", expected) { drained ->
                assertNull(now)
                assertEquals(h.heard("one").localRevision, drained)
                assertEquals(14.321, h.heard("one").seconds!!, .001)
                true
            }
        }
        until("player drained") { result.isCompleted }
        assertTrue(result.await())
        player.ms += 1_000
        voice.pause()
        pass(10_000)
        settle()
        assertEquals(14.321, h.heard("one").seconds!!, .001)
    }

    private suspend fun playingPair(): NativePositions {
        listen("First")
        reads(10)
        until("first checkpoint") { h.heard("one").seconds == 10.0 }
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { error("Unexpected request") }.build()
        val client = PagehoundClient(http, h.accountData, PlainBox)
        val positions = NativePositions(h.db, client, PagehoundStore(h.db, client), h.accounts, h.queue)
        h.listening.native = positions
        h.progress.native = positions
        val before = h.heard("one")
        h.dao.saveState(ReadingStateEntity(h.key, 1, "page", .2, ReadStatus.READING, localRevision = 4))
        h.audio.upsertTie(TieEntity(h.key, "one", 4, before.localRevision, 12, before.seconds))
        return positions
    }

    @Test fun aFinishTapSatisfiedByTheFinalCheckpointKeepsTheNaturalCompletions() = test {
        val positions = playingPair()
        val choice = positions.progressOptions(1)!!.choices().single {
            it.scope == ProgressScope.BOTH && it.action == ProgressAction.FINISH
        }
        player.ms = 993_000
        val checkpoint = ProgressCheckpoint(choice)
        val result = scope.async {
            voice.beforeProgress(choice.shown.recording, choice.shown.audio!!.localRevision, checkpoint) {
                checkpoint.finishedNaturally
            }
        }
        until("finished in the credits") { result.isCompleted }
        assertTrue(result.await())
        assertNull(checkpoint.saved)
        assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
        assertEquals(ReadStatus.FINISHED, h.heard("one").status)
        assertTrue(h.heard("one").finishedAt != null)
        assertTrue(h.dao.state(h.key, 1)!!.finishedAt != null)
    }

    @Test fun resetDuringTheCreditsCapturesBothLocalCompletionsOnTheFirstTap() = test {
        val positions = playingPair()
        val reset = positions.progressOptions(1)!!.choices().single {
            it.scope == ProgressScope.AUDIOBOOK && it.action == ProgressAction.RESET
        }
        player.ms = 993_000
        val checkpoint = ProgressCheckpoint(reset)
        val result = scope.async {
            voice.beforeProgress(reset.shown.recording, reset.shown.audio!!.localRevision, checkpoint) {
                checkpoint.saved != null
            }
        }
        until("final checkpoint in the credits") { result.isCompleted }
        assertTrue(result.await())
        val question = checkNotNull(checkpoint.saved)
        assertFalse(checkpoint.finishedNaturally)
        assertEquals(ReadStatus.FINISHED, question.shown.page!!.status)
        assertEquals(ReadStatus.FINISHED, question.shown.audio!!.status)
        assertTrue(positions.changeProgress(question))
        assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
        assertEquals(ReadStatus.NOT_STARTED, h.heard("one").status)
    }

    @Test fun ebookResetFreezesThePlayingPairUntilConfirmationEvenPastTheNextTenSecondSave() = test {
        val positions = playingPair()
        val reset = positions.progressOptions(1)!!.choices().single {
            it.scope == ProgressScope.EBOOK && it.action == ProgressAction.RESET
        }
        player.ms += 4_321
        val checkpoint = ProgressCheckpoint(reset)
        val result = scope.async {
            voice.beforeProgress(reset.shown.recording, reset.shown.audio!!.localRevision, checkpoint) {
                checkpoint.saved != null
            }
        }
        until("paused and saved") { result.isCompleted }
        assertTrue(result.await())
        val question = checkNotNull(checkpoint.saved)
        assertFalse(player.playWhenReady)
        assertNull(now)
        assertEquals(14.321, h.heard("one").seconds!!, .001)
        player.ms += 11_000
        pass(11_000)
        settle()
        assertEquals(question.shown, positions.progressOptions(1))
        assertTrue(positions.changeProgress(question))
        assertEquals(ReadStatus.NOT_STARTED, h.dao.state(h.key, 1)!!.status)
        assertEquals(14.321, h.heard("one").seconds!!, .001)
    }

    @Test fun `a mark while it plays wins over the player`() = test {
        listen("First"); reads(20); until("saved") { h.heard("one").seconds == 20.0 }
        h.listening.markUnread(1); player.ms = 25_000; pass(10_000)
        until("it stops") { now?.on == false }; assertEquals(0.0, h.heard("one").seconds!!, 0.0); assertEquals(ReadStatus.NOT_STARTED, h.heard("one").status)
        voice.toggle(); until("it begins again") { now?.on == true && player.ms == 0L }
    }

    @Test fun `a skip right after a mark doesn't count either`() = test {
        listen("First"); reads(20); until("saved") { h.heard("one").seconds == 20.0 }; h.listening.markUnread(1)
        voice.skip(30); until("it stops") { now?.on == false }; assertEquals(0.0, now!!.at, 0.0); assertEquals(0.0, h.heard("one").seconds!!, 0.0)
    }

    @Test fun `a headset's play begins at the saved second too`() = test {
        listen("First"); reads(20); voice.pause(); until("paused") { now?.on == false }
        push(); abs.elsewhere("one", 500.0); sync(); assertEquals(500.0, h.heard("one").seconds!!, 0.0)
        voice.forSession().play(); until("it plays there") { now?.on == true && player.ms == 500_000L }
    }

    @Test fun `what another device did during a pause is asked about before it goes on`() = test {
        listen("First"); reads(20); voice.pause(); until("paused") { now?.on == false }
        abs.elsewhere("one", 500.0); push()
        until("asked as soon as it's known") { now?.question?.seconds == 500.0 }; assertFalse(player.playWhenReady)
        voice.toggle(); until("she just plays on") { now?.on == true }; assertEquals(20_000, player.ms) // The question waits.
        voice.pause(); until("and is there again") { now?.on == false && now?.question != null }
        voice.answer(now!!.question!!, false); until("she stays") { now?.on == true }; push(); assertEquals(20.0, abs.place("one")!!.seconds, 0.0)
    }

    @Test fun folderPlaybackHasNoServerAndAnIoFailureCannotFinishIt() = test {
        val book = FolderBook(listOf(FolderTrack("Local.m4b", "track", 1024, TrackTags(1_000_000))), "Stories")
        h.recordings.updateFolder(h.accounts.current()!!, AudioScan(listOf(IndexedBook(book))))
        abs.requests.clear()
        listen("Local")
        assertEquals("sniff-folder", player.currentMediaItem?.localConfiguration?.uri?.scheme)
        voice.goTo(185.0)
        until("known place") { h.heard(book.itemId).seconds == 185.0 }
        player.ms = 999_990
        player.fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        until("missing card") { now?.trouble == VoiceTrouble.FOLDER && h.recording(book.itemId).audio == DownloadState.GONE }
        assertFalse(now!!.on)
        assertFalse(now!!.ended)
        assertEquals(185.0, h.heard(book.itemId).seconds!!, .01)
        assertFalse(h.heard(book.itemId).dirty)
        h.audio.setAudio(h.key, book.itemId, DownloadState.READY)
        voice.toggle()
        until("resume after recovery") { now?.on == true && player.ms == 185_000L }
        assertTrue(abs.requests.isEmpty())
    }

    @Test fun stalePlayerErrorAfterRebindLetsHerRetryWithoutAnotherScan() = test {
        val book = FolderBook(listOf(FolderTrack("Local.m4b", "track", 1024, TrackTags(1_000_000))), "Stories")
        h.recordings.updateFolder(h.accounts.current()!!, AudioScan(listOf(IndexedBook(book))))
        listen("Local")
        player.fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, codes.noli.sniffreader.data.folder.AudioUnavailable { false })
        until("old player halted") { now?.on == false }
        settle()
        assertNull(now?.trouble)
        assertEquals(DownloadState.READY, h.recording(book.itemId).audio)
        voice.toggle()
        until("play new copy") { now?.on == true }
    }

    @Test fun failedCardSeekResumesAtLastVerifiedPlace() = test {
        val book = FolderBook(listOf("a", "b").map { FolderTrack("Local/$it.mp3", it, 100, TrackTags(500_000)) }, "Stories")
        h.recordings.updateFolder(h.accounts.current()!!, AudioScan(listOf(IndexedBook(book))))
        listen("Local")
        voice.goTo(185.0)
        until("last good place") { h.heard(book.itemId).seconds == 185.0 }
        player.bufferSeek = true
        voice.goTo(640.0)
        until("waiting for track two") { player.index == 1 && player.playbackState == Player.STATE_BUFFERING }
        assertEquals(185.0, h.heard(book.itemId).seconds!!, .01)
        player.fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        until("missing track") { now?.trouble == VoiceTrouble.FOLDER }
        voice.skip(30)
        settle()
        assertEquals(185.0, h.heard(book.itemId).seconds!!, .01)
        voice.close()
        until("closed") { now == null }
        h.audio.setAudio(h.key, book.itemId, DownloadState.READY)
        player.bufferSeek = false
        listen("Local")
        assertEquals(0, player.index)
        assertEquals(185_000L, player.ms)
        voice.goTo(700.0)
        until("second file ready") { h.heard(book.itemId).seconds == 700.0 }
        player.ms = 430_000L // A clean end 70 seconds before the file's metadata estimate.
        player.end()
        until("finished") { now?.ended == true }
        assertEquals(ReadStatus.FINISHED, h.heard(book.itemId).status)
    }

    @Test fun `several files are one recording`() = test {
        listen("Alone"); assertEquals(4, player.mediaItemCount)
        voice.goTo(600.0); until("the third file") { player.index == 2 && player.ms == 100_000L }
        reads(10); until("saved as one time") { h.heard("solo").seconds == 610.0 }
        voice.chapter(-1); until("back to its chapter") { h.heard("solo").seconds == 500.0 && player.index == 2 && player.ms == 0L }
        voice.skip(-30); until("into the file before") { h.heard("solo").seconds == 470.0 && player.index == 1 && player.ms == 220_000L }
        voice.forSession().seekToNext(); until("a headset skips 30 s") { h.heard("solo").seconds == 500.0 }
    }

    @Test fun `heard to the end`() = test {
        voice.listen(1); until("plays") { now?.on == true }
        voice.goTo(985.0); until("near the end") { h.heard("one").seconds == 985.0 }
        reads(10); until("finished") { h.heard("one").status == ReadStatus.FINISHED }
        assertTrue(now!!.on) // The credits go on.
        player.end(); until("over") { now?.ended == true }; assertFalse(now!!.on); assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
        voice.listen(1); until("from the start") { now?.on == true && player.ms == 0L }; assertFalse(now!!.ended)
        reads(10); until("heard again") { h.heard("one").status == ReadStatus.READING }; assertTrue(h.heard("one").isDone)
    }

    @Test fun readerDismissesOneEndWithoutTouchingTheSavedFinishOrANewerPlay() = test {
        listen("First")
        suspend fun dismiss(shown: Playing): Boolean {
            val result = scope.async { voice.dismissFinished(shown) }
            until("acknowledged") { result.isCompleted }
            return result.await()
        }
        assertFalse(dismiss(now!!))
        assertTrue(now!!.on)
        player.end(); until("finished") { now?.ended == true }
        val ended = now!!
        assertTrue(dismiss(ended))
        assertNull(now)
        assertEquals(ReadStatus.FINISHED, h.heard("one").status)
        assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
        listen("First")
        assertFalse(dismiss(ended))
        assertTrue(now!!.on)
        player.end(); until("finished again") { now?.ended == true }
        assertFalse(dismiss(ended))
        assertTrue(now!!.ended)
    }

    @Test fun `a file that ends before the server's length is still heard to the end`() = test {
        listen("First"); player.ms = 960_000; player.end(); until("over") { now?.ended == true }
        assertEquals(ReadStatus.FINISHED, h.heard("one").status); push(); assertTrue(abs.place("one")!!.finished)
    }

    @Test fun `only hearing it finishes it, not a jump`() = test {
        listen("First"); voice.goTo(998.0); until("near the end") { (h.heard("one").seconds ?: 0.0) > 980 }; assertEquals(989.5, h.heard("one").seconds!!, .1); assertEquals(ReadStatus.READING, h.heard("one").status)
        voice.pause(); until("paused") { now?.on == false }; voice.skip(30); settle(); assertEquals(ReadStatus.READING, h.heard("one").status)
    }

    @Test fun `on from the credits leads nowhere, and takes nothing back`() = test {
        listen("First"); player.ms = 985_000; reads(10); until("finished") { h.heard("one").status == ReadStatus.FINISHED }
        voice.skip(30); settle(); voice.pause(); until("paused") { now?.on == false }; voice.skip(30); voice.chapter(1); repeat(3) { settle() }; assertEquals(ReadStatus.FINISHED, h.heard("one").status)
        voice.skip(-30); until("back is back") { h.heard("one").status == ReadStatus.READING && h.heard("one").seconds == 970.0 }
    }

    @Test fun `with a full disk the voice goes on, and saves when there's room`() = test {
        listen("First"); player.ms = 985_000; h.dao.beforeSave = { throw java.io.IOException("disk full") }; reads(10); assertTrue(now!!.on); assertEquals(ReadStatus.NOT_STARTED, h.heard("one").status)
        h.dao.beforeSave = {}; reads(10); until("finished") { h.heard("one").status == ReadStatus.FINISHED }; assertTrue(now!!.on)
    }

    @Test fun `it's only over once that's saved`() = test {
        listen("First"); h.dao.beforeSave = { throw java.io.IOException("disk full") }; player.ms = 999_000; player.end(); repeat(4) { settle() }
        assertFalse(now!!.ended); assertEquals(ReadStatus.NOT_STARTED, h.heard("one").status); h.dao.beforeSave = {}; pass(10_000); until("over") { now?.ended == true }
        assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
    }

    @Test fun `play from a headset while it plays changes nothing`() = test {
        listen("First"); reads(20); player.ms += 6_000; voice.forSession().play(); repeat(3) { settle() }; assertEquals(26_000, player.ms); assertTrue(now!!.on)
    }

    @Test fun `a pause doesn't use up the minutes`() = test {
        listen("First"); voice.stopAfter(StopAfter.MIN_15); settle(); reads(300); voice.pause(); until("paused") { now?.on == false }
        pass(3_600_000); voice.toggle(); until("plays on") { now?.on == true }; reads(300); assertTrue(now!!.on)
        repeat(40) { if (now!!.on) reads(10) }; until("after ten more minutes") { now?.on == false }; assertTrue(h.heard("one").seconds!! in 880.0..930.0)
    }

    @Test fun `another book ends the first one, with its place`() = test {
        listen("First"); reads(20); player.ms += 3_000
        listen("Another"); assertEquals(23.0, h.heard("one").seconds!!, 0.0); assertEquals("other", now!!.itemId); assertEquals("other", h.listening.playing)
    }

    @Test fun `it stops after a while, or at the end of the chapter, once`() = test {
        listen("First"); voice.stopAfter(StopAfter.MIN_15); settle()
        repeat(91) { if (now!!.on) reads(10) }
        until("stopped after 15 min") { now?.on == false }; assertEquals(StopAfter.NEVER, now!!.stopAfter); assertTrue(h.heard("one").seconds!! in 890.0..925.0)
        voice.goTo(230.0); until("moved") { h.heard("one").seconds == 230.0 }; voice.toggle(); until("plays") { now?.on == true }
        voice.stopAfter(StopAfter.CHAPTER); settle()
        repeat(200) { if (player.playWhenReady) { player.ms += 100; pass(100); settle() } }
        until("stopped at the chapter") { now?.on == false }; assertEquals(250.0, h.heard("one").seconds!!, .3)
    }

    @Test fun `trouble is named, and a second try starts afresh`() = test {
        listen("First"); player.fail(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED); until("format") { now?.trouble == VoiceTrouble.FORMAT }
        voice.toggle(); until("again") { now?.on == true }; assertNull(now!!.trouble)
        player.fail(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED); until("offline") { now?.trouble == VoiceTrouble.OFFLINE }; assertFalse(now!!.on)
    }

    @Test fun `a server that's starting up isn't a recording that's gone`() = test {
        for ((code, what) in listOf(503 to VoiceTrouble.OTHER, 404 to VoiceTrouble.GONE)) {
            if (now?.on != true) { voice.listen(1); until("plays") { now?.on == true } }
            val spec = androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://x"))
            player.fail(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(code, "", null, emptyMap(), spec, ByteArray(0)))
            until("$code") { now?.trouble == what }
        }
    }

    @Test fun `the device lets it go on asleep only while it reads`() = test {
        listen("First"); assertEquals(listOf("begin"), nights); voice.pause(); until("paused") { now?.on == false }; assertEquals("end", nights.last())
        h.audio.setAudio(h.key, "one", codes.noli.sniffreader.data.local.DownloadState.READY); voice.toggle(); until("plays") { now?.on == true }; assertEquals("begin", nights.last())
        h.settings.update { it.copy(listening = it.listening.copy(asleep = false)) }; voice.pause(); until("paused") { now?.on == false }; nights.clear()
        voice.toggle(); until("plays") { now?.on == true }; assertEquals(listOf("end"), nights)
    }

    @Test fun `faster, and it stays that way`() = test {
        listen("First"); voice.speed(1.5f); until("faster") { player.playbackParameters.speed == 1.5f }
        voice.close(); until("closed") { now == null }; listen("Another"); assertEquals(1.5f, player.playbackParameters.speed)
    }
}

/** A player whose time the test moves. */
@OptIn(UnstableApi::class)
class FakePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
    private var items = listOf<MediaItem>()
    var index = 0; private set
    var ms = 0L
    private var on = false
    private var what = Player.STATE_IDLE
    private var error: PlaybackException? = null
    private var speed = PlaybackParameters.DEFAULT

    override fun getState(): State = State.Builder().setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
        .setPlaylist(items.map { MediaItemData.Builder(it.mediaId).setMediaItem(it).setIsSeekable(true).build() }).setCurrentMediaItemIndex(if (items.isEmpty()) C.INDEX_UNSET else index)
        .setContentPositionMs { ms }.setPlayWhenReady(on, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).setPlaybackParameters(speed)
        .setPlaybackState(if (items.isEmpty() && what != Player.STATE_IDLE) Player.STATE_ENDED else what).setPlayerError(error).build()

    private fun done(change: () -> Unit): ListenableFuture<*> { change(); return Futures.immediateVoidFuture() }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = done { on = playWhenReady }
    override fun handlePrepare() = done { what = Player.STATE_READY; error = null }
    override fun handleStop() = done { what = Player.STATE_IDLE }
    override fun handleRelease() = done {}
    override fun handleSetPlaybackParameters(p: PlaybackParameters) = done { speed = p }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = done { items = mediaItems; index = 0; ms = 0; if (what == Player.STATE_ENDED) what = Player.STATE_READY }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = done { items = items.filterIndexed { i, _ -> i !in fromIndex until toIndex }; index = 0; ms = 0 }
    var bufferSeek = false
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = done { index = mediaItemIndex; ms = positionMs; if (bufferSeek) what = Player.STATE_BUFFERING else if (what == Player.STATE_ENDED) what = Player.STATE_READY }
    fun end() { what = Player.STATE_ENDED; invalidateState() }
    fun fail(code: Int, why: Throwable? = null) { what = Player.STATE_IDLE; error = PlaybackException("trouble", why, code); invalidateState() }
}
