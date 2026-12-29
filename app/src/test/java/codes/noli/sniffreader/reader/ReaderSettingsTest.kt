package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.ListeningSettings
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundChange
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import codes.noli.sniffreader.domain.Audio
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderSettingsTest {
    private val device = Settings(showFooter = false, listening = ListeningSettings(finishes = true, skip = 15, marks = true))
    private val hosted = Audio("ph:-12", emptyList(), 100.0)
    private val folder = hosted.copy(itemId = "folder:one")
    private val account = PagehoundSession("https://example.invalid", "reader", "one", "server", 1, "a",
        download = true, analyze = false, manage = false, metadata = false, markRead = false)

    private fun edit(id: String, finish: Boolean) = PagehoundChange(id = id, binding = account.binding, item = account.userId,
        other = null, kind = "finishPreference", payload = """{"markRead":$finish}""")

    @Test fun `hosted completion uses the account and latest queued finish choice without changing device preferences`() = runTest {
        val queue = MutableStateFlow(emptyList<PagehoundChange>())
        val shown = readerSettings(PAGEHOUND_IDS, flowOf(device), flowOf(hosted), flowOf(account)) { queue }
            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
        runCurrent()
        val leave = device.copy(listening = device.listening.copy(finishes = false))
        assertEquals(leave, shown.value)
        queue.value = listOf(edit("first", true))
        runCurrent()
        assertEquals(device, shown.value)
        queue.value = queue.value + edit("second", false) + edit("other", true).copy(kind = "rating")
        runCurrent()
        assertEquals(leave, shown.value)
        assertTrue(device.listening.finishes)
    }

    @Test fun `a queued leave choice suppresses the prompt until the account takes over again`() = runTest {
        val local = device.copy(listening = device.listening.copy(finishes = false))
        val queue = MutableStateFlow(listOf(edit("leave", false)))
        val shown = readerSettings(PAGEHOUND_IDS, flowOf(local), flowOf(hosted), flowOf(account.copy(markRead = true))) { queue }
            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
        runCurrent()
        assertFalse(shown.value!!.listening.finishes)
        queue.value = emptyList()
        runCurrent()
        assertTrue(shown.value!!.listening.finishes)
        assertFalse(local.listening.finishes)
    }

    @Test fun `switching account or recording stops watching the old finish choice`() = runTest {
        val login = MutableStateFlow<PagehoundSession?>(account)
        val recording = MutableStateFlow(hosted)
        val queue = MutableStateFlow(listOf(edit("one", true)))
        val shown = readerSettings(PAGEHOUND_IDS, flowOf(device), recording, login) { binding ->
            if (binding == account.binding) queue else flowOf(emptyList())
        }.stateIn(backgroundScope, SharingStarted.Eagerly, null)
        runCurrent()
        assertTrue(shown.value!!.listening.finishes)
        login.value = account.copy(binding = "b", userId = "two")
        runCurrent()
        assertFalse(shown.value!!.listening.finishes)
        assertEquals(0, queue.subscriptionCount.value)
        login.value = login.value!!.copy(markRead = true)
        runCurrent()
        assertTrue(shown.value!!.listening.finishes)
        login.value = null
        runCurrent()
        assertFalse(shown.value!!.listening.finishes)
        recording.value = folder
        runCurrent()
        assertEquals(device, shown.value)
    }

    @Test fun `a folder on either side keeps the local finish preference`() = runTest {
        for ((bookId, audio) in listOf(1L to folder, 1L to hosted, PAGEHOUND_IDS to folder)) {
            val shown = readerSettings(bookId, flowOf(device), flowOf(audio), flowOf(account)) {
                error("A folder pair must not use the account queue")
            }.first()
            assertEquals(device, shown)
        }
    }
}
