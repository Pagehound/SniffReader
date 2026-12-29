package codes.noli.sniffreader.work

import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PagehoundNoticeTest {
    private val audio = PagehoundEntry("home", "audio", -9, """{"pair":"text","pairRevision":2}""")
    private val watch = LocalPreferences("home", "watch:text", """{"audio":"audio","job":"current","pairRevision":2}""")
    private fun text(state: String) = PagehoundEntry("home", "text", 1,
        """{"title":"Orchard","pair":"audio","pairRevision":2,"analysis":{"id":"current","state":"$state","progress":42}}""")

    @Test fun onlyReportsThisLibraryAndThisPair() {
        val entries = listOf(text("running"), audio)
        assertEquals(listOf(TrackedJob("ph:-9", "Orchard", "Matching narration · 42%", 42)),
            trackedJobs(entries, listOf(watch)))
        assertTrue(trackedJobs(entries, listOf(watch.copy(library = "elsewhere"))).isEmpty())
        assertTrue(trackedJobs(entries, listOf(watch.copy(data = """{"audio":"audio","job":"current","pairRevision":1}"""))).isEmpty())
        assertTrue(trackedJobs(entries, listOf(watch.copy(data = watch.data.replace("current", "older")))).isEmpty())
        assertTrue(trackedJobs(entries, listOf(watch.copy(item = "text"))).isEmpty())
        assertTrue(trackedJobs(entries.dropLast(1), listOf(watch)).isEmpty())
        assertTrue(trackedJobs(entries, emptyList()).isEmpty())
    }

    @Test fun waitingHasNoFakeProgressAndOldJobsDisappear() {
        for (state in listOf("requested", "queued")) {
            assertEquals(null, trackedJobs(listOf(text(state), audio), listOf(watch)).single().percent)
        }
        for (state in listOf("paused", "ready", "canceled", "failed", "missing")) {
            assertTrue(trackedJobs(listOf(text(state), audio), listOf(watch)).isEmpty())
        }
    }
}
