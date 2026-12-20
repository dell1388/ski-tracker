package dev.skitracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CueSynthTest {
    private val sr = 44_100

    /** Rough pitch from rising zero crossings. */
    private fun pitch(pcm: ShortArray, from: Int, to: Int): Double {
        var n = 0
        for (i in from + 1 until to) if (pcm[i - 1] < 0 && pcm[i] >= 0) n++
        return n / ((to - from).toDouble() / sr)
    }

    @Test
    fun lengthsMatchSpec() {
        for (c in Cue.entries) {
            val pcm = CueSynth.render(c, sr)
            assertEquals(CueSynth.durationS(c), pcm.size.toDouble() / sr, 0.002, "$c length")
        }
        assertEquals(0.075 + 0.03 + 0.075, CueSynth.durationS(Cue.LIFT_ON), 1e-9)
        assertEquals(5 * 0.08 + 0.12 + 0.09 + 0.06 + 0.04, CueSynth.durationS(Cue.SKI_START), 1e-9)
        assertEquals(3 * 0.18 + 0.2, CueSynth.durationS(Cue.SKI_END), 1e-9)
    }

    @Test
    fun pitchesAndDirection() {
        val on = CueSynth.render(Cue.LIFT_ON, sr)
        val n = (0.075 * sr).toInt()
        val first = pitch(on, 0, n)
        val second = pitch(on, on.size - n, on.size)
        assertTrue(abs(first - CueSynth.C5) < 30 && abs(second - CueSynth.G5) < 30, "$first $second")

        val br = CueSynth.render(Cue.BREAK, sr)
        val q = br.size / 5
        assertTrue(pitch(br, 0, q) > pitch(br, br.size - q, br.size) * 1.8, "break slides down")

        val walk = CueSynth.render(Cue.WALKING, sr)
        assertTrue(abs(pitch(walk, walk.size - (0.14 * sr).toInt(), walk.size) - 700) < 30)
    }

    @Test
    fun volumesAndClicks() {
        fun peak(c: Cue) = CueSynth.render(c, sr).maxOf { abs(it.toInt()) } / 32767.0
        assertTrue(peak(Cue.SKI_START) in 0.45..0.51)
        assertTrue(peak(Cue.BREAK) in 0.20..0.23)
        assertTrue(peak(Cue.LIFT_LINE) in 0.25..0.29)
        val pcm = CueSynth.render(Cue.SKI_END, sr)
        assertEquals(0, pcm.first().toInt(), "attack starts at zero")
        assertTrue(abs(pcm.last().toInt()) < 200, "release ends near zero")
    }

    @Test
    fun concatenatesWithGaps() {
        val both = CueSynth.render(listOf(Cue.SKI_END, Cue.LIFT_ON), sr, 0.35)
        val expected = CueSynth.render(Cue.SKI_END, sr).size + CueSynth.render(Cue.LIFT_ON, sr).size + kotlin.math.round(0.35 * sr).toInt()
        assertEquals(expected, both.size)
    }
}
