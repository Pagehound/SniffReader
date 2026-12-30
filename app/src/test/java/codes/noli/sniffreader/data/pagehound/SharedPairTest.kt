package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedPairTest {
    private val h = Harness()
    private val dao = h.db.pagehound()
    private val job = jsonObject("""{"id":"one","revision":4,"state":"running","progress":37}""")
    private val text = jsonObject("""{"id":"e","generation":"text","pair":"a","pairRevision":2,"canAnalyze":true}""")
        .patch { put("analysis", job) }
    private val audio = jsonObject("""{"id":"a","generation":"voice","pair":"e","pairRevision":8,"canAnalyze":true}""")
    private val shown = SharedPair.shown("reader", text, audio, null)

    @After fun close() = h.close()

    @Test fun validateBothEditionsAndJobInTransaction() = runBlocking {
        suspend fun current(t: String = text.toString(), a: String = audio.toString()) = h.db.withTransaction {
            dao.putEntries(listOf(PagehoundEntry("reader", "e", 1, t), PagehoundEntry("reader", "a", -1, a)))
            shown.current(dao, dao.byBook("reader", 1)!!)
        }
        assertTrue(current())
        assertFalse(current(text.patch { put("analysis", job.patch { put("canCancel", false) }) }.toString()))
        assertTrue(current(text.patch { put("analysis", job.patch { put("progress", 90) }) }.toString()))
        assertFalse(current(text.patch { put("analysis", job.patch { put("id", "two") }) }.toString()))
        assertFalse(current(text.patch { put("analysis", job.patch { put("revision", 5) }) }.toString()))
        assertFalse(current(text.patch { put("pairRevision", 4) }.toString()))
        assertFalse(current(a = audio.patch { put("pairRevision", 9) }.toString()))
        assertFalse(current(a = audio.patch { put("pair", "other") }.toString()))
        assertFalse(current(a = audio.patch { put("generation", "replacement") }.toString()))
        assertFalse(current(a = audio.patch { put("canAnalyze", false) }.toString()))
    }

    @Test fun offlineCancelRechecksTheGrantAndRevisionWithoutLosingAnUncertainReceipt() {
        val cancel = PagehoundChange(id = "op", binding = "reader", item = "e", other = "a",
            kind = "analysis", payload = """{"action":"cancel","job":"one","base":4,"pairRevision":2,"generation":"text","otherGeneration":"voice"}""")
        fun entries(allowed: Boolean, revision: Int = 4) = mapOf(
            "a" to PagehoundEntry("reader", "a", -1, audio.toString()),
            "e" to PagehoundEntry("reader", "e", 1, text.patch {
                put("canAnalyze", false)
                put("visibility", "private")
                put("analysis", job.patch { put("canCancel", allowed); put("revision", revision) })
            }.toString()),
        )
        assertTrue(cancel.checkTarget(entries(true)) == null)
        assertTrue(cancel.checkTarget(entries(false)) != null)
        assertTrue(cancel.checkTarget(entries(true, 5)) != null)
        assertTrue(cancel.copy(attempted = true).checkEdition(entries(false, 5)) == null)
    }

    @Test fun subsequentOfflineRequestIsNotTheOneToCancel() = runBlocking {
        val request = PagehoundChange(id = "first", binding = "reader", item = "e", other = "a",
            kind = "analysis", payload = """{"action":"again"}""")
        val local = text.patch { put("analysisPending", "again") }
        val target = SharedPair.shown("reader", local, audio, request)
        val entry = PagehoundEntry("reader", "e", 1, text.toString(), local.toString())
        dao.putEntries(listOf(entry, PagehoundEntry("reader", "a", -1, audio.toString())))
        dao.append(request)
        assertTrue(target.current(dao, entry))
        dao.remove("reader", "first")
        dao.append(request.copy(id = "second"))
        assertFalse(target.current(dao, entry))
    }
}
