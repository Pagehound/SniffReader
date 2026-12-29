package codes.noli.sniffreader.listen

import android.content.Context
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.FakeAbs
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.pagehound.NativeMedia
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.AutoAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import okhttp3.OkHttpClient
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The audio on the device: fetched once, kept as long as she wants it. */
@RunWith(AndroidJUnit4::class)
class AudioStoreTest {
    private val h = Harness()
    // 7200 s in two files of 3600 s; and three short ones of a series.
    private val abs = h.abs.apply { add(FakeAbs.Item("long", "Long", tracks = 2, seconds = 7200.0, ino = "L"), FakeAbs.Item("a1", "A One", series = "A", number = "1", ino = "X"), FakeAbs.Item("a2", "A Two", series = "A", number = "2", ino = "Y"), FakeAbs.Item("b", "Bee", ino = "B")) }
    private lateinit var store: AudioStore

    @Before fun ready() = runBlocking {
        h.cwa.add(codes.noli.sniffreader.data.FakeCwa.Book(1, "First")); h.signInAndSync(); assertEquals(SyncResult.OK, h.addAudiobooks())
        store = AudioStore(ApplicationProvider.getApplicationContext<Context>(), File(h.root, "audio"), h.audio, h.absClient, h.accounts, h.absAccounts, h.files, h.dao, h.queue) { h.settings.listening().auto }
    }
    @After fun close() = h.close()

    private suspend fun states() = h.audio.recordings(h.key).associate { it.itemId to it.audio }
    private suspend fun auto(what: AutoAudio) { h.settings.update { it.copy(listening = it.listening.copy(auto = what)) }; store.apply() }
    private suspend fun download() = store.download(h.key)
    private suspend fun begin(id: String) { h.listening.heard(id, 20.0, h.begin(id)) }

    @Test fun `by default nothing comes by itself`() = runBlocking {
        begin("a1"); store.apply()
        assertEquals(setOf(DownloadState.ABSENT), states().values.toSet()); assertEquals(0, h.queue.audio); assertEquals(AudioResult.READY, download()); assertTrue(abs.sent.isEmpty())
    }

    @Test fun `what she asks for is fetched once, and is there without the server`() = runBlocking {
        store.get("long"); assertEquals(DownloadState.WAITING, states()["long"]); assertEquals(1, h.queue.audio)
        assertEquals(AudioResult.READY, download()); assertEquals(DownloadState.READY, states()["long"]); assertEquals(mapOf("L0" to FakeAbs.SIZE, "L1" to FakeAbs.SIZE), abs.sent)
        abs.override = { MockResponse(503) }
        store.get("long"); assertEquals(AudioResult.READY, download()); store.tidy(h.key); assertEquals(DownloadState.READY, states()["long"])
    }

    @Test fun `old downloaded tracks still play to the end with the old network disabled`() = runBlocking {
        store.get("long")
        assertEquals(AudioResult.READY, download())
        val r = h.recording("long")
        abs.requests.clear()
        store.native = NativeMedia(h.db, PagehoundClient(OkHttpClient(), h.accountData, PlainBox), h.accounts, h.files)
        for (file in AudioText.files(r.files)) {
            val place = store.place(h.absAccounts.current(), r.itemId, file)
            val spec = DataSpec.Builder().setUri(place.uri).setKey(place.key).build()
            val bytes = DataSourceInputStream(store.source().createDataSource(), spec).use { it.readBytes() }
            assertEquals(file.size, bytes.size.toLong())
        }
        assertTrue(abs.requests.isEmpty())
    }

    @Test fun `she removes it while the plan is being made`() = runBlocking {
        begin("a1"); var removing: kotlinx.coroutines.Job? = null
        val slow = AudioStore(ApplicationProvider.getApplicationContext<Context>(), File(h.root, "audio2"), h.audio, h.absClient, h.accounts, h.absAccounts, h.files, h.dao, h.queue) {
            if (removing == null) { removing = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { slowOne!!.remove("a1") }; kotlinx.coroutines.delay(200) }; AutoAudio.ALL
        }
        slowOne = slow; slow.apply(); removing!!.join()
        assertEquals(DownloadState.ABSENT, states()["a1"]); assertEquals(codes.noli.sniffreader.domain.Choice.REMOVED, h.recording("a1").choice); assertEquals(DownloadState.WAITING, states()["a2"])
    }
    private var slowOne: AudioStore? = null

    @Test fun `cut off, it goes on where it was`() = runBlocking {
        store.get("long"); abs.override = { if (it.target.endsWith("/L1")) MockResponse(503) else null }
        assertEquals(AudioResult.RETRY, download()); assertEquals(DownloadState.WAITING, states()["long"])
        assertEquals(null, store.downloading.first())
        assertEquals(50, store.saved(h.key, "long")!!.percent)
        assertEquals(false, store.saved(h.key, "long")!!.active)
        abs.override = { null }; assertEquals(AudioResult.READY, download()); assertEquals(FakeAbs.SIZE, abs.sent["L0"])
    }

    @Test fun `a single file shows progress before the first cache piece closes`() = runBlocking {
        store.get("b")
        val go = CountDownLatch(1)
        abs.override = {
            MockResponse.Builder().body(object : MockResponseBody {
                override val contentLength = FakeAbs.SIZE.toLong()
                override fun writeTo(sink: BufferedSink) {
                    sink.write(ByteArray(FakeAbs.SIZE / 2)).flush()
                    go.await(8, TimeUnit.SECONDS)
                    sink.write(ByteArray(FakeAbs.SIZE / 2))
                }
            }).build()
        }
        val running = async(Dispatchers.IO) { download() }
        try {
            val halfway = withTimeout(5_000) { store.downloading.first { it?.percent == 50 }!! }
            assertEquals(FakeAbs.SIZE / 2L, halfway.saved)
            assertEquals(DownloadState.WAITING, states()["b"])
        } finally { go.countDown() }
        assertEquals(AudioResult.READY, running.await())
        assertEquals(null, store.downloading.first())
    }

    @Test fun `progress includes a partially cached later track exactly once`() = runBlocking {
        // Read ahead only the last 30 minutes of the second file, plus the minute of overlap.
        store.readAhead("long", 5_400.0)
        val ahead = abs.sent.getValue("L1").toLong()
        assertEquals(null, store.downloading.first())
        store.get("long")
        val second = CountDownLatch(1); val go = CountDownLatch(1)
        abs.override = { if (it.target.endsWith("/L1")) { second.countDown(); go.await(5, TimeUnit.SECONDS) }; null }
        val running = async(Dispatchers.IO) { download() }
        try {
            assertTrue(second.await(5, TimeUnit.SECONDS))
            val progress = store.downloading.first()!!
            assertTrue(progress.active)
            assertEquals("long", progress.itemId)
            assertEquals(h.key, progress.accountKey)
            assertEquals(FakeAbs.SIZE * 2L, progress.total)
            assertEquals(FakeAbs.SIZE + ahead, progress.saved)
            assertEquals(75, progress.percent)
            assertEquals(0L, store.saved(h.key, "b")!!.saved)
        } finally { go.countDown() }
        assertEquals(AudioResult.READY, running.await())
        assertEquals(null, store.downloading.first())
        assertEquals(DownloadState.READY, states()["long"])
        assertEquals(FakeAbs.SIZE, abs.sent["L1"])
    }

    @Test fun `one the server won't give holds up no other`() = runBlocking {
        store.get("a1"); store.get("b"); abs.override = { if (it.target.endsWith("/X0")) MockResponse(404) else null }
        assertEquals(AudioResult.FAILED, download()); assertEquals(DownloadState.FAILED, states()["a1"]); assertEquals(DownloadState.READY, states()["b"])
        abs.override = { null }; store.apply(); assertEquals(DownloadState.WAITING, states()["a1"]); assertEquals(AudioResult.READY, download())
    }

    @Test fun `removed, it goes and doesn't come back by itself`() = runBlocking {
        auto(AutoAudio.ALL); assertEquals(AudioResult.READY, download()); assertEquals(setOf(DownloadState.READY), states().values.toSet())
        store.remove("b"); store.apply(); assertEquals(DownloadState.ABSENT, states()["b"]); download(); assertEquals(FakeAbs.SIZE, abs.sent["B0"])
        store.get("b"); download(); assertEquals(DownloadState.READY, states()["b"]); assertEquals(2 * FakeAbs.SIZE, abs.sent["B0"])
        // Turning the setting off takes nothing away.
        auto(AutoAudio.OFF); assertEquals(setOf(DownloadState.READY), states().values.toSet())
    }

    @Test fun `removed while it's being fetched`() = runBlocking {
        store.get("long"); store.get("b")
        val asked = CountDownLatch(1); val go = CountDownLatch(1)
        abs.override = { if (it.target.endsWith("/L0")) { asked.countDown(); go.await(5, TimeUnit.SECONDS) }; null }
        val running = async(Dispatchers.IO) { download() }
        assertTrue(asked.await(5, TimeUnit.SECONDS)); store.remove("long"); go.countDown()
        assertEquals(AudioResult.READY, running.await()); assertEquals(DownloadState.ABSENT, states()["long"]); assertEquals(DownloadState.READY, states()["b"])
    }

    @Test fun `my series, and turned off before it came`() = runBlocking {
        begin("a1"); auto(AutoAudio.MY_SERIES)
        assertEquals(setOf("a1", "a2"), states().filterValues { it == DownloadState.WAITING }.keys)
        auto(AutoAudio.OFF); assertEquals(setOf(DownloadState.ABSENT), states().values.toSet()); download(); assertTrue(abs.sent.isEmpty())
    }

    @Test fun `without room it says so, and tries again when there is some`() = runBlocking {
        h.freeBytes = 100_000_000; store.get("b"); assertEquals(AudioResult.FAILED, download()); assertEquals(DownloadState.FAILED, states()["b"])
        h.freeBytes = Long.MAX_VALUE; store.tidy(h.key); assertEquals(DownloadState.WAITING, states()["b"])
    }

    @Test fun `the hour ahead stays also while the player has the file open, and so does a download`() = runBlocking {
        val her = h.absAccounts.current()!!; val f = AudioText.files(h.recording("long").files)[0]; val at = store.place(her, "long", f)
        val open = store.source().createDataSource(); open.open(androidx.media3.datasource.DataSpec.Builder().setUri(at.uri).setKey(at.key).build()); open.read(ByteArray(100), 0, 100)
        store.readAhead("long", 0.0); val sent = abs.sent["L0"]
        store.readAhead("long", 0.0); assertEquals(sent, abs.sent["L0"]) // It's here already.
        abs.override = { MockResponse(503) } // The network goes.
        var got = 100; val some = ByteArray(8_192); while (true) { val n = open.read(some, 0, some.size); if (n < 0) break; got += n }; open.close()
        assertEquals(f.size.toInt(), got)
        abs.override = { null }; val other = store.source().createDataSource(); other.open(androidx.media3.datasource.DataSpec.Builder().setUri(store.place(her, "b", AudioText.files(h.recording("b").files)[0]).uri).setKey(store.place(her, "b", AudioText.files(h.recording("b").files)[0]).key).build())
        store.get("b"); assertEquals(AudioResult.READY, download()); other.close()
    }

    @Test fun `one that waits for its download is read ahead too`() = runBlocking {
        store.get("long"); store.readAhead("long", 3_700.0); assertEquals(null, abs.sent["L0"]); assertTrue(abs.sent["L1"]!! in 1 until FakeAbs.SIZE + 1)
        assertEquals(AudioResult.READY, download()); assertEquals(DownloadState.READY, states()["long"])
    }

    @Test fun `what isn't wanted any more doesn't wait for ever`() = runBlocking {
        begin("a1"); auto(AutoAudio.HEARD); assertEquals(DownloadState.WAITING, states()["a1"])
        h.listening.markUnread(h.recording("a1").bookId); assertEquals(AudioResult.READY, download()); assertEquals(DownloadState.ABSENT, states()["a1"]); assertTrue(abs.sent.isEmpty())
    }

    @Test fun `automatic ones leave room, and a server that never manages is given up on until the next sync`() = runBlocking {
        begin("a1"); auto(AutoAudio.HEARD); h.freeBytes = 2_000_000_000; download(); assertEquals(DownloadState.ABSENT, states()["a1"]); assertTrue(abs.sent.isEmpty())
        h.freeBytes = Long.MAX_VALUE; store.get("b"); abs.override = { if ("/file/" in it.target) MockResponse(500) else null }
        assertEquals(AudioResult.RETRY, store.download(h.key, 4)); assertEquals(DownloadState.WAITING, states()["b"])
        assertEquals(AudioResult.FAILED, store.download(h.key, 5)); assertEquals(DownloadState.FAILED, states()["b"])
        abs.override = { null }; store.tidy(h.key); assertEquals(DownloadState.WAITING, states()["b"])
    }

    @Test fun `streaming reads an hour ahead, and leaves nothing behind`() = runBlocking {
        store.readAhead("long", 600.0)
        // From 9 min in the first file to its end, and the first 10 min of the second.
        assertEquals(FakeAbs.SIZE - FakeAbs.SIZE * 540 / 3600, abs.sent["L0"]); assertEquals(FakeAbs.SIZE * 600 / 3600, abs.sent["L1"])
        store.readAhead("long", 600.0); assertEquals(FakeAbs.SIZE * 600 / 3600, abs.sent["L1"]) // It's all here.
        store.leaveOnly("b"); store.readAhead("long", 600.0); assertEquals(2 * (FakeAbs.SIZE * 600 / 3600), abs.sent["L1"])
        store.get("long"); download(); val all = abs.sent["L0"]!!; store.leaveOnly("b"); store.readAhead("long", 0.0); assertEquals(all, abs.sent["L0"]); assertEquals(DownloadState.READY, states()["long"])
    }

    @Test fun `other files on the server replace the ones here`() = runBlocking {
        store.get("b"); download(); val old = h.recording("b")
        abs.add(abs.items["b"]!!.copy(ino = "C", updatedAt = 2)); h.recordings.sync(); store.changed(old)
        assertEquals(DownloadState.WAITING, states()["b"]); assertEquals(AudioResult.READY, download()); assertEquals(FakeAbs.SIZE, abs.sent["C0"])
    }

    @Test fun `signing out leaves nothing`() = runBlocking {
        store.get("b"); download(); store.wipe(); store.tidy(h.key); assertEquals(DownloadState.WAITING, states()["b"])
    }
}
