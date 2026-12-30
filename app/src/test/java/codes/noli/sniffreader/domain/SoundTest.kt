package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The same values are checked on the web and in Pagehound's other apps, so a book looks alike everywhere. */
class SoundTest {
    private fun levels(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun same(expected: List<Double>, actual: List<Float>) {
        assertEquals(expected.size, actual.size)
        for ((a, b) in expected.zip(actual)) assertEquals(a, b.toDouble(), .00006)
    }

    @Test fun sharedShape() {
        val levels = sharedLevels()
        assertEquals("08ca9ab1ddf88b3880b58071e29b89f3248c4168301ddc58fbaa3d10f9a3da23",
            MessageDigest.getInstance("SHA-256").digest(levels).toHexString())
        same(listOf(.2532, .9173, .2461, .8979, .2354, 1.0, .2, .9315), Sound.bars(levels, 8))
        val bars = Sound.bars(levels)
        assertEquals(96, bars.size)
        same(listOf(.2, .572, .6057, .3474, .4125, .4928), bars.take(6))
        same(listOf(.9402, .6473, .9568), bars.takeLast(3))
        assertEquals(61.1498, bars.sumOf { it.toDouble() }, .0005)
    }

    /** The values Pagehound Mobile is tested with. */
    @Test fun chapterMarksThatFit() {
        assertEquals(listOf(10f, 20f, 90f), Sound.marks(listOf(0.0, 10.0, 12.0, 20.0, 90.0, 99.0), 100.0, 100f, 8f, 3f))
        assertTrue(Sound.marks(listOf(1.0), 0.0, 100f, 8f, 3f).isEmpty())
    }

    @Test fun quietSilentAndShort() {
        same(listOf(.9373, 1.0, .9686, .9373), Sound.bars(levels(150, 152, 151, 150), 4))
        same(listOf(.2, .2, 1.0, 1.0), Sound.bars(levels(90, 90, 180, 180), 4))
        // Fewer levels than bars repeat one instead of leaving a hole.
        same(listOf(.2, .2, 1.0, 1.0), Sound.bars(levels(90, 180), 4))
        assertEquals(List(96) { 0f }, Sound.bars(ByteArray(500)))
        assertTrue(Sound.bars(ByteArray(0)).isEmpty())
    }
}

internal fun sharedLevels() = ByteArray(1000) { i -> (i * i % 151 + if (i / 125 % 2 == 1) 60 else 20).toByte() }
