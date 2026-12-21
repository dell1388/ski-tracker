package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Realistic made-up ski days on a real mountain: Keystone, Colorado. Lifts and trails are the
 * real OpenStreetMap lines, with USGS 10 m elevations (resources/demo/keystone.json, made by
 * tools/fetch_mountain.py). A day walks in from the car, waits in lift lines of varying length,
 * rides real lifts, skis real trails (chaining trails at junctions down to a lift), stops mid-run,
 * jumps, breaks for lunch, and has GPS noise and barometer weather drift. The same map is the
 * day's pistes.json, so trail matching works offline.
 */
object DemoData {

    const val AREA = "Keystone, Colorado"
    const val ATTRIBUTION = "Map data © OpenStreetMap contributors (ODbL). Elevation: USGS."

    class Day(
        val startMs: Long,
        val gps: List<GpsFix>,
        val baro: List<PressureSample>,
        val jumps: List<Jump>,
        /** Overpass-format JSON of the mountain's trails and lifts (pistes.json). */
        val pistesJson: String,
    )

    /** Days at 9:00 local time, one per [everyDays], ending at [lastDayStartMs]. */
    fun season(days: Int, lastDayStartMs: Long, everyDays: Int = 4, seed: Int = 1): List<Day> =
        (0 until days).map { i ->
            generateDay(lastDayStartMs - (days - 1 - i) * everyDays * 86_400_000L, seed * 1000 + i)
        }

    fun generateDay(startMs: Long, seed: Int = 1): Day = Sim(mountain, startMs, Random(seed)).run()

    fun pistesJson(): String = mountain.json

    /** Names of the lifts the demo skier rides. */
    val liftNames: List<String> get() = mountain.usable.map { mountain.lifts[it].name }

    val startLiftName: String get() = mountain.lifts[mountain.start].name

    /** Number of distinct ways down from all usable lifts. */
    val routeCount: Int get() = mountain.usable.sumOf { mountain.routes[it]!!.size }

    // ---- the mountain (local metres: x east, y north) ------------------------------------

    private class P(val x: Double, val y: Double, val alt: Double)

    private class Lift(val name: String, val kind: String, val pts: List<P>, val speedMps: Double) {
        val bottom get() = pts.first()
        val top get() = pts.last()
    }

    private class Trail(val name: String?, val difficulty: String, val pts: List<P>)

    /** Part of a trail, from point index [from] down to [to]. */
    private class Seg(val trail: Int, val from: Int, val to: Int)

    /** A way down from lift [fromLift]'s top: trail segments, ending next to [endLift]'s bottom. */
    private class Route(val fromLift: Int, val segs: List<Seg>, val endLift: Int)

    private class Mountain(
        val lat0: Double,
        val lon0: Double,
        val lifts: List<Lift>,
        val trails: List<Trail>,
        val routes: Map<Int, List<Route>>,
        /** Lifts the skier can reach from the base and always get back from. */
        val usable: List<Int>,
        val start: Int,
        val json: String,
    )

    private val mountain: Mountain by lazy { load() }

    private const val TOP_REACH_M = 120.0      // trail starts this close to a lift's top
    private const val JUNCTION_M = 40.0        // trail end this close to another trail joins it
    private const val BOTTOM_REACH_M = 80.0    // run ends this close to a lift's bottom
    private const val MAX_ROUTES = 60
    private const val MAX_TRAILS = 6

    private fun load(): Mountain {
        val text = DemoData::class.java.getResourceAsStream("/demo/keystone.json")!!
            .bufferedReader().use { it.readText() }
        val root = Json.parse(text) as Map<*, *>
        val ways = (root["elements"] as List<*>).map { it as Map<*, *> }
        val allPts = ways.flatMap { (it["geometry"] as List<*>).map { g -> g as Map<*, *> } }
        val lat0 = allPts.sumOf { it["lat"] as Double } / allPts.size
        val lon0 = allPts.sumOf { it["lon"] as Double } / allPts.size
        val k = 111_320.0
        val kx = k * cos(Math.toRadians(lat0))
        fun pts(w: Map<*, *>) = (w["geometry"] as List<*>).map { g ->
            val m = g as Map<*, *>
            P(((m["lon"] as Double) - lon0) * kx, ((m["lat"] as Double) - lat0) * k, m["ele"] as Double)
        }

        val lifts = ArrayList<Lift>()
        val trails = ArrayList<Trail>()
        for (w in ways) {
            val tags = w["tags"] as Map<*, *>
            var p = pts(w)
            if (p.first().alt > p.last().alt) p = p.reversed()
            val aerial = tags["aerialway"] as String?
            if (aerial != null) {
                val speed = when (aerial) {
                    "gondola", "mixed_lift" -> 5.0
                    "cable_car" -> 8.0
                    "chair_lift" -> 4.5
                    "drag_lift", "t-bar", "j-bar", "platter" -> 2.5
                    else -> continue // magic carpets, rope tows
                }
                if (p.last().alt - p.first().alt < 40) continue
                lifts += Lift((tags["name"] as String?) ?: "Lift ${lifts.size + 1}", aerial, p, speed)
            } else {
                p = p.reversed() // trails run downhill
                if (p.first().alt - p.last().alt >= 20) {
                    trails += Trail(tags["name"] as String?, (tags["piste:difficulty"] as String?) ?: "intermediate", p)
                }
            }
        }

        fun d(a: P, b: P) = hypot(a.x - b.x, a.y - b.y)
        fun nearest(t: Trail, q: P): Int = t.pts.indices.minBy { d(t.pts[it], q) }

        // Ways down from each lift top: start on a trail near the top, follow it, and at its end
        // join any trail that carries on downhill, until the line passes a lift's bottom.
        val routes = HashMap<Int, List<Route>>()
        for ((li, lift) in lifts.withIndex()) {
            val found = ArrayList<Route>()
            fun walk(path: List<Seg>, seg: Seg, visited: Set<Int>) {
                if (found.size >= MAX_ROUTES) return
                val t = trails[seg.trail]
                val recorded = HashSet<Int>()
                for (i in seg.from + 1..seg.to) {
                    val q = t.pts[i]
                    if (lift.top.alt - q.alt < 60) continue
                    for ((lj, other) in lifts.withIndex()) {
                        if (lj !in recorded && d(q, other.bottom) <= BOTTOM_REACH_M) {
                            recorded += lj
                            found += Route(li, path + Seg(seg.trail, seg.from, i), lj)
                        }
                    }
                }
                if (path.size + 1 >= MAX_TRAILS) return
                val end = t.pts[seg.to]
                for ((tj, other) in trails.withIndex()) {
                    if (tj in visited) continue
                    val j = nearest(other, end)
                    if (j >= other.pts.size - 2 || d(other.pts[j], end) > JUNCTION_M) continue
                    if (other.pts[j].alt - other.pts.last().alt < 15) continue
                    walk(path + seg, Seg(tj, j, other.pts.size - 1), visited + tj)
                }
            }
            for ((ti, t) in trails.withIndex()) {
                val j = nearest(t, lift.top)
                if (d(t.pts[j], lift.top) > TOP_REACH_M || t.pts[j].alt - t.pts.last().alt < 30) continue
                walk(emptyList(), Seg(ti, j, t.pts.size - 1), setOf(ti))
            }
            routes[li] = found
        }

        // Keep lifts that can be reached from the base and always lead back into the set.
        val start = lifts.indices.filter { routes[it]!!.isNotEmpty() }.minBy { lifts[it].bottom.alt }
        var usable = lifts.indices.toSet()
        while (true) {
            val reach = hashSetOf(start)
            val todo = ArrayDeque(listOf(start))
            while (todo.isNotEmpty()) {
                val l = todo.removeFirst()
                for (r in routes[l]!!) if (r.endLift in usable && reach.add(r.endLift)) todo += r.endLift
            }
            val next = reach.filter { l -> routes[l]!!.any { it.endLift in reach } }.toSet()
            if (next == usable) break
            usable = next
        }
        val kept = routes.mapValues { (_, rs) -> rs.filter { it.endLift in usable } }
        return Mountain(lat0, lon0, lifts, trails, kept, usable.sorted(), start, text)
    }

    // ---- simulation (1 Hz) ---------------------------------------------------------------

    private class Sim(val m: Mountain, val startMs: Long, val rnd: Random) {
        val gps = ArrayList<GpsFix>()
        val baro = ArrayList<PressureSample>()
        val jumps = ArrayList<Jump>()
        var t = 0L // seconds since start
        val base = m.lifts[m.start].bottom
        val car = P(base.x + 90.0, base.y - 120.0, base.alt - 5)
        var x = car.x
        var y = car.y
        var alt = car.alt
        val drift = (rnd.nextDouble() - 0.5) * 3.0 // hPa of weather change over the day
        val dayS = 7 * 3600.0
        val kx = 111_320.0 * cos(Math.toRadians(m.lat0))

        fun gauss(): Double {
            val u = rnd.nextDouble().coerceAtLeast(1e-12)
            return sqrt(-2 * ln(u)) * cos(2 * PI * rnd.nextDouble())
        }

        fun tick(speed: Double) {
            val tMs = startMs + t * 1000
            val lat = m.lat0 + (y + 3 * gauss()) / 111_320.0
            val lon = m.lon0 + (x + 3 * gauss()) / kx
            val acc = 4.0 + 4 * rnd.nextDouble()
            gps += GpsFix(tMs, lat, lon, alt + 6 * gauss(), (speed + 0.3 * gauss()).coerceAtLeast(0.0), acc, acc * 1.6)
            val sea = 1013.25 + drift * (t / dayS)
            baro += PressureSample(tMs, Geo.altToPressureHPa(alt, sea) + 0.03 * gauss())
            t++
        }

        fun stand(seconds: Int) = repeat(seconds) { tick(0.0) }

        /** Walk (or skate) toward a point at walking pace. */
        fun walkTo(p: P, pace: Double = 1.1) {
            val d = hypot(p.x - x, p.y - y)
            val n = (d / pace).toInt().coerceAtLeast(1)
            val dx = (p.x - x) / n
            val dy = (p.y - y) / n
            val da = (p.alt - alt) / n
            repeat(n) { x += dx; y += dy; alt += da; tick(pace) }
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

        /**
         * Move along [pts] at [speed] m/s (3D distance), [lateral] metres off the line, calling
         * [each] with the fraction done after each second.
         */
        fun follow(pts: List<P>, speed: () -> Double, lateral: (Double) -> Double = { 0.0 }, each: (Double) -> Unit = {}) {
            val lens = pts.zipWithNext { a, b -> hypot(hypot(b.x - a.x, b.y - a.y), b.alt - a.alt) }
            val sum = lens.sum().coerceAtLeast(1e-6)
            var seg = 0
            var along = 0.0
            var total = 0.0
            while (true) {
                val v = speed()
                along += v; total += v
                while (seg < lens.size && along > lens[seg]) { along -= lens[seg]; seg++ }
                if (seg >= lens.size) break
                val a = pts[seg]; val b = pts[seg + 1]
                val f = along / lens[seg].coerceAtLeast(1e-6)
                val h = atan2(b.y - a.y, b.x - a.x)
                val off = lateral(total)
                x = a.x + (b.x - a.x) * f - sin(h) * off
                y = a.y + (b.y - a.y) * f + cos(h) * off
                alt = a.alt + (b.alt - a.alt) * f
                tick(v)
                each(total / sum)
            }
            val end = pts.last()
            x = end.x; y = end.y; alt = end.alt
        }

        fun ride(li: Int) {
            val l = m.lifts[li]
            x = l.bottom.x; y = l.bottom.y; alt = l.bottom.alt
            follow(l.pts, { l.speedMps })
            stand(20 + rnd.nextInt(60)) // get off, buckle up, look around
        }

        fun ski(r: Route) {
            val order = listOf("novice", "easy", "intermediate", "advanced", "expert", "extreme", "freeride")
            val hardest = r.segs.map { m.trails[it.trail].difficulty }.maxBy { order.indexOf(it) }
            val skill = when (hardest) {
                "novice" -> 6.0; "easy" -> 9.0; "intermediate" -> 12.0; "advanced" -> 12.5; else -> 11.0
            }
            val pace = skill * (0.85 + 0.3 * rnd.nextDouble())
            val stopAt = if (rnd.nextDouble() < 0.4) rnd.nextDouble() * 0.7 + 0.15 else -1.0
            val nJumps = if (hardest in setOf("advanced", "expert", "extreme", "intermediate", "freeride")) rnd.nextInt(3) else 0
            val jumpAt = List(nJumps) { 0.1 + 0.8 * rnd.nextDouble() }.sorted().toMutableList()
            var stopped = false
            val path = ArrayList<P>()
            for (s in r.segs) path += m.trails[s.trail].pts.subList(s.from, s.to + 1)
            walkTo(path.first(), 1.5) // from the top station to where the trail begins
            follow(
                path,
                speed = { (pace * (1 + 0.25 * sin(t / 6.0 * PI).let { it * it }) + 1.5 * gauss()).coerceIn(3.0, 27.0) },
                lateral = { along -> 9.0 * sin(along / 35.0 * PI) }, // turns
            ) { frac ->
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
            walkTo(m.lifts[r.endLift].bottom, 1.3) // skate over to the lift
        }

        /** Fewest routes from lift [from] back to lift [to] (empty if already there). */
        fun wayBack(from: Int, to: Int): List<Route> {
            if (from == to) return emptyList()
            val prev = HashMap<Int, Route>()
            val todo = ArrayDeque(listOf(from))
            val seen = hashSetOf(from)
            while (todo.isNotEmpty() && to !in prev) {
                val l = todo.removeFirst()
                for (r in m.routes[l]!!) if (seen.add(r.endLift)) { prev[r.endLift] = r; todo += r.endLift }
            }
            if (to !in prev) return emptyList()
            val out = ArrayList<Route>()
            var at = to
            while (at != from) { val r = prev[at]!!; out += r; at = r.fromLift }
            return out.reversed()
        }

        fun run(): Day {
            stand(60) // boots on
            walkTo(base)
            var at = m.start
            var lunched = false
            while (t < dayS) {
                queue(if (rnd.nextDouble() < 0.15) 600 + rnd.nextInt(600) else 30 + rnd.nextInt(300))
                ride(at)
                val options = m.routes[at]!!
                val r = options[rnd.nextInt(options.size)]
                ski(r)
                at = r.endLift
                if (!lunched && t > 3 * 3600) {
                    lunched = true
                    val b = m.lifts[at].bottom
                    walkTo(P(b.x - 50, b.y + 40, b.alt), 1.0) // to the lodge
                    stand(35 * 60 + rnd.nextInt(20 * 60))
                    walkTo(b, 1.0)
                }
            }
            // Ski back down to the base and walk to the car.
            for (r in wayBack(at, m.start)) {
                queue(60)
                ride(at)
                ski(r)
                at = r.endLift
            }
            walkTo(car)
            stand(30)
            return Day(startMs, gps, baro, jumps, m.json)
        }
    }
}
