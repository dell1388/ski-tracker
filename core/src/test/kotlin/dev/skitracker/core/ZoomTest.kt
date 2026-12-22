package dev.skitracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZoomTest {
    @Test
    fun zoomKeepsWhatIsUnderTheFingers() {
        val w = ZoomWindow.FULL.zoom(4.0, 0.3, 0.001)
        assertEquals(0.25, w.width, 1e-9)
        assertEquals(0.3, w.start + 0.3 * w.width, 1e-9)
        val back = w.zoom(0.25, 0.3, 0.001)
        assertEquals(0.0, back.start, 1e-9); assertEquals(1.0, back.end, 1e-9); assertTrue(back.isFull)
    }

    @Test
    fun staysInsideTheChart() {
        assertEquals(ZoomWindow.FULL, ZoomWindow.FULL.zoom(0.2, 0.9, 0.01))
        val w = ZoomWindow.FULL.zoom(1e9, 0.5, 0.02)
        assertEquals(0.02, w.width, 1e-9)
        assertEquals(1.0, w.pan(1000.0).end, 1e-9)
        assertEquals(0.0, w.pan(-1000.0).start, 1e-9)
        assertEquals(0.02, w.pan(-1000.0).width, 1e-9)
        // Zooming out next to an end can't leave the chart.
        val out = ZoomWindow(0.9, 1.0).zoom(0.5, 0.0, 0.01)
        assertTrue(out.start >= 0 && out.end <= 1.0 && abs(out.width - 0.2) < 1e-9)
        assertEquals(w, w.zoom(Double.NaN, 0.5, 0.01)); assertEquals(w, w.zoom(0.0, 0.5, 0.01))
        // A chart shorter than the closest zoom just stays whole.
        assertEquals(ZoomWindow.FULL, ZoomWindow.FULL.zoom(3.0, 0.5, 5.0))
    }

    @Test
    fun windowReachesBothEdgesAndKeepsPeaks() {
        val p = (0 until 10_000).map { ChartPoint(it * 10.0, if (it == 5_003) 99.0 else (it % 5).toDouble()) }
        val w = Insights.window(p, 49_995.0, 50_105.0, 500, { it.x }, { it.y })
        assertEquals(49_990.0, w.first().x); assertEquals(50_110.0, w.last().x); assertEquals(99.0, w.maxOf { it.y })
        val all = Insights.window(p, 0.0, 99_990.0, 400, { it.x }, { it.y })
        assertTrue(all.size <= 410); assertEquals(p.first(), all.first()); assertEquals(p.last(), all.last()); assertEquals(99.0, all.maxOf { it.y })
        // Between two points: just those two.
        assertEquals(2, Insights.window(p, 101.0, 102.0, 400, { it.x }, { it.y }).size)
        assertEquals(1, Insights.window(p.take(1), 0.0, 5.0, 400, { it.x }, { it.y }).size)
        assertTrue(Insights.window(emptyList<ChartPoint>(), 0.0, 1.0, 10, { it.x }, { it.y }).isEmpty())
    }
}
