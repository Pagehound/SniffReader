package codes.noli.sniffreader.reader

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import codes.noli.sniffreader.ui.Zones
import kotlin.math.abs

/**
 * A clear view above the page that takes every touch. The WebView never sees one, so there's no page following her
 * finger, no text selection and no links opened by accident.
 */
class InputLayer(context: Context) : View(context) {
    var onTurn: (by: Int, at: Long) -> Unit = { _, _ -> }
    var onMenu: () -> Unit = {}

    private val shortest = 48 * resources.displayMetrics.density

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            when {
                e.y < height * Zones.BAND || e.y > height * (1 - Zones.BAND) -> onMenu()
                e.x < width * Zones.BACK -> onTurn(-1, e.eventTime)
                else -> onTurn(1, e.eventTime)
            }
            return true
        }

        override fun onFling(from: MotionEvent?, to: MotionEvent, vx: Float, vy: Float): Boolean {
            val dx = to.x - (from?.x ?: to.x); val dy = to.y - (from?.y ?: to.y)
            if (abs(dx) > abs(dy) && abs(dx) > shortest) onTurn(if (dx < 0) 1 else -1, to.eventTime)
            return true
        }
    }).apply {
        setIsLongpressEnabled(false)
        setOnDoubleTapListener(null) // Two quick taps are two pages.
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean { detector.onTouchEvent(event); return true }
}
