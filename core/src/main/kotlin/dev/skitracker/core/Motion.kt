package dev.skitracker.core

import java.io.InputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One slice (~0.2 s) of motion, already independent of how the phone sits in the pocket.
 * [yawDps]: turning rate about the vertical, degrees/s, left (seen from above) positive;
 * NaN with no gyroscope. [loadG]: smoothed g-force, 1 = standing still.
 * [peakG]: hardest short knock in the slice.
 */
data class MotionSample(val tMs: Long, val yawDps: Double, val loadG: Double, val peakG: Double)

/**
 * Streaming accelerometer + gyroscope → [MotionSample]s at 5 Hz.
 *
 * The phone may sit at any angle and shift about, so nothing here uses the phone's own axes:
 *  - "Up" is the long-run average of the accelerometer, carried through every rotation by the
 *    gyroscope. Left and right turns lean the force opposite ways, so over a few turns it
 *    averages to true vertical.
 *  - Turning rate is the part of the gyroscope's rotation that is about "up".
 *  - G-force is the length of the smoothed force *vector*, also carried through rotations.
 *    Smoothing the vector (not its length) lets snow chatter cancel instead of adding up.
 */
class MotionProcessor(private val cfg: Config = Config(), private val hasGyro: Boolean = true) {

    data class Config(
        val outMs: Long = 200,
        /** How long "up" is averaged over; longer than a turn or two, short enough to beat gyro drift. */
        val upTauS: Double = 5.0,
        /** Smoothing of the g-force vector, applied twice. */
        val loadCutoffHz: Double = 2.0,
        /** Stronger samples are knocks, not turn force: capped before smoothing. */
        val clampG: Double = 4.0,
        /** Averaging for the hardest-knock value, in samples. */
        val peakSamples: Int = 3,
        /** Silence longer than this starts over (sensor was off). */
        val gapMs: Long = 500,
        /** Beyond what any phone's sensor measures: a broken reading, m/s² and rad/s. */
        val maxAccel: Double = 1000.0,
        val maxGyro: Double = 100.0,
    )

    private val up = DoubleArray(3)
    private val lp1 = DoubleArray(3)
    private val lp2 = DoubleArray(3)
    private var upAgeS = 0.0
    private var lastAccelUs = -1L
    private var lastGyroUs = -1L

    private var binStartMs = -1L
    private var yawSum = 0.0
    private var yawS = 0.0
    private var loadSum = 0.0
    private var loadN = 0
    private var peak = 0.0
    private val recent = ArrayDeque<Double>()

    /** Forget everything; call when a sensor is switched off. */
    fun reset() {
        upAgeS = 0.0
        lastAccelUs = -1; lastGyroUs = -1
        recent.clear()
        clearBin()
        binStartMs = -1
    }

    private fun clearBin() {
        yawSum = 0.0; yawS = 0.0; loadSum = 0.0; loadN = 0; peak = 0.0
    }

    /** False for readings that aren't numbers or can't be true. One of them in the running averages would spoil them for good. */
    private fun sane(x: Double, y: Double, z: Double, max: Double) = abs(x) <= max && abs(y) <= max && abs(z) <= max

    /** Rotation rate in rad/s, phone axes. */
    fun onGyro(tUs: Long, x: Double, y: Double, z: Double) {
        if (!sane(x, y, z, cfg.maxGyro)) return
        val dt = (tUs - lastGyroUs) / 1e6
        val fresh = lastGyroUs >= 0 && dt > 0 && dt * 1000 <= cfg.gapMs
        // Far back in time means the one before was stamped wrong: go on from here, don't wait for the clock to get there.
        if (lastGyroUs < tUs || -dt * 1000 > cfg.gapMs) lastGyroUs = tUs
        if (!fresh || upAgeS <= 0) return
        // Fixed-in-the-world vectors turn the opposite way as seen from the phone.
        rotate(up, x, y, z, -dt); rotate(lp1, x, y, z, -dt); rotate(lp2, x, y, z, -dt)
        val n = norm(up)
        if (n <= 1e-6) return
        yawSum += (x * up[0] + y * up[1] + z * up[2]) / n * dt
        yawS += dt
    }

    /** Accelerometer in m/s², gravity included. Returns a finished slice now and then. */
    fun onAccel(tUs: Long, x: Double, y: Double, z: Double): MotionSample? {
        if (!sane(x, y, z, cfg.maxAccel)) return null
        val tMs = tUs / 1000
        val dt = (tUs - lastAccelUs) / 1e6
        if (lastAccelUs >= 0 && dt <= 0 && -dt * 1000 <= cfg.gapMs) return null
        // A hole, or a time far off either way (see onGyro).
        if (lastAccelUs >= 0 && abs(dt) * 1000 > cfg.gapMs) reset()
        val first = lastAccelUs < 0
        lastAccelUs = tUs
        val g = AirtimeDetector.G
        var fx = x / g; var fy = y / g; var fz = z / g
        val mag = sqrt(fx * fx + fy * fy + fz * fz)
        if (mag > cfg.clampG) { val k = cfg.clampG / mag; fx *= k; fy *= k; fz *= k }
        if (first) {
            for (v in arrayOf(up, lp1, lp2)) { v[0] = fx; v[1] = fy; v[2] = fz }
            upAgeS = 0.02
            binStartMs = tMs
            return null
        }
        upAgeS += dt
        // A running average at first, so "up" settles quickly, then a steady memory.
        val ku = (dt / minOf(upAgeS, cfg.upTauS)).coerceAtMost(1.0)
        val rc = 1 / (2 * PI * cfg.loadCutoffHz)
        val k = dt / (dt + rc)
        blend(up, fx, fy, fz, ku)
        blend(lp1, fx, fy, fz, k)
        blend(lp2, lp1[0], lp1[1], lp1[2], k)

        recent.addLast(mag)
        while (recent.size > cfg.peakSamples) recent.removeFirst()
        if (recent.size == cfg.peakSamples) peak = maxOf(peak, recent.average())
        loadSum += norm(lp2); loadN++

        if (tMs - binStartMs < cfg.outMs) return null
        val yaw = if (hasGyro && yawS > 0) Math.toDegrees(yawSum / yawS) else Double.NaN
        val out = MotionSample((binStartMs + tMs) / 2, yaw, loadSum / loadN, peak)
        binStartMs = tMs
        clearBin()
        return out
    }

    private fun blend(v: DoubleArray, x: Double, y: Double, z: Double, k: Double) {
        v[0] += k * (x - v[0]); v[1] += k * (y - v[1]); v[2] += k * (z - v[2])
    }

    private fun norm(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    /** Rotates [v] by the rotation rate (x,y,z) held for [dt] seconds (Rodrigues). */
    private fun rotate(v: DoubleArray, x: Double, y: Double, z: Double, dt: Double) {
        val w = sqrt(x * x + y * y + z * z)
        val a = w * dt
        if (w < 1e-9) return
        val kx = x / w; val ky = y / w; val kz = z / w
        val c = cos(a); val s = sin(a)
        val d = (kx * v[0] + ky * v[1] + kz * v[2]) * (1 - c)
        val rx = v[0] * c + (ky * v[2] - kz * v[1]) * s + kx * d
        val ry = v[1] * c + (kz * v[0] - kx * v[2]) * s + ky * d
        val rz = v[2] * c + (kx * v[1] - ky * v[0]) * s + kz * d
        v[0] = rx; v[1] = ry; v[2] = rz
    }

    companion object {
        /** Runs a raw sensor log through the processor, for retuning on real days. */
        fun replay(records: List<RawLog.Record>, cfg: Config = Config()): List<MotionSample> {
            val vecs = records.filterIsInstance<RawLog.Vec>().sortedBy { it.tUs }
            val f = MotionFeed(cfg, hasGyro = vecs.any { it.type == RawLog.GYRO })
            return vecs.flatMap { f.on(it) } + f.drain()
        }
    }
}

/**
 * Puts the two sensors' readings back in the order they were taken before [MotionProcessor] gets
 * them. A phone may hold readings back with the screen off and hand over a stretch of one sensor,
 * then the same stretch of the other. Taken as they come, most slices would have no turning rate.
 */
class MotionFeed(cfg: MotionProcessor.Config = MotionProcessor.Config(), private val hasGyro: Boolean = true) {
    private class R(val tUs: Long, val x: Double, val y: Double, val z: Double)

    private val proc = MotionProcessor(cfg, hasGyro)
    private val accel = ArrayDeque<R>()
    private val gyro = ArrayDeque<R>()
    private var accelUs = Long.MIN_VALUE
    private var gyroUs = Long.MIN_VALUE

    fun on(v: RawLog.Vec): List<MotionSample> =
        if (v.type == RawLog.GYRO) onGyro(v.tUs, v.x.toDouble(), v.y.toDouble(), v.z.toDouble())
        else onAccel(v.tUs, v.x.toDouble(), v.y.toDouble(), v.z.toDouble())

    /** Rotation rate in rad/s. Returns the slices that are finished by it, usually none. */
    fun onGyro(tUs: Long, x: Double, y: Double, z: Double): List<MotionSample> {
        if (!hasGyro) return emptyList()
        gyroUs = tUs
        return add(gyro, R(tUs, x, y, z))
    }

    /** Accelerometer in m/s², gravity included. */
    fun onAccel(tUs: Long, x: Double, y: Double, z: Double): List<MotionSample> {
        accelUs = tUs
        return add(accel, R(tUs, x, y, z))
    }

    private fun add(q: ArrayDeque<R>, r: R): List<MotionSample> {
        // A sensor's own readings come in order, so a later time in front of this one was stamped wrong.
        while (q.isNotEmpty() && q.last().tUs > r.tUs) q.removeLast()
        q.addLast(r)
        // Not the same clock, or one has been silent for long: nothing to put in order.
        val apart = accelUs != Long.MIN_VALUE && gyroUs != Long.MIN_VALUE && abs(accelUs - gyroUs) > APART_US
        return move(apart)
    }

    /** What's still waiting, when the recording ends. */
    fun drain(): List<MotionSample> = move(true)

    private fun move(all: Boolean): List<MotionSample> {
        var out: ArrayList<MotionSample>? = null
        while (true) {
            val a = accel.firstOrNull()
            val g = gyro.firstOrNull()
            if (a == null && g == null) break
            // With one sensor silent, the other waits for it only so long.
            if (hasGyro && !all && (a == null || g == null)) {
                val q = if (a == null) gyro else accel
                if (q.last().tUs - q.first().tUs <= WAIT_US) break
            }
            if (a == null || (g != null && g.tUs <= a.tUs)) {
                gyro.removeFirst().let { proc.onGyro(it.tUs, it.x, it.y, it.z) }
            } else {
                accel.removeFirst().let { proc.onAccel(it.tUs, it.x, it.y, it.z) }?.let { m -> (out ?: ArrayList<MotionSample>(4).also { out = it }) += m }
            }
        }
        return out ?: emptyList()
    }

    private companion object { const val WAIT_US = 15_000_000L; const val APART_US = 60_000_000L }
}

/** Notices when the phone stops sending motion readings, or sends the same one over and over. Times are when readings arrive. */
class MotionWatch(startMs: Long, hasAccel: Boolean, hasGyro: Boolean) {
    enum class Which { ACCEL, GYRO }

    private inner class One(val which: Which, var goodMs: Long, var fresh: Int = 0, var restartMs: Long = 0)

    private val accel = if (hasAccel) One(Which.ACCEL, startMs) else null
    private val gyro = if (hasGyro) One(Which.GYRO, startMs) else null
    private var checkMs = startMs
    private var gx = Double.NaN
    private var gy = Double.NaN
    private var gz = Double.NaN
    /** Weakest and strongest acceleration since the gyroscope's reading last changed. */
    private var lo = Double.MAX_VALUE
    private var hi = 0.0

    fun onAccel(x: Double, y: Double, z: Double) {
        val a = sqrt(x * x + y * y + z * z)
        if (a.isNaN()) return
        accel?.let { it.fresh++ }
        if (a < lo) lo = a
        if (a > hi) hi = a
    }

    fun onGyro(x: Double, y: Double, z: Double) {
        if (x.isNaN() || y.isNaN() || z.isNaN()) return
        val same = x == gx && y == gy && z == gz
        // Lying still it may well say 0, 0, 0 for hours; being shaken it can't.
        if (same && hi - lo > SHAKEN) return
        gyro?.let { it.fresh++ }
        if (!same) { gx = x; gy = y; gz = z; lo = Double.MAX_VALUE; hi = 0.0 }
    }

    /** Call every 10 s or so. Returns the sensors to switch off and on again now. */
    fun check(nowMs: Long): List<Which> {
        val s = (nowMs - checkMs) / 1000.0
        if (s < 1) return emptyList()
        checkMs = nowMs
        return listOfNotNull(accel, gyro).filter { o ->
            if (o.fresh >= s * MIN_HZ) o.goodMs = nowMs
            o.fresh = 0
            (nowMs - o.goodMs >= SILENT_MS && nowMs - o.restartMs >= AGAIN_MS).also { if (it) o.restartMs = nowMs }
        }.map { it.which }
    }

    /** Since when turns can't be counted; 0 while all is well or it may still be a hiccup. */
    fun lostMs(): Long = listOfNotNull(accel, gyro).minOfOrNull { it.goodMs }?.takeIf { checkMs - it >= LOST_MS } ?: 0L

    private companion object {
        /** A turn can't be made out from fewer readings than this. */
        const val MIN_HZ = 5
        const val SHAKEN = 5.0
        const val SILENT_MS = 20_000L
        const val AGAIN_MS = 60_000L
        const val LOST_MS = 60_000L
    }
}

/** A day's motion slices made again from its raw logs, for stretches the recorder missed or got wrong. */
object MotionRebuild {
    /** [logs] are opened one after the other and read as they stream, so an 8 hour log fits in memory. */
    fun fromRaw(logs: List<() -> InputStream>): List<MotionSample> = logs.flatMap { open ->
        val f = MotionFeed()
        val out = ArrayList<MotionSample>()
        RawLog.each(open()) { if (it is RawLog.Vec) out += f.on(it) }
        out += f.drain()
        out
    }

    /** [rebuilt] where there is any, [recorded] for the rest of the day. */
    fun merge(recorded: List<MotionSample>, rebuilt: List<MotionSample>): List<MotionSample> {
        if (rebuilt.isEmpty()) return recorded
        val r = rebuilt.sortedBy { it.tMs }
        var i = 0
        val keep = recorded.sortedBy { it.tMs }.filter { m ->
            while (i < r.size && r[i].tMs < m.tMs - NEAR_MS) i++
            i >= r.size || r[i].tMs > m.tMs + NEAR_MS
        }
        return (keep + r).sortedBy { it.tMs }
    }

    private const val NEAR_MS = 1000L
}
