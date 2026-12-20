package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Audio cue for a state change, so you know what the app thinks without looking at the phone. */
enum class Cue(val spoken: String) {
    LIFT_ON("Lift"),
    LIFT_OFF("Off lift"),
    SKI_START("Skiing"),
    SKI_END("Run done"),
    BREAK("Break"),
    WALKING("Walking"),
    LIFT_LINE("Lift line"),
}

/**
 * Synthesizes the cue tones as 16-bit mono PCM. Notes use a 5 ms attack and 20 ms release.
 * The tone set is the one signed off on the preview page.
 */
object CueSynth {
    enum class Wave { TRIANGLE, SQUARE, SINE }

    data class Note(
        val hz: Double,
        val durS: Double,
        val gapAfterS: Double = 0.0,
        /** Exponential slide to this frequency over the note (null = steady pitch). */
        val toHz: Double? = null,
        val wave: Wave = Wave.TRIANGLE,
        val volume: Double = 0.5,
    )

    const val C4 = 261.63
    const val C5 = 523.25
    const val CS5 = 554.37
    const val D5 = 587.33
    const val DS5 = 622.25
    const val E5 = 659.26
    const val G5 = 783.99
    const val C6 = 1046.50

    fun notes(cue: Cue): List<Note> = when (cue) {
        // Step up / step down, two quarter-length notes.
        Cue.LIFT_ON -> listOf(Note(C5, 0.075, 0.030), Note(G5, 0.075))
        Cue.LIFT_OFF -> listOf(Note(G5, 0.075, 0.030), Note(C5, 0.075))
        // Five chromatic rising beeps, gaps shrinking (accelerating).
        Cue.SKI_START -> listOf(
            Note(C5, 0.08, 0.12), Note(CS5, 0.08, 0.09), Note(D5, 0.08, 0.06),
            Note(DS5, 0.08, 0.04), Note(E5, 0.08),
        )
        // Slower descending triple.
        Cue.SKI_END -> listOf(Note(C6, 0.18, 0.10), Note(G5, 0.18, 0.10), Note(C5, 0.18))
        // Low slide down, square wave for brightness, quieter.
        Cue.BREAK -> listOf(Note(587.0, 0.70, toHz = 220.0, wave = Wave.SQUARE, volume = 0.22))
        // Fast ba-ba-ba-bump, all the same tone.
        Cue.WALKING -> listOf(Note(700.0, 0.05, 0.025), Note(700.0, 0.05, 0.025), Note(700.0, 0.05, 0.025), Note(700.0, 0.14))
        // Low and quiet, for around people.
        Cue.LIFT_LINE -> listOf(Note(262.0, 0.18, 0.08, volume = 0.28), Note(262.0, 0.18, volume = 0.28))
    }

    fun durationS(cue: Cue): Double = notes(cue).sumOf { it.durS + it.gapAfterS }

    fun render(cue: Cue, sampleRate: Int = 44_100): ShortArray = render(notes(cue), sampleRate)

    /** Several cues back to back with [gapS] of silence between them. */
    fun render(cues: List<Cue>, sampleRate: Int = 44_100, gapS: Double = 0.35): ShortArray {
        val parts = cues.map { render(it, sampleRate) }
        val gap = (gapS * sampleRate).roundToInt()
        val out = ShortArray(parts.sumOf { it.size } + gap * maxOf(0, parts.size - 1))
        var pos = 0
        for ((i, p) in parts.withIndex()) {
            p.copyInto(out, pos)
            pos += p.size + if (i < parts.size - 1) gap else 0
        }
        return out
    }

    fun render(notes: List<Note>, sampleRate: Int): ShortArray {
        val total = notes.sumOf { ((it.durS + it.gapAfterS) * sampleRate).roundToInt() }
        val out = ShortArray(total)
        var pos = 0
        val attack = 0.005 * sampleRate
        val release = 0.020 * sampleRate
        for (n in notes) {
            val len = (n.durS * sampleRate).roundToInt()
            var phase = 0.0
            for (k in 0 until len) {
                val t = k.toDouble() / len
                val f = if (n.toHz == null) n.hz else n.hz * (n.toHz / n.hz).pow(t)
                phase += f / sampleRate
                val p = phase - floor(phase)
                val w = when (n.wave) {
                    Wave.TRIANGLE -> 4 * abs(p - 0.5) - 1
                    Wave.SQUARE -> if (p < 0.5) 1.0 else -1.0
                    Wave.SINE -> sin(2 * PI * p)
                }
                val env = minOf(1.0, k / attack, (len - k) / release).coerceAtLeast(0.0)
                out[pos + k] = (w * env * n.volume * Short.MAX_VALUE).roundToInt().toShort()
            }
            pos += len + (n.gapAfterS * sampleRate).roundToInt()
        }
        return out
    }
}
