package codes.noli.sniffreader.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a page goes to the server while she reads. A minute is two seconds here. */
class SendingTest : OpenBookTesting(Sending(after = 800, atLatest = 2_000)) {
    private suspend fun untilSent() { repeat(500) { if (h.queue.pushes.isNotEmpty()) return; delay(10) }; throw AssertionError("nothing was sent") }

    @Test fun `she turns page after page, and it's sent all the same`() = runBlocking {
        ready(); val b = open(); b.land(1); h.queue.pushes.clear()
        var n = 0; val began = System.nanoTime(); while (h.queue.pushes.isEmpty()) { b.turnTo(1 + ++n % 9); delay(200); assertTrue("$n pages and nothing sent", (System.nanoTime() - began) / 1e9 < 5) }
        assertTrue("$n", n > 3)
        // Turned while the last one is on its way out: it's sent too.
        for (last in 5..8) { h.queue.pushes.clear(); b.turnTo(last); untilSent(); assertEquals(page(last).locatorJson, state().locatorJson) }
    }

    @Test fun `a turn after a long while waits as long as any`() = runBlocking {
        ready(); val b = open(); b.land(1); b.turnTo(2); b.forgetTurn(); delay(2_200); h.queue.pushes.clear()
        b.turnTo(3); delay(300); assertTrue(h.queue.pushes.isEmpty()); untilSent(); assertEquals(page(3).locatorJson, state().locatorJson)
    }
}
