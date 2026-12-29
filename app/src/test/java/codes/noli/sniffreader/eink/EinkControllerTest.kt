package codes.noli.sniffreader.eink

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class EinkControllerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val eink = BooxEinkController(app)
    private fun after(ms: Long): Int { shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS); return shadowOf(app).broadcastIntents.size }

    @Test fun `every third page is drawn with a full clear, to the system bar only`() {
        after(1000)
        val clears = (1..7).map { eink.turned(every = 3); after(500) }
        assertEquals(listOf(0, 0, 1, 1, 1, 2, 2), clears)
        assertEquals("com.android.systemui", shadowOf(app).broadcastIntents.last().`package`)
    }

    @Test fun `a new chapter counts from there, and two reasons at once make one flash`() {
        after(1000)
        eink.turned(3); eink.turned(3); eink.changed(); eink.changed(); assertEquals(1, after(60))
        eink.changed(); assertEquals(1, after(500)) // Readium's report of the same page, 100 ms later.
        eink.turned(3); eink.turned(3); assertEquals(1, after(500)); eink.turned(3); assertEquals(2, after(500))
    }

    @Test fun `it waits until the new picture is there`() {
        after(1000); eink.changed(drawn = 120); assertEquals(0, after(100)); assertEquals(1, after(30))
    }

    @Test fun `anything but a Boox leaves the screen alone`() = assertFalse(BooxEinkController.create(app).active)
}
