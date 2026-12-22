package dev.skitracker.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * How your skiing changed over the day: late runs against early ones. It's a performance trend,
 * not a reading of the body: snow, light, crowds and choosing to take it easy move it too.
 *
 * Speed and turn force depend on steepness, so each run is first adjusted to the day's average
 * slope. How much they change with slope is learned from inside runs only (steep turns against
 * flat turns of the same run), so a real drop over the day isn't explained away.
 */
object Fatigue {
    enum class Metric(val label: String) { SPEED("Speed"), FORCE("Turn force"), RHYTHM("Rhythm") }

    enum class Verdict { TOO_FEW, STEADY, FADING, BUILDING }

    /** One run's values, as % of the early runs' average (100 = same). NaN = not enough turns. */
    data class RunPoint(val no: Int, val startMs: Long, val percent: Map<Metric, Double>)

    /** Late runs against early runs. [clear]: bigger than the usual run-to-run differences. */
    data class Change(val metric: Metric, val percent: Double, val clear: Boolean)

    data class Trend(val verdict: Verdict, val runs: List<RunPoint>, val changes: List<Change>)

    const val MIN_RUNS = 6
    const val MIN_TURNS = 8
    private const val MIN_CHANGE = 5.0
    private const val MIN_T = 2.0

    private class Row(val no: Int, val startMs: Long, val turns: List<Turn>)

    fun of(s: SessionSummary): Trend {
        val rows = s.runs.mapIndexed { i, leg -> Row(i + 1, leg.startMs, TurnStats.of(s, leg).turns) }
            .filter { it.turns.count { t -> !t.landing } >= MIN_TURNS }
        if (rows.size < MIN_RUNS) return Trend(Verdict.TOO_FEW, emptyList(), emptyList())

        val values: Map<Metric, List<Double>> = mapOf(
            Metric.SPEED to slopeAdjusted(rows) { it.speedMps },
            // Standing still is 1 g; the part above it is what turning adds.
            Metric.FORCE to slopeAdjusted(rows) { it.peakG - 1 },
            Metric.RHYTHM to rows.map { TurnStats.rhythm(it.turns) },
        )
        // The first run is a warm-up when there are enough others.
        val from = if (rows.size >= 8) 1 else 0
        val third = maxOf(2, (rows.size - from) / 3)
        val early = from until from + third
        val late = rows.size - third until rows.size

        val percents = values.mapValues { (_, v) ->
            val base = v.slice(early).filter { !it.isNaN() }.let { if (it.isEmpty()) Double.NaN else it.average() }
            v.map { if (base > 0.01) it / base * 100 else Double.NaN }
        }
        val changes = Metric.entries.mapNotNull { m ->
            val p = percents[m]!!
            val a = p.slice(early).filter { !it.isNaN() }
            val b = p.slice(late).filter { !it.isNaN() }
            if (a.size < 2 || b.size < 2) return@mapNotNull null
            val d = b.average() - a.average()
            // Pooled spread around each group's own average; floored so two lookalike runs can't make noise "clear".
            val ss = a.sumOf { (it - a.average()).let { x -> x * x } } + b.sumOf { (it - b.average()).let { x -> x * x } }
            val sd = maxOf(3.0, sqrt(ss / (a.size + b.size - 2)))
            val se = sd * sqrt(1.0 / a.size + 1.0 / b.size)
            Change(m, d, abs(d) >= MIN_CHANGE && abs(d) / se >= MIN_T)
        }
        val down = changes.count { it.clear && it.percent < 0 }
        val up = changes.count { it.clear && it.percent > 0 }
        val verdict = when {
            down >= 2 && up == 0 -> Verdict.FADING
            up >= 2 && down == 0 -> Verdict.BUILDING
            else -> Verdict.STEADY
        }
        return Trend(verdict, rows.mapIndexed { i, r -> RunPoint(r.no, r.startMs, percents.mapValues { it.value[i] }) }, changes)
    }

    private fun slopeAdjusted(rows: List<Row>, y: (Turn) -> Double): List<Double> {
        val clean = rows.map { r -> r.turns.filter { !it.landing } }
        val my = clean.map { ts -> ts.sumOf(y) / ts.size }
        val mx = clean.map { ts -> ts.sumOf { it.pitchDeg } / ts.size }
        var sxy = 0.0; var sxx = 0.0
        for ((i, ts) in clean.withIndex()) for (t in ts) {
            val dx = t.pitchDeg - mx[i]
            sxy += dx * (y(t) - my[i]); sxx += dx * dx
        }
        val n = clean.sumOf { it.size }
        // With almost no change of slope inside runs there is nothing to learn from.
        val b = if (sxx / n > 1.0) sxy / sxx else 0.0
        val all = mx.average()
        return my.indices.map { my[it] - b * (mx[it] - all) }
    }
}
