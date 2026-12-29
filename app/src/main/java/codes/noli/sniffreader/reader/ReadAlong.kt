package codes.noli.sniffreader.reader

import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.ui.AlongStart
import codes.noli.sniffreader.ui.EditionUi

/** A tap was confirmed on Book or Player. Recheck the destinations when the reader actually opens. */
internal fun EditionUi.startFrom(
    choice: AlongStart, hasPage: Boolean, hasAudio: Boolean, hasPlayer: Boolean,
): AlongStart? {
    if (ready != true || !canListen || conflict != null || places == null || places == Places.APART) return null
    return when (choice) {
        AlongStart.PAGE -> choice.takeIf { startAtPage }
        AlongStart.AUDIO -> choice.takeIf { startAtAudio }
        AlongStart.CURRENT -> when {
            !startAtCurrent || hasPage && hasAudio && tied != true -> null
            hasPlayer || hasAudio || !hasPage -> AlongStart.AUDIO
            else -> AlongStart.PAGE
        }
    }
}

/** A folder player can't confirm a seek until buffered. If it is already reading
 * the displayed passage, keep the exact playhead, including a pause between words. */
internal fun Known.previewStart(visible: IntRange, second: Double?): AlongStart =
    if (!mapped && second?.let(::wordAt)?.let { it in visible } == true) AlongStart.AUDIO else AlongStart.PAGE

/** An exact word in this map, in both directions. Never clamp a late cue to an unrelated passage. */
internal fun Known.pageSecond(word: Int, length: Double): Double? =
    secondOf(word)?.takeIf { length > OnePlace.BEFORE_END && it in 0.0..length - OnePlace.BEFORE_END && wordAt(it) == word }
