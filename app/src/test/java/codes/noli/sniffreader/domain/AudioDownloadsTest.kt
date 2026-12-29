package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioDownloadsTest {
    private fun a(id: String, series: Long? = null, choice: Choice = Choice.NONE, here: Boolean = false, begun: Boolean = false, finished: Boolean = false, heard: Long = 0, added: Long = 0) =
        AudioFacts(id, series, choice, here, begun, finished, 1_000_000_000, heard, added)
    private val all = listOf(a("begun", 1, begun = true, heard = 5), a("next", 1, added = 1), a("read", 2, finished = true), a("after", 2, added = 2), a("other", 3, added = 9), a("alone", added = 8),
        a("asked", 3, Choice.WANTED), a("removed", 1, Choice.REMOVED), a("here", 4, here = true), a("mate", 4, added = 3))
    private fun plan(setting: AutoAudio, free: Long = Long.MAX_VALUE) = AudioDownloads.plan(all, setting, free).map { it.itemId }

    @Test fun `off gets only what she asks for`() = assertEquals(listOf("asked"), plan(AutoAudio.OFF))
    @Test fun `what she listens to`() = assertEquals(listOf("asked", "begun"), plan(AutoAudio.HEARD))
    @Test fun `my series, also those she has heard or has here, but never one she removed`() = assertEquals(listOf("asked", "begun", "mate", "after", "next"), plan(AutoAudio.MY_SERIES))
    @Test fun `all of them, what matters first and then the newest`() = assertEquals(listOf("asked", "begun", "other", "alone", "mate", "after", "next", "read"), plan(AutoAudio.ALL))
    @Test fun `the automatic ones leave room, and what she asks for doesn't wait for it`() {
        assertEquals(listOf("asked", "begun", "other"), plan(AutoAudio.ALL, free = 5_000_000_000))
        assertEquals(listOf("asked"), plan(AutoAudio.ALL, free = 500_000_000))
    }
}
