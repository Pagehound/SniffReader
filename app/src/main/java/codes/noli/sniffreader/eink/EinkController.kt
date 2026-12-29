package codes.noli.sniffreader.eink

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View

interface EinkController {
    /** False when Boox's own tap-refresh is in charge. */
    val active: Boolean

    /**
     * The screen shows something else now: a book opened, a menu closed, a new chapter. Clears the shadows of what was
     * there, [drawn] ms from now: that's when the new picture is on screen. Sooner would clear the old one.
     */
    fun changed(drawn: Long = 50)

    /** A page was turned. Every [every] pages the shadows are cleared. Call it when the new page is being drawn. */
    fun turned(every: Int)
}

object NoopEinkController : EinkController {
    override val active = false
    override fun changed(drawn: Long) {}
    override fun turned(every: Int) {}
}

/**
 * Asks Boox's system bar for the full clear behind its own refresh button. That one is a real full update of the panel.
 * View.refreshScreen, which we used first, isn't, and left shadows.
 */
class BooxEinkController internal constructor(private val context: Context) : EinkController {
    override val active = true
    private val main = Handler(Looper.getMainLooper())
    private var clearedAt = 0L
    private val clear = Runnable { clearedAt = SystemClock.uptimeMillis(); context.sendBroadcast(Intent(REFRESH).setPackage(SYSTEM_BAR)) }
    private var turns = 0

    override fun changed(drawn: Long) {
        turns = 0
        main.removeCallbacks(clear) // Two reasons at the same moment make one flash.
        if (SystemClock.uptimeMillis() - clearedAt > JUST_NOW) main.postDelayed(clear, drawn)
    }

    override fun turned(every: Int) { if (++turns >= every) changed() }

    companion object {
        private const val REFRESH = "onyx.android.intent.action.REFRESH_SCREEN"
        private const val SYSTEM_BAR = "com.android.systemui"
        private const val JUST_NOW = 200L

        /** Only Boox adds refreshScreen to View, so that's how we know. */
        fun create(context: Context): EinkController =
            if (View::class.java.methods.any { it.name == "refreshScreen" }) BooxEinkController(context) else NoopEinkController
    }
}
