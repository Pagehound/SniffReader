package codes.noli.sniffreader.data.pagehound

import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.eink.pageStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ForegroundUseTest {
    private val login = PagehoundSession("https://example.org", "dev", "1", "fixture", 1, "binding", false, false, false, false)

    @Test fun `page buttons alone count in the library and reader and no idle timer keeps them alive`() = runTest {
        val signals = mutableListOf<String>()
        val use = ForegroundUse(backgroundScope, { login }, { login }, MutableStateFlow(true)) { signals.add(it.login) }
        fun key(reader: Boolean, code: Int, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0) =
            KeyEvent(0, 0, action, code, repeat).pageStep(reader, use::signal)

        for (reader in listOf(false, true)) {
            signals.clear()
            assertEquals(1, key(reader, KeyEvent.KEYCODE_PAGE_DOWN))
            runCurrent()
            assertEquals(listOf(login.login), signals)
            assertEquals(0, key(reader, KeyEvent.KEYCODE_PAGE_DOWN, repeat = 1))
            assertEquals(0, key(reader, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.ACTION_UP))
            advanceTimeBy(30_000)
            assertEquals(1, signals.size)
            repeat(8) { assertEquals(-1, key(reader, KeyEvent.KEYCODE_VOLUME_UP)); runCurrent() }
            assertEquals(2, signals.size)
            advanceTimeBy(86_400_000)
            assertEquals(3, signals.size)
        }
        assertNull(key(false, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(-1, key(true, KeyEvent.KEYCODE_DPAD_LEFT))
    }

    @Test fun `wake waits briefly for wifi and a delayed send cannot follow a changed login`() = runTest {
        val network = MutableStateFlow(true)
        var current: PagehoundSession? = login
        val sent = mutableListOf<PagehoundSession>()
        val use = ForegroundUse(backgroundScope, { current ?: Unit }, { current }, network) { sent.add(it) }
        use.signal()
        current = login.copy(login = "before-dispatch")
        runCurrent()
        assertTrue(sent.isEmpty())
        network.value = false
        use.signal()
        advanceTimeBy(1_000)
        current = login.copy(login = "different")
        network.value = true
        runCurrent()
        assertTrue(sent.isEmpty())
        network.value = false
        use.signal()
        advanceTimeBy(16_000)
        network.value = true
        runCurrent()
        assertTrue(sent.isEmpty())
        use.signal()
        runCurrent()
        assertEquals(listOf(current), sent)
        use.signal()
        runCurrent()
        current = login
        advanceTimeBy(20_000)
        current = login.copy(expired = true)
        use.signal()
        runCurrent()
        current = null
        use.signal()
        advanceTimeBy(20_000)
        assertEquals(1, sent.size)
    }
}
