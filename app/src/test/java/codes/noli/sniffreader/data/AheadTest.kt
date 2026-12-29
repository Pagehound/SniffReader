package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.data.folder.IndexedBook
import codes.noli.sniffreader.domain.FolderBook
import codes.noli.sniffreader.domain.FolderTrack
import codes.noli.sniffreader.domain.TrackTags
import codes.noli.sniffreader.domain.isFolderAudio
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.HeardEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.Heard
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Pieces
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Words
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.math.abs
import kotlin.random.Random

/** Listening to recordings beforehand. Two books of 2,400 words, read at 2.5 words a second after 20 s of credits: 1,000 s each. */
@RunWith(AndroidJUnit4::class)
class AheadTest {
    private val r = Random(3)
    private val vocabulary = List(900) { n -> "bdfghklmnprst".let { c -> "${c[n % 13]}${"aeiou"[n % 5]}${c[n / 13 % 13]}${"aeiou"[n / 65 % 5]}${if (n > 400) "n" else ""}" } }
    private inner class Words2(val id: Long) : BookWords {
        val chapters = List(4) { List(600) { vocabulary[(900 * r.nextDouble() * r.nextDouble()).toInt()] }.joinToString(" ") }
        val all = chapters.flatMap(Words::of)
        override val text = BookText(chapters)
        @Volatile override var checksum = "v1-$id"
        override suspend fun place(word: Int) = Place("""{"word":$word}""", 1 + word / 600, word.toDouble() / all.size)
        override suspend fun spot(word: Int) = text.chapterOf(word) to ChapterSpot(0.0)
        override suspend fun word(place: Place): Int? = JSONObject(place.locatorJson).optInt("word", -1).takeIf { it >= 0 }
        override suspend fun word(record: ServerRecord): Int? = null
        override suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?) = IntRange.EMPTY
    }
    private val books = mapOf(1L to Words2(1), 2L to Words2(2))
    private fun second(word: Int) = 20 + word * .4
    private var missingText = false
    private var missingTrack = false
    private val texts = object : Texts { override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T? =
        if (missingText) null else books[bookId]?.let { use(it) } }

    /** Each piece it listened to: the recording and the second. */
    private val listened = ArrayList<Pair<String, Double>>()
    private var samples = 0; private var rested = 0
    @Volatile private var before: suspend (RecordingEntity, Double) -> Unit = { _, _ -> }
    @Volatile private var hers = false
    private fun words(r: RecordingEntity, start: Double, seconds: Double) = books.getValue(if (r.itemId == "one" || r.itemId.isFolderAudio) 1L else 2L).all.let { all -> all.indices.filter { second(it) >= start && second(it) < start + seconds }.map { Heard(if (it % 10 == 9) "zzz" else all[it], second(it)) } }
    private val ears = object : Ears {
        override suspend fun hear(r: RecordingEntity, start: Double, seconds: Double): List<Heard> { if (missingTrack) throw AudioUnavailable(); samples++; return words(r, start, seconds) }
        override suspend fun ahead(r: RecordingEntity, start: Double, seconds: Double, gentle: Boolean): List<Heard>? {
            assertEquals(!charging, gentle)
            listened += r.itemId to start
            before(r, start)
            return if (hers) null else words(r, start, seconds)
        }
        override suspend fun rest() { rested++ }
    }

    private val h = Harness(FakeCwa().apply { add(FakeCwa.Book(1, "First"), FakeCwa.Book(2, "Second")) })
    private val abs = h.abs.apply { add(FakeAbs.Item("one", "First"), FakeAbs.Item("two", "Second", ino = "21")) }
    private var places = Places.TOGETHER
    private var busy = false; private var clock = 1_000_000_000L
    private val power = MutableStateFlow(AnalysisPower(pluggedIn = true, allowOnBattery = true))
    private var charging: Boolean
        get() = power.value.pluggedIn
        set(value) { power.value = power.value.copy(pluggedIn = value) }
    private val together = Together(h.dao, h.audio, h.accounts, h.progress, h.listening, ears, texts, { places }, h.queue::push)
    private val ahead = Ahead(h.dao, h.audio, h.accounts, ears, texts, { places }, { busy }, together) { clock }
    private var last = 0L
    private val jobs = AheadJobs(ahead, h.queue, h.accounts, power, { last }, { last = it }) { clock }

    @Before fun ready() = runBlocking {
        h.signInAndSync(); h.runDownloads(); h.addAudiobooks()
        for ((item, book) in listOf("two" to 2L, "one" to 1L)) { assertTrue(together.prove(book)); h.audio.setAudio(h.key, item, DownloadState.READY); hear(item, 400.0) }
        samples = 0; h.queue.ahead.clear()
    }
    @After fun close() { h.close() }

    private suspend fun hear(item: String, second: Double) { assertNotNull(h.listening.heard(item, second, h.begin(item))) }
    private suspend fun rows(item: String): List<codes.noli.sniffreader.data.local.HeardPiece> = h.recording(item).proofOf?.let { h.audio.pieces(h.key, item, it) }.orEmpty()
    private suspend fun of(item: String) = Pieces.of(AudioText.files(h.recording(item).files))
    private suspend fun run(ms: Long = 1_000_000) = ahead.run(ms, charging)

    private suspend fun pairFolder(): String {
        h.recordings.separate(1)
        h.audio.setAudio(h.key, "two", DownloadState.ABSENT)
        val local = FolderBook(listOf(FolderTrack("Ann Author - First.m4b", "a", 100, TrackTags(1_000_000))), "Books")
        h.recordings.updateFolder(h.accounts.current()!!, AudioScan(listOf(IndexedBook(local))))
        assertEquals(1L, h.recording(local.itemId).bookId)
        abs.requests.clear()
        return local.itemId
    }

    @Test fun queuedLocalWorkCannotRunOnAnotherEditionOrStream() = runBlocking {
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        abs.requests.clear()
        assertEquals(Arranged.DONE, together.arrange(1, expected = "folder:old", localOnly = true))
        h.audio.setAudio(h.key, "one", DownloadState.ABSENT)
        assertEquals(Arranged.DONE, together.arrange(1, expected = "one", localOnly = true))
        assertTrue(abs.requests.isEmpty())
        assertEquals(0, samples)
        assertEquals(Proof.UNKNOWN, h.recording("one").proof)
    }

    @Test fun missingEpubWhenStartingLocalAnalysisKeepsTheRequest() = runBlocking {
        val item = pairFolder()
        h.accounts.useFolder("tree:Books", "Books")
        h.audio.changeAnalysis(h.recording(item).target, AnalysisMode.REQUESTED, false)
        missingText = true
        assertEquals(0, run().saved)
        assertEquals(Proof.UNKNOWN, h.recording(item).proof)
        assertEquals(AnalysisMode.REQUESTED, h.recording(item).analysisMode)
        missingText = false
        assertTrue(run().saved > 0)
        assertEquals(Proof.PROVEN, h.recording(item).proof)
    }

    @Test fun missingTrackDuringPageLookupOffersFolderRecovery() = runBlocking {
        val item = pairFolder()
        assertTrue(together.prove(1))
        val place = books.getValue(1).place(1100)
        h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, place) }
        missingTrack = true
        assertEquals(Followed.FOLDER, together.audioFollows(1, asked = true))
        assertEquals(DownloadState.GONE, h.recording(item).audio)
    }

    @Test fun folderProofAnalysisFollowingAndUndoStayLocal() = runBlocking {
        val item = pairFolder()
        assertTrue(h.heard(item).hydrated)
        assertTrue(together.prove(1))
        hear(item, 400.0)
        assertTrue(run().saved > 0)
        assertEquals(Proof.PROVEN, h.recording(item).proof)
        val place = books.getValue(1).place(150)
        h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, place) }
        assertEquals(Followed.DONE, together.audioFollows(1, asked = true))
        assertEquals(second(150), h.heard(item).seconds!!, .3)
        assertFalse(h.heard(item).dirty)
        assertTrue(together.audioGoesBack(1))
        assertEquals(400.0, h.heard(item).seconds!!, .3)
        assertTrue(h.heard(item).hydrated)
        assertFalse(h.heard(item).dirty)
        hear(item, second(700))
        assertEquals(Followed.DONE, together.pageFollows(1, asked = true))
        assertTrue(abs(700 - JSONObject(h.dao.state(h.key, 1)!!.toState().locatorJson!!).getInt("word")) <= 1)
        assertTrue(abs.requests.isEmpty())
        assertFalse(item in h.queue.listening)
    }

    @Test fun retiredHandleDuringAnalysisLeavesTheReboundTrackAvailable() = runBlocking {
        val item = pairFolder()
        assertTrue(together.prove(1))
        hear(item, 400.0)
        before = { _, _ -> throw AudioUnavailable { false } }
        assertEquals(0, run().saved)
        assertEquals(DownloadState.READY, h.recording(item).audio)
        assertTrue(rows(item).all { it.tries == 0 })
        assertEquals(Proof.PROVEN, h.recording(item).proof)
        before = { _, _ -> }
        assertTrue(run().saved > 0)
    }

    @Test fun missingFolderDuringAnalysisCanResumeWithoutFailedPieces() = runBlocking {
        val item = pairFolder()
        assertTrue(together.prove(1))
        hear(item, 400.0)
        before = { _, _ -> throw AudioUnavailable() }
        run()
        assertEquals(DownloadState.GONE, h.recording(item).audio)
        assertEquals(Proof.PROVEN, h.recording(item).proof)
        assertTrue(rows(item).all { it.tries == 0 })
        assertEquals(400.0, h.heard(item).seconds!!, .3)
        before = { _, _ -> }
        h.audio.setAudio(h.key, item, DownloadState.READY)
        assertTrue(run().saved > 0)
        assertTrue(abs.requests.isEmpty())
    }

    @Test fun `the light rounds first, the last used book first, from her place on, and the rest on a charger`() = runBlocking {
        charging = false; assertEquals(Ahead.Run(Ahead.End.DONE, 18), run())
        assertEquals(List(9) { "one" } + List(9) { "two" }, listened.map { it.first }); assertEquals(listOf(448.0, 560.0, 672.0, 784.0, 896.0, 0.0, 112.0, 224.0, 336.0), listened.take(9).map { it.second })
        assertFalse(ahead.isDue(whole = false)); assertTrue(ahead.isDue(whole = true)); assertEquals(1, rested)
        charging = true; listened.clear(); assertEquals(Ahead.Run(Ahead.End.DONE, 2 * (of("one").size - 9)), run()); assertEquals("one" to 392.0, listened.first()); assertFalse(ahead.isDue(whole = true))
        assertEquals(of("one").size, rows("one").count { it.isDone }); assertEquals(0, run().saved)
    }

    @Test fun `not what's apart, not proven, not here, finished or not begun`() = runBlocking {
        suspend fun due() = ahead.isDue(whole = true)
        assertTrue(due()); places = Places.APART; assertFalse(due()); places = Places.TOGETHER; h.audio.setAudio(h.key, "two", DownloadState.ABSENT)
        assertTrue(due()); h.audio.setAudio(h.key, "one", DownloadState.ABSENT); assertFalse(due()); h.audio.setAudio(h.key, "one", DownloadState.READY); assertTrue(due())
        h.listening.markFinished(1); assertFalse(due())
    }

    @Test fun `an on-device match can open a passage twice before a direct turn takes precedence`() = runBlocking {
        run()
        samples = 0
        places = Places.ASK
        val words = books.getValue(1)
        h.listening.markUnread(1)
        val old = words.place(700)
        h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, old) }
        hear("one", second(1_333))
        h.now += 10_000
        repeat(2) { index ->
            h.library.openFile(1, deferOpened = true)
            val reader = h.progress.open(1, this)!!
            assertNotNull(together.openPassage(reader, "one", false))
            h.library.notePairedOpen(reader)
            val shown = reader.listeningPage!!
            assertTrue(abs(words.word(shown)!! - 1_333) <= 1)
            reader.landed(reader.target.value!!, shown)
            if (index == 0) {
                assertTrue(reader.follow())
                assertNull(reader.listeningPage)
            } else {
                assertTrue(reader.turn())
                reader.report(words.place(1_500))
            }
            reader.close()
        }
        val again = h.progress.open(1, this)!!
        assertNull(together.openPassage(again, "one", false))
        assertEquals(words.place(1_500).locatorJson, (again.target.value!!.at as OpenAt.Local).locatorJson)
        places = Places.APART
        assertNull(together.openPassage(again, "one", true))
        h.now += 1000
        h.library.notePairedOpen(again)
        assertEquals(h.now, h.dao.book(h.key, 1)!!.lastOpenedAt)
        again.close()
        assertEquals(0, samples)
    }

    @Test fun `what's known is used instead of listening`() = runBlocking {
        run(); samples = 0; val all = books.getValue(1).all
        for (word in listOf(150, 700, 1_333, 2_390)) {
            h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, runBlocking { books.getValue(1).place(word) }) }
            assertEquals(Followed.DONE, together.audioFollows(1, asked = true)); assertEquals("$word of ${all.size}", second(word), h.heard("one").seconds!!, .3)
            if (word < 2_100) hear("one", second(word) + 100); assertEquals(Followed.DONE, together.pageFollows(1, asked = true)); assertTrue(abs(JSONObject(h.dao.state(h.key, 1)!!.toState().locatorJson!!).getInt("word") - word - (if (word < 2_100) 250 else 0)) <= 1)
        }
        assertEquals(0, samples)
        // It helps with what's streamed, too.
        h.audio.setAudio(h.key, "one", DownloadState.ABSENT); assertNotNull(together.known(1)); assertEquals(0, samples)
    }

    @Test fun `with the light round alone one sample is enough, and nothing between two pieces is taken for known`() = runBlocking {
        charging = false; run(); samples = 0; var n = 0
        for (word in 60..2_300 step 107) {
            h.progress.change(h.accounts.current()!!, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, runBlocking { books.getValue(1).place(word) }) }
            assertEquals(Followed.DONE, together.audioFollows(1, asked = true)); assertEquals("$word", second(word), h.heard("one").seconds!!, .5); n++
        }
        assertTrue("$samples samples for $n", samples <= n + 1)
    }

    @Test fun `she needs the ear, or a page is on the screen`() = runBlocking {
        before = { _, _ -> if (listened.size == 4) hers = true }; assertEquals(Ahead.Run(Ahead.End.HERS, 3), run()); assertEquals(3, rows("one").size) // The fourth isn't even begun.
        hers = false; before = { _, _ -> if (listened.size == 7) busy = true }; assertEquals(Ahead.Run(Ahead.End.HERS, 3), run()); assertEquals(6, rows("one").count { it.isDone }); listened.clear(); assertEquals(Ahead.End.HERS, run().end); assertTrue(listened.isEmpty())
    }

    @Test fun `stopped in an orderly way it leaves nothing, and killed it tries once more`() = runBlocking {
        val there = CompletableDeferred<Unit>(); before = { _, _ -> if (listened.size == 3) { there.complete(Unit); CompletableDeferred<Unit>().await() } }
        val job = launch(Dispatchers.Default) { run() }; there.await(); job.cancelAndJoin(); assertEquals(2, rows("one").size); assertTrue(rows("one").all { it.isDone }); assertNull(ahead.active.value)
        // Killed: the row that was begun is still there.
        before = { _, _ -> }; val r = h.recording("one"); val p = of("one").first { it.at == 672.0 }
        h.audio.putHeard(HeardEntity(h.key, "one", r.proofOf!!, p.number, 1, null)); listened.clear(); run(); assertTrue("one" to 672.0 in listened); assertTrue(rows("one").first { it.piece == p.number }.isDone)
        h.audio.putHeard(HeardEntity(h.key, "one", r.proofOf, p.number, 2, null)); listened.clear(); assertEquals(0, run().saved); assertTrue(listened.isEmpty()); assertFalse(ahead.isDue(true))
    }

    @Test fun `removed while it runs, and nothing is fetched or left`() = runBlocking {
        before = { r, _ -> if (listened.size == 3 && r.itemId == "one") { h.audio.setAudio(h.key, "one", DownloadState.ABSENT); throw IOException("not here") } }
        run(); assertEquals(3, listened.count { it.first == "one" }); assertEquals(2, rows("one").size); assertTrue(rows("two").size > 60)
    }

    @Test fun `a file that can't be read gets its mark, and the others go on`() = runBlocking {
        abs.items["one"] = abs.items["one"]!!.copy(updatedAt = 9, tracks = 4); h.recordings.sync(); assertTrue(together.prove(1)); assertEquals(Proof.PROVEN, h.recording("one").proof); h.audio.setAudio(h.key, "one", DownloadState.READY)
        before = { r, at -> if (r.itemId == "one" && at >= 250 && at < 500) throw IOException("can't") }
        run(); val rows = rows("one"); assertEquals(listOf(-2), rows.map { it.piece }.filter { it < 0 }); val pieces = of("one"); assertTrue(pieces.filter { it.file == 1 }.none { p -> rows.any { it.piece == p.number && it.isDone } }); assertEquals(pieces.count { it.file != 1 }, rows.count { it.isDone })
        assertFalse(ahead.isDue(true)); listened.clear(); run(); assertTrue(listened.isEmpty())
        // It's downloaded again.
        h.audio.clearTries(h.key, "one"); before = { _, _ -> }; assertTrue(ahead.isDue(true)); run(); assertEquals(pieces.size, rows("one").count { it.isDone })
    }

    @Test fun `other words, other files and another book - nothing of the old ones is ever used`() = runBlocking {
        before = { _, _ -> if (listened.size == 5) books.getValue(1).checksum = "v2-1" }; run(); assertEquals(4, rows("one").size) // The text changed while it listened.
        assertNull(together.known(1)); assertTrue(together.prove(1)); assertTrue(rows("one").isEmpty()); before = { _, _ -> }; run(); assertNotNull(together.known(1)); assertEquals(of("one").size, rows("one").size)
        // A run that ends late, after other words were proven.
        val old = h.recording("one"); books.getValue(1).checksum = "v3-1"; assertTrue(together.prove(1)); assertFalse(h.audio.saveHeard(HeardEntity(h.key, "one", old.proofOf!!, 1, 1, ByteArray(6)), old.target)); assertNull(together.known(1))
        run(); abs.items["one"] = abs.items["one"]!!.copy(updatedAt = 12, tracks = 2); h.recordings.sync(); assertNull(together.known(1)); assertEquals(0, h.audio.countHeard(h.key, "one", old.proofOf))
        assertTrue(rows("two").isNotEmpty()); h.recordings.separate(2); assertEquals(Proof.UNKNOWN, h.recording("two").proof); assertNull(together.known(2))
        h.library.removeAudiobooks(); kotlinx.coroutines.withContext(Dispatchers.IO) { h.db.query("SELECT COUNT(*) FROM heard", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun `two jobs, one at a time`() = runBlocking {
        jobs.look(); assertEquals(listOf(false to 60_000L, true to 0L), h.queue.ahead.toList())
        val there = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>(); before = { _, _ -> there.complete(Unit); go.await() }
        val first = async(Dispatchers.Default) { jobs.run(onCharger = true) }
        there.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { jobs.run(onCharger = true) }
        assertFalse(second.isCompleted)
        go.complete(Unit)
        first.await()
        second.await()
        // Everything is done, so nothing is queued.
        h.queue.ahead.clear(); jobs.look(); assertTrue(h.queue.ahead.isEmpty())
    }

    @Test fun `charging starts as soon as the interrupted Gentle job releases the decoder`() = runBlocking {
        charging = false
        val cleaning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        before = { _, _ ->
            if (listened.size == 1) {
                charging = true
                try { awaitCancellation() } finally {
                    cleaning.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
            }
        }
        withTimeout(5_000) {
            val gentle = async { jobs.run(onCharger = false) }
            cleaning.await()
            val plugged = async(start = CoroutineStart.UNDISPATCHED) { jobs.run(onCharger = true) }
            try {
                assertFalse(plugged.isCompleted)
                assertEquals(1, listened.size)
            } finally { release.complete(Unit) }
            gentle.await()
            plugged.await()
        }
        assertEquals(listened[0], listened[1])
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }

    @Test fun `battery analysis is opt in and survives changing other settings`() = runBlocking {
        assertFalse(h.settings.listening().analyzeOnBattery)
        h.settings.update { it.copy(listening = it.listening.copy(analyzeOnBattery = true)) }
        h.settings.update { it.copy(listening = it.listening.copy(speed = 1.5f)) }
        assertTrue(h.settings.listening().analyzeOnBattery)
        h.settings.update { it.copy(listening = it.listening.copy(analyzeOnBattery = false)) }
        assertFalse(h.settings.listening().analyzeOnBattery)
    }

    @Test fun `starting unplugged with Off retires an old Gentle timer and readies the next charge`() = runBlocking {
        h.queue.ahead(h.key, false, 60_000)
        val startup = flowOf(AnalysisPower(pluggedIn = false, allowOnBattery = false))
        AheadJobs(ahead, h.queue, h.accounts, startup, { last }, { last = it }) { clock }.watchPower()
        assertEquals(listOf(true to 0L), h.queue.ahead.toList())
        assertTrue(listened.isEmpty())
    }

    @Test fun `a brief plug during Gentle cleanup cannot start a second burst in the same job`() = runBlocking {
        charging = false
        val began = clock
        before = { _, _ ->
            if (listened.size == 1) {
                clock += 60_000
                charging = true
                try { awaitCancellation() } finally { charging = false }
            }
        }
        withTimeout(5_000) { jobs.run(onCharger = false) }
        assertEquals(1, listened.size)
        assertEquals(1, rested)
        assertEquals(began, last)
        assertTrue(rows("one").isEmpty())
        assertTrue(h.queue.ahead.contains(false to 119 * 60_000L))
        assertTrue(h.queue.ahead.contains(true to 0L))
        jobs.run(onCharger = false)
        assertEquals(1, listened.size)
    }

    @Test fun `default Off preserves the charger job when the cable is pulled just before dispatch`() = runBlocking {
        power.value = AnalysisPower(pluggedIn = false, allowOnBattery = false)
        jobs.run(onCharger = true)
        assertEquals(listOf(true to 0L), h.queue.ahead.toList())
        assertTrue(listened.isEmpty())
    }

    @Test fun `off means even Analyze and an old job wait for a plug, then every run continues immediately`() = runBlocking {
        power.value = AnalysisPower(pluggedIn = false, allowOnBattery = false)
        jobs.change(status().target, AnalysisAction.START)
        assertEquals(AnalysisStage.CHARGE, status().stage)
        assertEquals(listOf(true to 0L), h.queue.ahead.toList())
        jobs.run(onCharger = charging)
        assertTrue(listened.isEmpty())
        assertEquals(0L, last)
        charging = true
        before = { _, _ -> clock += 60_000 }
        repeat(3) {
            h.queue.ahead.clear()
            jobs.run(onCharger = charging)
            assertEquals((it + 1) * 8, listened.size)
            assertEquals(listOf(true to 0L), h.queue.ahead.toList())
            assertEquals(0L, last)
        }
    }

    @Test fun `unplugging during a light piece stops the charger budget and undoes the attempt`() = runBlocking {
        power.value = AnalysisPower(pluggedIn = true, allowOnBattery = false)
        before = { _, _ -> if (listened.size == 2) { charging = false; awaitCancellation() } }
        withTimeout(5_000) { jobs.run(onCharger = charging) }
        assertEquals(2, listened.size)
        assertEquals(1, rows("one").size)
        assertTrue(rows("one").single().isDone)
        assertEquals(AnalysisStage.CHARGE, status().stage)
        assertNull(jobs.active.value)
        assertEquals(listOf(true to 0L), h.queue.ahead.toList())
        charging = true
        before = { _, _ -> }
        jobs.run(onCharger = charging)
        assertEquals(listened[1], listened[2])
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }

    @Test fun `turning off gentle stops a match check without losing the request or failing the book`() = runBlocking {
        power.value = AnalysisPower(pluggedIn = false, allowOnBattery = true)
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        jobs.change(status().target, AnalysisAction.START)
        assertEquals(AnalysisStage.BATTERY, status().stage)
        before = { _, _ ->
            assertEquals(AnalysisStage.CHECKING, jobs.active.value!!.analysis.stage)
            power.value = power.value.copy(allowOnBattery = false)
            awaitCancellation()
        }
        withTimeout(5_000) { jobs.run(onCharger = charging) }
        assertEquals(AnalysisStage.CHARGE, status().stage)
        assertEquals(AnalysisMode.REQUESTED, h.recording("one").analysisMode)
        assertEquals(Proof.UNKNOWN, h.recording("one").proof)
        assertEquals(1, listened.size)
        assertTrue(rows("one").isEmpty())
        charging = true
        before = { _, _ -> }
        jobs.run(onCharger = charging)
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }

    @Test fun `plugging in interrupts a gentle burst and releases the whole book immediately`() = runBlocking {
        charging = false
        before = { _, _ ->
            if (listened.size == 2) { charging = true; awaitCancellation() }
        }
        withTimeout(5_000) { jobs.run(onCharger = charging) }
        assertEquals(1, rows("one").size)
        assertTrue(h.queue.ahead.contains(true to 0L))
        assertTrue(last > 0L)
        before = { _, _ -> }
        jobs.run(onCharger = charging)
        assertEquals(AnalysisStage.COMPLETE, status().stage)
        assertFalse(ahead.isDue(whole = true))
    }

    @Test fun `four minutes in two hours on battery`() = runBlocking {
        charging = false; before = { _, _ -> clock += 60_000 }; h.queue.ahead.clear(); val began = clock
        jobs.run(onCharger = charging); assertEquals(4, listened.size); assertEquals(began, last); assertEquals(listOf(false to began + 2 * 3_600_000 - clock, true to 0L), h.queue.ahead.toList())
        // Whoever asks before that: it isn't done, only queued for later.
        h.queue.ahead.clear(); jobs.run(onCharger = charging); assertEquals(4, listened.size); assertEquals(false, h.queue.ahead.first().first); assertTrue(h.queue.ahead.first().second > 3_600_000)
        clock += 3 * 3_600_000; jobs.run(onCharger = charging); assertEquals(8, listened.size)
        // On the charger at once, and longer.
        charging = true; h.queue.ahead.clear(); jobs.run(onCharger = charging); assertEquals(16, listened.size); assertEquals(0L, h.queue.ahead.first { it.first }.second)
        // Unplugged in the middle of a whole round.
        clock += 3 * 3_600_000; before = { _, _ -> }; charging = false; while (ahead.isDue(false)) { last = 0; jobs.run(onCharger = charging) }; charging = true; val n = listened.size; before = { _, _ -> if (listened.size == n + 3) charging = false }; jobs.run(onCharger = charging); assertEquals(n + 3, listened.size)
        // A clock that was set back doesn't stop it.
        last = clock + 90 * 3_600_000L; h.queue.ahead.clear(); jobs.look(); assertEquals(listOf(true to 0L), h.queue.ahead.toList())
    }

    @Test fun `a busy reader before the first sample costs no battery budget, and a removed ebook is skipped`() = runBlocking {
        charging = false; busy = true
        jobs.run(onCharger = false); assertEquals(0L, last)
        busy = false
        jobs.run(onCharger = false); assertEquals(clock, last)
        assertTrue(ahead.isDue(true)); h.dao.setDownloadState(h.key, 1, DownloadState.ABSENT); h.dao.setDownloadState(h.key, 2, DownloadState.ABSENT); assertFalse(ahead.isDue(true))
    }

    @Test fun `an interrupted match consumes its Gentle burst even when no piece was saved`() = runBlocking {
        charging = false
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        jobs.change(status().target, AnalysisAction.START)
        val began = clock
        before = { _, _ -> clock += 60_000; if (listened.size == 2) hers = true }
        jobs.run(onCharger = false)
        assertEquals(2, listened.size)
        assertTrue(rows("one").isEmpty())
        assertEquals(began, last)
        hers = false
        before = { _, _ -> }
        h.queue.ahead.clear()
        jobs.change(status().target, AnalysisAction.RESUME)
        jobs.run(onCharger = false)
        assertEquals(2, listened.size)
        assertTrue(h.queue.ahead.contains(false to 118 * 60_000L))
        clock += 118 * 60_000L
        jobs.run(onCharger = false)
        assertTrue(listened.size > 2)
    }

    @Test fun `a charging job dispatched just before unplug cannot borrow the Gentle budget`() = runBlocking {
        charging = false
        jobs.run(onCharger = true)
        assertTrue(listened.isEmpty())
        assertEquals(0L, last)
        assertTrue(h.queue.ahead.contains(true to 0L))
        assertTrue(h.queue.ahead.contains(false to 60_000L))
        charging = true
        jobs.run(onCharger = false)
        assertTrue(listened.isEmpty())
        jobs.run(onCharger = true)
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }

    @Test fun `nothing saved, nothing queued`() = runBlocking {
        before = { _, _ -> hers = true }; h.queue.ahead.clear(); jobs.run(onCharger = charging); assertTrue(h.queue.ahead.isEmpty())
        hers = false; before = { _, _ -> throw IOException("can't") }; jobs.run(onCharger = charging); assertTrue(h.queue.ahead.isEmpty())
    }

    private suspend fun status(reading: Boolean = true) = h.audio.analysisProgress(h.key, 1, reading, jobs.active, power, flowOf(busy)).first()!!

    @Test fun `an unread pair can be checked and analyzed without opening it or moving either place`() = runBlocking {
        h.audio.deleteState(h.key, "one")
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        h.audio.setAudio(h.key, "two", DownloadState.ABSENT)
        val page = h.dao.state(h.key, 1)
        assertFalse(ahead.isDue(true))
        val start = status(false)
        assertEquals(AnalysisStage.AVAILABLE, start.stage)
        jobs.change(start.target, AnalysisAction.START)
        assertEquals(AnalysisStage.QUEUED, status(false).stage)
        assertTrue(h.queue.ahead.contains(true to 0L))
        val stages = mutableListOf<AnalysisStage>()
        before = { _, _ -> stages.add(jobs.active.value!!.analysis.stage) }
        jobs.run(onCharger = charging)
        assertEquals(AnalysisStage.CHECKING, stages.first())
        assertEquals(AnalysisStage.RUNNING, stages.last())
        assertEquals(0, samples) // No streaming.
        assertEquals(Proof.PROVEN, h.recording("one").proof)
        assertEquals(AnalysisStage.COMPLETE, status(false).stage)
        assertEquals(100, status(false).percent) // Including the unspoken credits.
        assertEquals(page, h.dao.state(h.key, 1))
        assertNull(h.audio.state(h.key, "one"))
        assertNull(jobs.active.value)
    }

    @Test fun `pause one pair in the decoder, finish the other and resume only missing pieces`() = runBlocking {
        val started = status()
        before = { r, _ -> if (r.itemId == "one" && listened.size == 4) jobs.change(started.target, AnalysisAction.PAUSE) }
        run()
        val paused = status()
        assertEquals(AnalysisStage.PAUSED, paused.stage)
        assertEquals(3 * 100 / of("one").size, paused.percent)
        assertEquals(3, rows("one").size)
        assertEquals(of("two").size, rows("two").size)
        assertFalse(ahead.isDue(true))
        jobs.change(started.target, AnalysisAction.CANCEL) // Stale control.
        assertEquals(paused, status())
        jobs.change(paused.target, AnalysisAction.RESUME)
        listened.clear()
        assertEquals(of("one").size - 3, run().saved)
        assertEquals(100, status().percent)
    }

    @Test fun `cancel during a sample survives automatic scheduling and preserves both places and downloads`() = runBlocking {
        val at = h.heard("one")
        val page = h.dao.state(h.key, 1)
        before = { r, _ -> if (r.itemId == "one" && listened.size == 4) jobs.change(r.target, AnalysisAction.CANCEL) }
        run()
        assertEquals(AnalysisStage.CANCELED, status().stage)
        assertEquals(0, rows("one").size)
        assertFalse(ahead.isDue(true))
        assertEquals(at, h.heard("one"))
        assertEquals(page, h.dao.state(h.key, 1))
        assertEquals(DownloadState.READY, h.recording("one").audio)
        jobs.change(status().target, AnalysisAction.START)
        assertEquals(of("one").size, run().saved)
        h.recordings.separate(1)
        assertEquals(AnalysisMode.AUTO, h.recording("one").analysisMode)
    }

    @Test fun `light round waits for power and failed pieces never read as complete`() = runBlocking {
        charging = false
        run()
        assertEquals(AnalysisStage.CHARGE, status().stage)
        charging = true
        before = { _, _ -> throw IOException() }
        run()
        assertEquals(AnalysisStage.FAILED, status().stage)
        jobs.change(status().target, AnalysisAction.RETRY)
        before = { _, _ -> }
        run()
        assertEquals(100, status().percent)
    }

    @Test fun `pausing the initial check leaves that pair alone and lets the next one finish`() = runBlocking {
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        jobs.change(status().target, AnalysisAction.START)
        before = { r, _ -> if (r.itemId == "one") jobs.change(r.target, AnalysisAction.PAUSE) }
        run()
        assertEquals(Proof.UNKNOWN, h.recording("one").proof)
        assertEquals(AnalysisStage.PAUSED, status().stage)
        assertEquals(1, listened.count { it.first == "one" })
        assertEquals(of("two").size, rows("two").size)
    }

    @Test fun `pausing during a retry doesn't exhaust its attempts`() = runBlocking {
        val r = h.recording("one")
        val p = of("one").first { it.at == 448.0 }
        h.audio.putHeard(HeardEntity(h.key, "one", r.proofOf!!, p.number, 1, null))
        before = { recording, _ -> if (recording.itemId == "one") jobs.change(recording.target, AnalysisAction.PAUSE) }
        run()
        assertEquals(1, rows("one").single().tries)
        jobs.change(status().target, AnalysisAction.RESUME)
        before = { _, _ -> }
        assertEquals(of("one").size, run().saved)
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }

    @Test fun `a failed local match can be retried and an interrupted match never falls back to streaming`() = runBlocking {
        h.audio.setProof(h.key, "one", 1, Proof.UNKNOWN, null)
        jobs.change(status().target, AnalysisAction.START)
        before = { r, _ -> if (r.itemId == "one") throw IOException("unavailable") }
        run()
        assertEquals(AnalysisStage.FAILED, status().stage)
        before = { _, _ -> }
        jobs.change(status().target, AnalysisAction.RETRY)
        run()
        assertEquals(0, samples)
        assertEquals(AnalysisStage.COMPLETE, status().stage)
    }
}
