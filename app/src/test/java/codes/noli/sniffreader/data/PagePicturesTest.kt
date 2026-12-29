package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.remote.PagePictures
import codes.noli.sniffreader.data.remote.defaultHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Pictures on the internet never hold up a book. */
@RunWith(AndroidJUnit4::class)
class PagePicturesTest {
    @get:Rule val tmp = TemporaryFolder()
    @Volatile private var answer: (RecordedRequest) -> MockResponse = { MockResponse(body = "picture") }
    private val server = MockWebServer().apply { dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = answer(request) }; start() }
    private val pictures by lazy { PagePictures(defaultHttpClient(), tmp.root) }
    private val url get() = server.url("/1.png").toString()
    @After fun close() = server.close()

    private fun read(wait: Long, at: String = url) = pictures.get(at, wait)!!.reader().readText()

    @Test fun `it comes, and the next time without asking`() {
        assertEquals("picture", read(5_000)); assertNull(server.takeRequest().headers["Referer"]); server.close(); assertEquals("without the internet too, and at once", "picture", read(0))
    }

    @Test fun `a slow server holds up nothing, and what came late is there the next time`() {
        val go = CountDownLatch(1); answer = { go.await(30, TimeUnit.SECONDS); MockResponse(body = "late") }
        val from = System.nanoTime(); assertThrows(IOException::class.java) { read(0) }; assertThrows(IOException::class.java) { read(200) }; val ms = (System.nanoTime() - from) / 1_000_000; assertTrue("$ms ms", ms in 150..3_000)
        go.countDown()
        for (i in 1..50) { val before = server.requestCount; if (read(5_000) == "late" && server.requestCount == before) return; Thread.sleep(100) }
        throw AssertionError("asked again every time")
    }

    @Test fun `nothing instead of a picture`() {
        answer = { MockResponse(404) }; assertThrows(IOException::class.java) { read(5_000) }
        answer = { MockResponse(body = "x".repeat(5 * 1024 * 1024 + 1)) }; assertThrows("too large", IOException::class.java) { read(20_000, "$url?2") }
        answer = { MockResponse(302, headersOf("Location", "https://localhost:9/1.png")) }; assertThrows("from one kind to the other", IOException::class.java) { read(5_000, "$url?3") }
        assertNull(pictures.get("https://", 100)); server.close(); assertThrows(IOException::class.java) { read(5_000, "$url?4") }
    }

    @Test fun `signing out forgets them`() {
        assertEquals("picture", read(5_000)); LibraryFiles(tmp.newFolder(), pictures).wipeAll(); server.close(); assertThrows(IOException::class.java) { read(5_000) }
    }

    @Test fun `signing out while one is on its way keeps nothing of it`() {
        val asked = CountDownLatch(1); val go = CountDownLatch(1); answer = { asked.countDown(); go.await(30, TimeUnit.SECONDS); MockResponse(body = "hers") }
        val hers = pictures.get(url, 10_000)!!; assertTrue(asked.await(10, TimeUnit.SECONDS)); pictures.forget(); assertThrows("given up at once", IOException::class.java) { hers.read() }; go.countDown()
        answer = { MockResponse(body = "new") }; assertEquals("new", read(5_000))
    }

    @Test fun `one that's here doesn't queue behind a server that says nothing`() {
        assertEquals("picture", read(5_000)); val go = CountDownLatch(1); answer = { go.await(30, TimeUnit.SECONDS); MockResponse(404) }
        repeat(9) { pictures.get("$url?$it", 0) }; assertEquals("picture", read(1_000)); go.countDown()
    }

    @Test fun `only a few at once`() {
        val now = AtomicInteger(); val most = AtomicInteger(); answer = { most.accumulateAndGet(now.incrementAndGet(), ::maxOf); Thread.sleep(30); now.decrementAndGet(); MockResponse(body = "picture") }
        assertEquals(List(20) { "picture" }, (1..20).map { pictures.get("$url?$it", 20_000)!! }.map { it.reader().readText() }); assertTrue("$most", most.get() in 2..4)
    }
}
