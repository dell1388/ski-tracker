package dev.skitracker.core

import kotlin.math.PI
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

    /** Rotation rate in rad/s, phone axes. */
    fun onGyro(tUs: Long, x: Double, y: Double, z: Double) {
        val dt = (tUs - lastGyroUs) / 1e6
        val fresh = lastGyroUs >= 0 && dt > 0 && dt * 1000 <= cfg.gapMs
        if (lastGyroUs in 0 until tUs || lastGyroUs < 0) lastGyroUs = tUs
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
        val tMs = tUs / 1000
        val dt = (tUs - lastAccelUs) / 1e6
        if (lastAccelUs >= 0 && (dt <= 0)) return null
        if (lastAccelUs >= 0 && dt * 1000 > cfg.gapMs) reset()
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
            val p = MotionProcessor(cfg, hasGyro = vecs.any { it.type == RawLog.GYRO })
            return vecs.mapNotNull { r ->
                if (r.type == RawLog.GYRO) {
                    p.onGyro(r.tUs, r.x.toDouble(), r.y.toDouble(), r.z.toDouble()); null
                } else p.onAccel(r.tUs, r.x.toDouble(), r.y.toDouble(), r.z.toDouble())
            }
        }
    }
}
