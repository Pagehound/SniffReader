package codes.noli.sniffreader.domain

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How loud a recording is from start to end. Pagehound measures it, and every app draws it alike. */
object Sound {
    const val BARS = 96

    /** Heights from 0 to 1, exactly as Pagehound's docs/NATIVE.md describes ("Drawing a waveform"). */
    fun bars(levels: ByteArray, count: Int = BARS): List<Float> {
        if (levels.isEmpty() || count <= 0) return emptyList()
        val size = levels.size.toLong()
        val means = DoubleArray(count) { i ->
            val start = (i * size / count).toInt()
            val end = ((i + 1) * size / count).toInt().coerceAtLeast(start + 1)
            var sum = 0L
            for (at in start until end) sum += levels[at].toInt() and 0xFF
            sum.toDouble() / (end - start)
        }
        // Narration is evenly loud. Use the book's own range, but pass over a few silent bars and
        // never stretch less than 6 dB.
        val sorted = means.sortedArray()
        val high = sorted.last()
        if (high == 0.0) return List(count) { 0f }
        val low = minOf(sorted[count / 20], high - 25.5)
        return means.map { (.2 + .8 * ((it - low) / (high - low)).coerceIn(0.0, 1.0)).toFloat() }
    }

    /** Where chapters begin on a line of [width], without those that would touch: [gap] from the one before, [edge] from
     * the end. The start of the book needs none. The same rule as in Pagehound's other apps. */
    fun marks(starts: List<Double>, seconds: Double, width: Float, gap: Float, edge: Float): List<Float> {
        if (seconds <= 0) return emptyList()
        var last = Float.NEGATIVE_INFINITY
        return starts.filter { it > 0 }.map { (it / seconds * width).toFloat() }
            .filter { x -> (x - last >= gap && x <= width - edge).also { if (it) last = x } }
    }
}

/** The bars of one version of a recording. */
@Immutable
data class Shape(val generation: String, val bars: List<Float>)

/** What the catalog says about a recording's waveform. As long as this is the same there's nothing new to ask for:
 * another version, a connection or a later sync is a new chance. */
data class WaveformRef(val itemId: String, val generation: String, val path: String, val online: Boolean = true, val synced: Long? = null)

interface Waveforms {
    /** Whatever has been read so far, by recording. */
    val shapes: StateFlow<Map<String, Shape>>
    /** Adds it to [shapes] if it's here or can be fetched. A failure changes nothing. */
    suspend fun load(ref: WaveformRef)

    object None : Waveforms {
        override val shapes = MutableStateFlow(emptyMap<String, Shape>())
        override suspend fun load(ref: WaveformRef) {}
    }
}
