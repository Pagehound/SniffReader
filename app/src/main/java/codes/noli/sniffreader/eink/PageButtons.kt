package codes.noli.sniffreader.eink

import android.view.KeyEvent

/** The Activity normally reports input to onUserInteraction. These keys never
 * reach super.dispatchKeyEvent, so report the initial down ourselves. */
internal inline fun KeyEvent.pageStep(reader: Boolean, onPress: () -> Unit): Int? {
    val by = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 1
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP -> -1
        KeyEvent.KEYCODE_DPAD_RIGHT -> if (reader) 1 else return null
        KeyEvent.KEYCODE_DPAD_LEFT -> if (reader) -1 else return null
        else -> return null
    }
    if (action != KeyEvent.ACTION_DOWN || repeatCount != 0) return 0
    onPress()
    return by
}
