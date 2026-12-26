package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Physics-based phone-in-a-pocket simulator: a skier's path gives the true forces and rotation,
 * then the phone's fixed-but-unknown angle, thigh movement, snow chatter, knocks, sensor noise
 * and gyro bias are added. Produces GPS, barometer and 50 Hz accelerometer + gyroscope streams
 * and the true turns, forces and path.
 */
class ImuSim(
    seed: Int = 1,
    /** How much of the skis' swing the phone follows: 1 = thigh, about 0.5 = quiet upper body. */
    val follow: Double = 1.0,
    val chatterG: Double = 0.35,
    /** Phone slowly slipping and rocking inside the pocket, degrees. */
    val rockDeg: Double = 6.0,
    /** Gyro bias left after Android's own calibration, rad/s. */
    val biasRad: Double = 0.003,
    val gpsHz: Int = 1,
    val gpsWhiteM: Double = 0.4,
    val gpsDriftM: Double = 3.0,
) {
    private val rnd = Random(seed)
    private val dt = 0.02
    val t0 = 1_766_000_000_000L
    private var k = 0L
    val nowMs: Long get() = t0 + k * 20

    private var x = 0.0; private var y = 0.0; private var alt = 3000.0
    private var psi = rnd.nextDouble() * 2 * PI
    private var vx = 0.0; private var vy = 0.0; private var vz = 0.0
    private var driftX = 0.0; private var driftY = 0.0
    private val mount = randomRotation()
    private val bias = DoubleArray(3) { biasRad * gauss() }
    private var prevR: Array<DoubleArray>? = null

    val gps = ArrayList<GpsFix>()
    val baro = ArrayList<PressureSample>()
    /** type (1 accel, 2 gyro), t µs, x, y, z */
    val imu = ArrayList<RawLog.Vec>()
    class TrueTurn(val startMs: Long, val endMs: Long, val left: Boolean, var peakG: Double = 0.0)
    val turns = ArrayList<TrueTurn>()
    /** True path at 50 Hz. */
    val pathT = ArrayList<Long>(); val pathX = ArrayList<Double>(); val pathY = ArrayList<Double>()

    fun gauss(): Double = sqrt(-2 * ln(rnd.nextDouble().coerceAtLeast(1e-12))) * cos(2 * PI * rnd.nextDouble())

    /** One 20 ms step at heading [head] (rad, counterclockwise), ground speed [v], dropping [down] m/s. */
    private fun step(head: Double, bodyHead: Double, v: Double, down: Double, flex: Double, chatter: Double, turn: TrueTurn? = null) {
        val nvx = v * cos(head); val nvy = v * sin(head); val nvz = -down
        val ax = (nvx - vx) / dt; val ay = (nvy - vy) / dt; val az = (nvz - vz) / dt
        vx = nvx; vy = nvy; vz = nvz
        x += vx * dt; y += vy * dt; alt += vz * dt
        val g = AirtimeDetector.G
        val f = doubleArrayOf(ax, ay, az + g)
        turn?.let { it.peakG = maxOf(it.peakG, norm(f) / g) }

        // Body leans into the turn along the force.
        val lat = -sin(head) * f[0] + cos(head) * f[1]
        val lean = atan2(lat, f[2]).coerceIn(-1.1, 1.1)
        val ts = k * dt
        val rock = Math.toRadians(rockDeg)
        val r = mul(mul(mul(mul(rz(bodyHead), rx(-lean)), ry(flex)),
            mul(rx(rock * sin(ts * 0.37)), rz(rock * 0.5 * sin(ts * 0.9 + 1)))), mount)
        val w = prevR?.let { p -> rate(p, r) } ?: DoubleArray(3)
        prevR = r
        val fb = mulT(r, f)
        val us = nowMs * 1000
        imu += RawLog.Vec(RawLog.GYRO, us + 3000, (w[0] + bias[0] + 0.01 * gauss()).toFloat(), (w[1] + bias[1] + 0.01 * gauss()).toFloat(), (w[2] + bias[2] + 0.01 * gauss()).toFloat())
        val knock = (if (chatter > 0.1 && rnd.nextDouble() < 0.002) 4 * g else 0.0) + (if (joltSteps-- > 0) joltG * g else 0.0)
        val s = chatter * g
        imu += RawLog.Vec(RawLog.ACCEL, us + 5000, (fb[0] + s * gauss() + knock).toFloat(), (fb[1] + s * gauss()).toFloat(), (fb[2] + s * gauss()).toFloat())

        pathT += nowMs; pathX += x; pathY += y
        val every = 50 / gpsHz
        if (k % every == 0L) {
            val tau = 40.0 * gpsHz
            driftX += -driftX / tau + gpsDriftM * sqrt(2 / tau) * gauss()
            driftY += -driftY / tau + gpsDriftM * sqrt(2 / tau) * gauss()
            gps += GpsFix(nowMs, lat(y + driftY + gpsWhiteM * gauss()), lon(x + driftX + gpsWhiteM * gauss()),
                alt + 5 * gauss(), (hypot(v, 0.0) + 0.3 * gauss()).coerceAtLeast(0.0), 4.0, 7.0)
        }
        if (k % 50 == 0L) baro += PressureSample(nowMs, Geo.altToPressureHPa(alt) + 0.02 * gauss())
        k++
    }

    fun lat(yy: Double) = 39.6 + yy / 111_320.0
    fun lon(xx: Double) = -106.0 + xx / (111_320.0 * cos(Math.toRadians(39.6)))

    /** [n] linked turns of about [turnS] seconds, swinging [swingDeg] either side of the fall line. */
    fun turns(n: Int, turnS: Double, swingDeg: Double, speed: Double, pitchDeg: Double = 12.0, jitter: Double = 0.1, bendDegPerS: Double = 0.0) {
        val a = Math.toRadians(swingDeg)
        var fall = psi
        var side = if (rnd.nextBoolean()) 1 else -1 // +1: starts swung right, turning left
        // Ease from straight into the first traverse.
        easeTo(fall - side * a, speed, pitchDeg, 1.5)
        repeat(n) {
            val dur = turnS * (1 + jitter * gauss()).coerceIn(0.6, 1.5)
            val steps = (dur / dt).toInt()
            val tt = TrueTurn(nowMs, nowMs + (steps * 20L), side > 0)
            for (i in 0 until steps) {
                fall += Math.toRadians(bendDegPerS) * dt
                val u = (i + 1.0) / steps
                val off = -side * a * cos(PI * u)
                val head = fall + off
                val flex = Math.toRadians(35 + 12 * sin(2 * PI * u)) + 0.03 * gauss() * 0.3
                step(head, fall + off * follow, speed, speed * sin(Math.toRadians(pitchDeg)) * cos(off), flex, chatterG, tt)
            }
            turns += tt
            side = -side
        }
        // Out of the last turn from where it pointed, not from where the first one began: that would be a blow.
        psi = fall - side * a
        easeTo(fall, speed, pitchDeg, 1.5)
    }

    private fun easeTo(target: Double, speed: Double, pitch: Double, s: Double) {
        val from = psi
        val v0 = hypot(vx, vy)
        val down0 = -vz
        val steps = (s / dt).toInt()
        for (i in 0 until steps) {
            val u = (i + 1.0) / steps
            val e = u * u * (3 - 2 * u)
            val h = from + (target - from) * e
            step(h, h, v0 + (speed - v0) * e, down0 + (speed * sin(Math.toRadians(pitch)) - down0) * e, Math.toRadians(35.0), chatterG)
        }
        psi = target
    }

    fun straight(seconds: Double, speed: Double, pitchDeg: Double = 12.0) {
        easeTo(psi, speed, pitchDeg, 1.5)
        repeat((seconds / dt).toInt()) {
            step(psi, psi, speed, speed * sin(Math.toRadians(pitchDeg)), Math.toRadians(35.0) + 0.05 * sin(it * dt * 7), chatterG)
        }
    }

    /** Skating on the flat: the leg swings side to side but the path is straight. */
    fun skate(seconds: Double, speed: Double = 4.0) {
        easeTo(psi, speed, 0.5, 1.5)
        repeat((seconds / dt).toInt()) {
            val s = sin(2 * PI * it * dt / 1.8)
            step(psi, psi + Math.toRadians(25.0) * s, speed, speed * 0.008, Math.toRadians(25.0), 0.15)
        }
    }

    fun stand(seconds: Double) {
        easeTo(psi, 0.0, 0.0, 1.0)
        repeat((seconds / dt).toInt()) { step(psi, psi + 0.3 * sin(it * dt * 0.5), 0.0, 0.0, 0.1, 0.02) }
    }

    private var joltSteps = 0
    private var joltG = 0.0
    /** A blow of about [g] lasting [ms], on top of whatever happens next. */
    fun jolt(g: Double, ms: Int = 100) { joltG = g; joltSteps = ms / 20 }

    /** Hits the snow with [g], slides to a halt in [slideS] while rolling about, then lies there for [downS]. */
    fun fall(g: Double, slideS: Double = 2.5, downS: Double = 20.0, pitchDeg: Double = 12.0) {
        jolt(g)
        val v0 = hypot(vx, vy)
        val steps = (slideS / dt).toInt()
        for (i in 0 until steps) {
            if (i == steps / 2) jolt(g * 0.6)
            val v = v0 * (1 - (i + 1.0) / steps)
            step(psi, psi + 2.5 * sin(i * dt * 2), v, v * sin(Math.toRadians(pitchDeg)), Math.toRadians(35.0) + 1.2 * i / steps, chatterG)
        }
        repeat((downS / dt).toInt()) { step(psi, psi + 0.4 * sin(it * dt * 0.6), 0.0, 0.0, 1.4, 0.08) }
    }

    /** An ordinary stop: skis across, [seconds] of scraping, then standing for [standS]. */
    fun stop(seconds: Double, scrapeG: Double = 0.6, standS: Double = 20.0, pitchDeg: Double = 12.0) {
        val v0 = hypot(vx, vy)
        val steps = (seconds / dt).toInt()
        for (i in 0 until steps) {
            val v = v0 * (1 - (i + 1.0) / steps)
            step(psi, psi + minOf(1.4, 4.0 * i / steps), v, v * sin(Math.toRadians(pitchDeg)), Math.toRadians(35.0), scrapeG)
        }
        repeat((standS / dt).toInt()) { step(psi, psi + 0.3 * sin(it * dt * 0.5), 0.0, 0.0, 0.1, 0.02) }
    }

    /** Chairlift: steady climb, swinging, tower bumps. */
    fun lift(rise: Double, climb: Double = 1.3, speed: Double = 4.5) {
        psi += PI
        easeTo(psi, speed, 0.0, 2.0)
        val steps = (rise / climb / dt).toInt()
        repeat(steps) {
            val tower = if ((it * dt) % 40 < 3) 0.3 else 0.03
            step(psi, psi + 0.15 * sin(it * dt * 0.8), speed, -climb, 1.4 + 0.1 * sin(it * dt * 1.7), tower)
        }
        psi += PI
        prevR = null
        stand(20.0)
    }

    fun motion(hasGyro: Boolean = true): List<MotionSample> =
        MotionProcessor.replay(if (hasGyro) imu else imu.filter { it.type == RawLog.ACCEL })

    fun summary(motion: List<MotionSample> = motion()): SessionSummary = SkiAnalyzer.analyze(gps, baro, motion = motion)

    // ---- rotations ---------------------------------------------------------------------
    private fun norm(v: DoubleArray) = sqrt(v.sumOf { it * it })
    private fun rx(a: Double) = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, cos(a), -sin(a)), doubleArrayOf(0.0, sin(a), cos(a)))
    private fun ry(a: Double) = arrayOf(doubleArrayOf(cos(a), 0.0, sin(a)), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(-sin(a), 0.0, cos(a)))
    private fun rz(a: Double) = arrayOf(doubleArrayOf(cos(a), -sin(a), 0.0), doubleArrayOf(sin(a), cos(a), 0.0), doubleArrayOf(0.0, 0.0, 1.0))
    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) = Array(3) { i -> DoubleArray(3) { j -> a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j] } }
    private fun mulT(a: Array<DoubleArray>, v: DoubleArray) = DoubleArray(3) { a[0][it] * v[0] + a[1][it] * v[1] + a[2][it] * v[2] }
    private fun randomRotation() = mul(mul(rz(rnd.nextDouble() * 2 * PI), ry(rnd.nextDouble() * 2 * PI)), rx(rnd.nextDouble() * 2 * PI))

    /** Phone-frame rotation rate that takes [a] to [b] in one step. */
    private fun rate(a: Array<DoubleArray>, b: Array<DoubleArray>): DoubleArray {
        val d = Array(3) { i -> DoubleArray(3) { j -> a[0][i] * b[0][j] + a[1][i] * b[1][j] + a[2][i] * b[2][j] } }
        return doubleArrayOf((d[2][1] - d[1][2]) / 2 / dt, (d[0][2] - d[2][0]) / 2 / dt, (d[1][0] - d[0][1]) / 2 / dt)
    }
}
