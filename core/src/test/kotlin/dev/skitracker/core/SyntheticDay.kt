package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Simulated ski day: queue → chairlift → stand at top → run, repeated.
 * Produces 1 Hz GPS (noisy altitude, one speed glitch), 1 Hz barometer (noise + weather drift)
 * and a 50 Hz accelerometer stream with injected jumps.
 */
class SyntheticDay(
    val laps: Int = 5,
    val baseAltM: Double = 2800.0,
    val verticalM: Double = 600.0,
    val runSeconds: Int = 240,
    val topSpeedMps: Double = 25.0,
    /** lap index -> list of (secondIntoRun, airtimeS) */
    val jumpsPerLap: Map<Int, List<Pair<Int, Double>>> = mapOf(1 to listOf(60 to 0.6, 120 to 0.4, 180 to 0.9), 3 to listOf(90 to 0.5)),
    /** lap index -> secondIntoRun of a short (too short to count) low-g blip */
    val blipsPerLap: Map<Int, Int> = mapOf(2 to 100),
    val seed: Int = 42,
    val gpsAltNoiseM: Double = 6.0,
    /** Sea-level pressure change over the whole day (weather), hPa. */
    val pressureDriftHPa: Double = 2.0,
) {
    val gps = ArrayList<GpsFix>()
    val baro = ArrayList<PressureSample>()
    val accel = ArrayList<DoubleArray>() // t, ax, ay, az
    val expectedTopSpeed: Double get() = topSpeedMps

    private val rnd = Random(seed)
    private val t0 = 1_766_000_000_000L
    private var lat = 39.6
    private var lon = -106.0
    private var alt = baseAltM
    private var sec = 0

    init {
        val phases = ArrayList<Phase>()
        repeat(laps) { lap ->
            phases += Phase.Queue(180)
            phases += Phase.Lift((verticalM / 1.2).toInt())
            phases += Phase.Stand(120)
            phases += Phase.Run(runSeconds, lap)
        }
        val totalS = phases.sumOf { it.seconds }
        for (p in phases) {
            for (k in 0 until p.seconds) step(p, k, totalS)
        }
    }

    private sealed class Phase(val seconds: Int) {
        class Queue(s: Int) : Phase(s)
        class Lift(s: Int) : Phase(s)
        class Stand(s: Int) : Phase(s)
        class Run(s: Int, val lap: Int) : Phase(s)
    }

    private fun gauss() = rnd.nextDouble().let { u1 ->
        val u2 = rnd.nextDouble()
        kotlin.math.sqrt(-2 * kotlin.math.ln(u1.coerceAtLeast(1e-12))) * cos(2 * PI * u2)
    }

    private fun step(p: Phase, k: Int, totalS: Int) {
        val t = t0 + sec * 1000L
        var speed: Double
        when (p) {
            is Phase.Queue -> speed = 0.0
            // Glide off the chair, then stand.
            is Phase.Stand -> {
                speed = if (k < 8) 2.5 else 0.0
                move(speed)
            }
            is Phase.Lift -> {
                speed = 2.5
                alt += 1.2
                move(2.2)
            }
            is Phase.Run -> {
                // Speed profile peaking at topSpeed mid-run on lap 0, a bit slower on others.
                val peak = if (p.lap == 0) topSpeedMps else topSpeedMps - 4
                speed = 10 + (peak - 10) * sin(PI * (k + 0.5) / p.seconds)
                alt -= verticalM / p.seconds
                move(speed)
            }
        }
        val gpsSpeed = if (p is Phase.Run && p.lap == 2 && k == 50) 80.0 else (speed + 0.3 * gauss()).coerceAtLeast(0.0)
        gps += GpsFix(t, lat + 2e-6 * gauss(), lon + 2e-6 * gauss(), alt + gpsAltNoiseM * gauss(), gpsSpeed, 5.0, 8.0)
        val seaLevel = 1013.25 + pressureDriftHPa * sec / totalS
        baro += PressureSample(t, Geo.altToPressureHPa(alt, seaLevel) + 0.03 * gauss())

        // 50 Hz accelerometer for this second.
        val jumpsNow = (p as? Phase.Run)?.let { r -> jumpsPerLap[r.lap]?.filter { it.first == k } } ?: emptyList()
        val blipNow = (p as? Phase.Run)?.let { r -> blipsPerLap[r.lap] == k } ?: false
        for (j in 0 until 50) {
            val ts = t + j * 20L
            var g = 1.0 + (if (p is Phase.Run) 0.25 else 0.05) * gauss()
            for ((_, air) in jumpsNow) {
                val airMs = (air * 1000).toLong()
                val off = j * 20L
                if (off < airMs) g = 0.05 + 0.05 * rnd.nextDouble()
                else if (off < airMs + 100) g = 3.0
            }
            if (blipNow && j * 20L < 120) g = 0.1
            accel += doubleArrayOf(ts.toDouble(), 0.0, 0.0, g * AirtimeDetector.G)
        }
        sec++
    }

    private fun move(metres: Double) {
        lat += metres / 111_320.0
    }

    fun detectJumps(): List<Jump> {
        val d = AirtimeDetector()
        val out = ArrayList<Jump>()
        for (a in accel) d.onSample(a[0].toLong(), a[1], a[2], a[3])?.let { out += it }
        d.flush()?.let { out += it }
        return out
    }
}
