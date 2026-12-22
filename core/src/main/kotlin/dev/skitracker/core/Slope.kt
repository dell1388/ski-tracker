package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Steepness shading from Terrarium elevation tiles (elevation = R·256 + G + B/256 − 32768 m),
 * in avalanche-map bands: 25–30° yellow, 30–35° orange, 35–40° red, 40–45° purple, 45°+ dark
 * purple. Flatter ground is left clear.
 */
object Slope {
    const val TERRARIUM = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/%d/%d/%d.png"
    const val MAX_ZOOM = 15

    data class Band(val fromDeg: Double, val argb: Int, val label: String)

    val bands = listOf(
        Band(25.0, 0x99FFEB3B.toInt(), "25–30°"),
        Band(30.0, 0x99FF9800.toInt(), "30–35°"),
        Band(35.0, 0x99F44336.toInt(), "35–40°"),
        Band(40.0, 0x999C27B0.toInt(), "40–45°"),
        Band(45.0, 0x994A148C.toInt(), "45°+"),
    )

    fun elevation(argb: Int): Double {
        val r = (argb shr 16) and 0xFF; val g = (argb shr 8) and 0xFF; val b = argb and 0xFF
        return r * 256.0 + g + b / 256.0 - 32768.0
    }

    /** Latitude of a tile row's centre. */
    private fun latOf(z: Int, tileY: Int, py: Int, size: Int): Double {
        val n = PI - 2 * PI * (tileY + (py + 0.5) / size) / 2.0.pow(z)
        return Math.toDegrees(atan(0.5 * (exp(n) - exp(-n))))
    }

    /** Slope in degrees for each pixel of a [size]×[size] Terrarium tile at zoom [z], row [tileY]. */
    fun degrees(pixels: IntArray, size: Int, z: Int, tileY: Int): DoubleArray {
        val e = DoubleArray(size * size) { elevation(pixels[it]) }
        val out = DoubleArray(size * size)
        for (y in 0 until size) {
            val mpp = 156_543.034 * cos(Math.toRadians(latOf(z, tileY, y, size))) / 2.0.pow(z) * (256.0 / size)
            for (x in 0 until size) {
                val l = e[y * size + maxOf(0, x - 1)]; val r = e[y * size + minOf(size - 1, x + 1)]
                val u = e[maxOf(0, y - 1) * size + x]; val d = e[minOf(size - 1, y + 1) * size + x]
                val dx = (r - l) / ((minOf(size - 1, x + 1) - maxOf(0, x - 1)) * mpp)
                val dy = (d - u) / ((minOf(size - 1, y + 1) - maxOf(0, y - 1)) * mpp)
                out[y * size + x] = Math.toDegrees(atan(hypot(dx, dy)))
            }
        }
        return out
    }

    fun colorFor(deg: Double): Int = bands.lastOrNull { deg >= it.fromDeg }?.argb ?: 0

    /** ARGB shading for a Terrarium tile. */
    fun shade(pixels: IntArray, size: Int, z: Int, tileY: Int): IntArray =
        degrees(pixels, size, z, tileY).let { d -> IntArray(d.size) { colorFor(d[it]) } }
}
