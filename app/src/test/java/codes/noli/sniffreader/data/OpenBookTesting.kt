package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.Place
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An open book on a downloaded library. The test plays the reader. */
@RunWith(AndroidJUnit4::class)
abstract class OpenBookTesting(sending: Sending = Sending()) {
    protected val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }
    protected val h = Harness(cwa, sending = sending)
    protected val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After fun close() { scope.cancel(); h.close() }

    protected val dev get() = "/kosync/syncs/progress"
    protected fun page(n: Int) = Place("""{"page":$n}""", spineIndex = n, totalProgression = n / 10.0)
    protected suspend fun state() = h.dao.state(h.key, 1)!!
    protected fun md5() = runBlocking { h.dao.book(h.key, 1)!!.partialMd5!! }

    /** Another device wrote this. */
    protected fun other(percentage: Double, progress: String = "/body/DocFragment[3].0", device: String = "KO") {
        cwa.progress["dev/${md5()}"] = JSONObject().put("document", md5()).put("progress", progress).put("percentage", percentage)
            .put("device_id", device).put("timestamp", 1)
    }

    protected fun sent() = cwa.progress["dev/${md5()}"]!!
    protected suspend fun ready() { h.signInAndSync(); h.runDownloads() }
    /** Downloaded, but the server has never answered about it. */
    protected suspend fun readyUnhydrated() {
        h.signInAndSync()
        cwa.override = { if (it.target.startsWith(dev)) MockResponse(503) else null }
        h.runDownloads(); cwa.override = { null }
    }

    protected suspend fun open(wait: Long = 1000): OpenBook = h.progress.open(1, scope, wait)!!
    protected fun OpenBook.land(n: Int) = landed(target.value!!, page(n))
    protected suspend fun OpenBook.finish(now: Long) = finished(target.value!!, now)
    protected fun OpenBook.turnTo(n: Int): Boolean = turn().also { if (it) report(page(n)) }
    protected suspend fun OpenBook.waitFor(id: Int) = withTimeout(5000) { target.first { it!!.id >= id }!! }

    /** Holds the next progress GET until released. */
    protected inner class SlowServer(private val answer: String? = null) {
        val asked = CountDownLatch(1); private val release = CountDownLatch(1)
        init {
            cwa.override = {
                if (it.method == "GET" && it.target.startsWith(dev) && asked.count > 0) {
                    asked.countDown(); release.await(8, TimeUnit.SECONDS); answer?.let { a -> MockResponse(body = a) }
                } else null
            }
        }
        fun await() = assertTrue(asked.await(5, TimeUnit.SECONDS))
        fun release() = release.countDown()
    }

    protected suspend fun conflicted(): OpenBook {
        ready(); val b = open(); b.land(1); b.turnTo(4); b.close(); h.progress.push(h.key, 1)
        other(0.61); return open()
    }
}
