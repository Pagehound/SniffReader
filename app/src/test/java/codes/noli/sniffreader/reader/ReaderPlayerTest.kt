package codes.noli.sniffreader.reader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import codes.noli.sniffreader.data.FakeAbs
import codes.noli.sniffreader.data.OpenBookTesting
import codes.noli.sniffreader.listen.AudioStore
import codes.noli.sniffreader.listen.FakePlayer
import codes.noli.sniffreader.listen.StopAfter
import codes.noli.sniffreader.listen.Voice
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderPlayerTest : OpenBookTesting() {
    private val time = TestCoroutineScheduler()
    private val main = StandardTestDispatcher(time)
    private val service = CoroutineScope(main + SupervisorJob())
    private val player = FakePlayer()
    private lateinit var voice: Voice
    private var created = 0

    @Before fun setUp() = runBlocking {
        Dispatchers.setMain(main)
        h.abs.add(FakeAbs.Item("one", "First"))
        ready()
        h.addAudiobooks()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AudioStore(context, File(h.root, "audio"), h.audio, h.absClient, h.accounts, h.absAccounts,
            h.files, h.dao, h.queue) { h.settings.listening().auto }
        voice = Voice(context, service, h.dao, h.audio, h.accounts, h.absAccounts, h.listening, store, h.settings) { created++; player }
    }

    @After fun tearDown() { service.cancel(); Dispatchers.resetMain() }

    private fun until(done: () -> Boolean) {
        repeat(500) { time.runCurrent(); if (done() && !voice.isBusy) return; Thread.sleep(10) }
        throw AssertionError("Player did not settle")
    }

    private suspend fun openPlayback(expected: String = "one"): Boolean {
        val opened = service.async { voice.openPaused(1, expected) }
        until { opened.isCompleted }
        return opened.await()
    }

    @Test fun `an audio bookmark opens silently without starting a playback session`() = runBlocking {
        h.listening.heard("one", 105.75, h.begin("one"))
        val before = h.heard("one")
        assertTrue(openPlayback())
        assertEquals(0, created)
        assertEquals(105.75, voice.now.value!!.at, 0.0)
        assertFalse(voice.now.value!!.on)
        assertEquals(before, h.heard("one"))
    }

    @Test fun `a bookmark gives no permission to start or seek from a page`() = runBlocking {
        h.listening.heard("one", 105.75, h.begin("one"))
        assertTrue(openPlayback())
        val before = h.heard("one")
        val attempt = service.async { voice.playAlong("one") to voice.seekFromPage("one", 74.5) }
        until { attempt.isCompleted }
        assertEquals(false to false, attempt.await())
        assertEquals(0, created)
        assertEquals(105.75, voice.where(), 0.0)
        assertEquals(before, h.heard("one"))
    }

    @Test fun `returning to a live or paused player neither seeks nor resets the timer`() = runBlocking {
        voice.listen(1)
        until { player.playWhenReady }
        voice.stopAfter(StopAfter.MIN_30)
        until { voice.now.value?.stopAfter == StopAfter.MIN_30 }
        player.ms += 4_321
        val snapshot = voice.now.value
        assertTrue(openPlayback())
        assertEquals(snapshot, voice.now.value)
        assertEquals(4_321L, player.ms)
        assertTrue(player.playWhenReady)
        voice.pause()
        until { voice.now.value?.on == false }
        val paused = voice.now.value
        assertTrue(openPlayback())
        assertFalse(openPlayback("different"))
        assertEquals(paused, voice.now.value)
        assertEquals(4_321L, player.ms)
        assertFalse(player.playWhenReady)
        assertEquals(1, created)
    }

    @Test fun `Read checkpoints only its recording and leaves the other book playing`() = runBlocking {
        voice.listen(1)
        until { player.playWhenReady }
        player.ms = 32_100L
        val elsewhere = service.async { voice.hush("other") }
        until { elsewhere.isCompleted }
        elsewhere.await()
        assertTrue(player.playWhenReady)
        val here = service.async { voice.hush("one") }
        until { here.isCompleted }
        here.await()
        assertFalse(player.playWhenReady)
        assertEquals(32.1, h.heard("one").seconds!!, 0.001)
    }
}
