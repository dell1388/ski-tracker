package dev.skitracker.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Realistic made-up ski days on a made-up mountain ("Demo Peak"), for trying the charts and
 * analysis before real days exist. Each day has walking in from the car, lift lines of varying
 * length, lifts of different speeds, runs on named trails with turns, mid-run stops, jumps, a
 * lunch break, GPS noise and barometer weather drift. Trail and lift geometry comes with it as
 * an Overpass-style JSON, so trail matching works offline.
 */
object DemoData {

    class Day(
        val startMs: Long,
        val gps: List<GpsFix>,
        val baro: List<PressureSample>,
        val jumps: List<Jump>,
        /** Overpass-format JSON of the mountain's trails and lifts (pistes.json). */
        val pistesJson: String,
    )

    // ---- the mountain (local metres: x east, y north) ------------------------------------

    private const val LAT0 = 39.6000
    private const val LON0 = -106.0000

    private class P(val x: Double, val y: Double, val alt: Double)

    private class Lift(val name: String, val kind: String, val bottom: P, val top: P, val climbMps: Double)

    private class Trail(val name: String, val difficulty: String, val from: String, val to: String, val via: List<P>)

    private val lifts = listOf(
        Lift("Gondola", "gondola", P(0.0, 0.0, 2500.0), P(1800.0, 2600.0, 3350.0), 1.6),
        Lift("Eagle Express", "chair_lift", P(900.0, 1300.0, 2900.0), P(1500.0, 2400.0, 3300.0), 1.1),
        Lift("Summit Chair", "chair_lift", P(2100.0, 1900.0, 3050.0), P(2400.0, 3100.0, 3500.0), 0.9),
        Lift("Meadow Lift", "chair_lift", P(-300.0, 200.0, 2510.0), P(-500.0, 900.0, 2700.0), 0.6),
    )

    private val trails = listOf(
        Trail("Long Haul", "easy", "Gondola", "Gondola", listOf(P(1200.0, 2100.0, 3150.0), P(500.0, 900.0, 2750.0))),
        Trail("Ridge Run", "intermediate", "Gondola", "Eagle Express", listOf(P(1500.0, 1900.0, 3080.0))),
        Trail("Larkspur", "advanced", "Eagle Express", "Eagle Express", listOf(P(1100.0, 1900.0, 3100.0))),
        Trail("Blue Ox", "intermediate", "Eagle Express", "Gondola", listOf(P(600.0, 900.0, 2780.0))),
        Trail("Cornice", "expert", "Summit Chair", "Summit Chair", listOf(P(2300.0, 2500.0, 3280.0))),
        Trail("Sunset Bowl", "advanced", "Summit Chair", "Eagle Express", listOf(P(1800.0, 2000.0, 3150.0))),
        Trail("Traverse", "easy", "Gondola", "Summit Chair", listOf(P(2000.0, 2300.0, 3200.0))),
        Trail("Lollipop", "novice", "Meadow Lift", "Meadow Lift", listOf(P(-350.0, 500.0, 2600.0))),
        Trail("Meadow Way", "easy", "Meadow Lift", "Gondola", listOf(P(-150.0, 400.0, 2580.0))),
    )

    private fun lift(name: String) = lifts.first { it.name == name }

    /** Days at 9:00 local time, one per [everyDays], ending at [lastDayStartMs]. */
    fun season(days: Int, lastDayStartMs: Long, everyDays: Int = 4, seed: Int = 1): List<Day> =
        (0 until days).map { i ->
            generateDay(lastDayStartMs - (days - 1 - i) * everyDays * 86_400_000L, seed * 1000 + i)
        }

    fun generateDay(startMs: Long, seed: Int = 1): Day = Sim(startMs, Random(seed)).run()

    // ---- simulation (1 Hz) ---------------------------------------------------------------

    private class Sim(val startMs: Long, val rnd: Random) {
        val gps = ArrayList<GpsFix>()
        val baro = ArrayList<PressureSample>()
        val jumps = ArrayList<Jump>()
        var t = 0L // seconds since start
        var x = 60.0
        var y = -80.0 // the car park, south of the base
        var alt = 2495.0
        val drift = (rnd.nextDouble() - 0.5) * 3.0 // hPa of weather change over the day
        val dayS = 7 * 3600.0

        fun gauss(): Double {
            val u = rnd.nextDouble().coerceAtLeast(1e-12)
            return sqrt(-2 * ln(u)) * cos(2 * PI * rnd.nextDouble())
        }

        fun tick(speed: Double) {
            val tMs = startMs + t * 1000
            val lat = LAT0 + (y + 3 * gauss()) / 111_320.0
            val lon = LON0 + (x + 3 * gauss()) / (111_320.0 * cos(Math.toRadians(LAT0)))
            val acc = 4.0 + 4 * rnd.nextDouble()
            gps += GpsFix(tMs, lat, lon, alt + 6 * gauss(), (speed + 0.3 * gauss()).coerceAtLeast(0.0), acc, acc * 1.6)
            val sea = 1013.25 + drift * (t / dayS)
            baro += PressureSample(tMs, Geo.altToPressureHPa(alt, sea) + 0.03 * gauss())
            t++
        }

        fun stand(seconds: Int) = repeat(seconds) { tick(0.0) }

        /** Walk (or shuffle) toward a point at walking pace. */
        fun walkTo(px: Double, py: Double, pace: Double = 1.1) {
            val d = hypot(px - x, py - y)
            val n = (d / pace).toInt().coerceAtLeast(1)
            val dx = (px - x) / n
            val dy = (py - y) / n
            repeat(n) { x += dx; y += dy; tick(pace) }
        }

        fun queue(seconds: Int) {
            // Stop and shuffle: mostly standing, a step forward now and then.
            var left = seconds
            while (left > 0) {
                val s = (8 + rnd.nextInt(20)).coerceAtMost(left)
                stand(s); left -= s
                if (left > 0) { tick(0.7); left-- }
            }
        }

        fun ride(l: Lift) {
            x = l.bottom.x; y = l.bottom.y; alt = l.bottom.alt
            val vertical = l.top.alt - l.bottom.alt
            val n = (vertical / l.climbMps).toInt()
            val len = hypot(l.top.x - l.bottom.x, l.top.y - l.bottom.y)
            repeat(n) {
                x += (l.top.x - l.bottom.x) / n
                y += (l.top.y - l.bottom.y) / n
                alt += vertical / n
                tick(hypot(len, vertical) / n)
            }
            x = l.top.x; y = l.top.y; alt = l.top.alt
            stand(20 + rnd.nextInt(60)) // get off, buckle up, look around
        }

        fun ski(tr: Trail) {
            val pts = listOf(lift(tr.from).top) + tr.via + listOf(lift(tr.to).bottom)
            val skill = when (tr.difficulty) {
                "novice" -> 6.0; "easy" -> 9.0; "intermediate" -> 12.0; "advanced" -> 13.0; else -> 11.0
            }
            val pace = skill * (0.85 + 0.3 * rnd.nextDouble())
            val stopAt = if (rnd.nextDouble() < 0.4) rnd.nextDouble() * 0.7 + 0.15 else -1.0
            val nJumps = if (tr.difficulty in setOf("advanced", "expert", "intermediate")) rnd.nextInt(3) else 0
            val jumpAt = List(nJumps) { 0.1 + 0.8 * rnd.nextDouble() }.sorted().toMutableList()
            var stopped = false
            for (k in 0 until pts.size - 1) {
                val a = pts[k]; val b = pts[k + 1]
                val segLen = hypot(b.x - a.x, b.y - a.y)
                val heading = atan2(b.y - a.y, b.x - a.x)
                var along = 0.0
                while (along < segLen) {
                    val frac = (k + along / segLen) / (pts.size - 1)
                    // Turns: speed and line swing side to side.
                    val swing = sin(along / 35.0 * PI)
                    val v = (pace * (1 + 0.25 * swing * swing) + 1.5 * gauss()).coerceIn(3.0, 27.0)
                    along += v
                    val f = (along / segLen).coerceAtMost(1.0)
                    val lateral = 22.0 * swing
                    x = a.x + (b.x - a.x) * f - sin(heading) * lateral
                    y = a.y + (b.y - a.y) * f + cos(heading) * lateral
                    alt = a.alt + (b.alt - a.alt) * f
                    tick(v)
                    if (!stopped && stopAt > 0 && frac >= stopAt) {
                        stopped = true
                        stand(15 + rnd.nextInt(50)) // catch breath, wait for friends
                    }
                    if (jumpAt.isNotEmpty() && frac >= jumpAt[0]) {
                        jumpAt.removeAt(0)
                        val take = startMs + t * 1000 - 400
                        val air = 0.3 + 0.9 * rnd.nextDouble() * rnd.nextDouble()
                        jumps += Jump(take, take + (air * 1000).toLong(), 1.8 + 2.4 * rnd.nextDouble())
                    }
                }
            }
            val end = lift(tr.to).bottom
            x = end.x; y = end.y; alt = end.alt
        }

        fun run(): Day {
            // Boots on, walk from the car to the gondola.
            stand(60)
            walkTo(0.0, 0.0)
            var at = lift("Gondola")
            var lunched = false
            while (t < dayS) {
                if (at.name == "Gondola" && rnd.nextDouble() < 0.2) {
                    // Walk over to the beginner lift for a lap.
                    at = lift("Meadow Lift")
                    walkTo(at.bottom.x, at.bottom.y)
                }
                queue(if (rnd.nextDouble() < 0.15) 600 + rnd.nextInt(600) else 30 + rnd.nextInt(300))
                ride(at)
                val options = trails.filter { it.from == at.name }
                val tr = options[rnd.nextInt(options.size)]
                ski(tr)
                at = lift(tr.to)
                if (!lunched && t > 3 * 3600 && at.name == "Gondola") {
                    lunched = true
                    walkTo(-60.0, 40.0)          // to the lodge
                    stand(35 * 60 + rnd.nextInt(20 * 60))
                    walkTo(at.bottom.x, at.bottom.y)
                }
            }
            // Last run home and walk back to the car.
            repeat(3) {
                if (at.name == "Gondola") return@repeat
                queue(60)
                ride(at)
                val tr = trails.firstOrNull { it.from == at.name && it.to == "Gondola" }
                    ?: trails.firstOrNull { it.from == at.name && it.to == "Eagle Express" }
                    ?: trails.first { it.from == at.name }
                ski(tr)
                at = lift(tr.to)
            }
            walkTo(60.0, -80.0)
            stand(30)
            return Day(startMs, gps, baro, jumps, pistesJson())
        }
    }

    // ---- geometry export -----------------------------------------------------------------

    private fun ll(p: P) = String.format(
        Locale.US, "{\"lat\":%.7f,\"lon\":%.7f}",
        LAT0 + p.y / 111_320.0, LON0 + p.x / (111_320.0 * cos(Math.toRadians(LAT0))),
    )

    fun pistesJson(): String = buildString {
        append("{\"elements\":[")
        var id = 1
        val parts = ArrayList<String>()
        for (l in lifts) {
            parts += "{\"type\":\"way\",\"id\":${id++},\"tags\":{\"aerialway\":\"${l.kind}\",\"name\":\"${l.name}\"}," +
                "\"geometry\":[${ll(l.bottom)},${ll(l.top)}]}"
        }
        for (tr in trails) {
            val pts = listOf(lift(tr.from).top) + tr.via + listOf(lift(tr.to).bottom)
            parts += "{\"type\":\"way\",\"id\":${id++},\"tags\":{\"piste:type\":\"downhill\"," +
                "\"piste:difficulty\":\"${tr.difficulty}\",\"name\":\"${tr.name}\"}," +
                "\"geometry\":[${pts.joinToString(",") { ll(it) }}]}"
        }
        append(parts.joinToString(","))
        append("]}")
    }
}
