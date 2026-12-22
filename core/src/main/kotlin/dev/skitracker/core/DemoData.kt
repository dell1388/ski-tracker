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
        val motion: List<MotionSample> = emptyList(),
    )

    /** Days at 9:00 local time, one per [everyDays], ending at [lastDayStartMs]. */
    fun season(days: Int, lastDayStartMs: Long, everyDays: Int = 4, seed: Int = 1): List<Day> =
        (0 until days).map { i ->
            generateDay(lastDayStartMs - (days - 1 - i) * everyDays * 86_400_000L, seed * 1000 + i)
        }

    fun generateDay(startMs: Long, seed: Int = 1): Day = Sim(mountain, startMs, Random(seed)).run()

    fun pistesJson(): String = mountain.json

    /** Names of the lifts the demo skier can ride. */
    val liftNames: List<String> get() = mountain.usable.map { mountain.lifts[it].name }

    val startLiftName: String get() = mountain.lifts[mountain.start].name

    /** Number of lift-to-lift ways down among the usable lifts. */
    val routeCount: Int get() = mountain.usable.sumOf { mountain.leadsTo[it].size }

    // ---- the mountain (local metres: x east, y north) ------------------------------------

    private class P(val x: Double, val y: Double, val alt: Double)

    private class Lift(val name: String, val kind: String, val pts: List<P>, val speedMps: Double) {
        val bottom get() = pts.first()
        val top get() = pts.last()
    }

    /**
     * Trails as one graph of points: each point leads to the next one down its trail, and to
     * points of other trails within [JUNCTION_M] that carry on downhill (junctions, merges and
     * branches). [ends] says which lift bottoms a point is next to; [reach] which lifts a skier
     * at that point can still get to.
     */
    private class Mountain(
        val lat0: Double,
        val lon0: Double,
        val lifts: List<Lift>,
        val node: List<P>,
        val trailOf: IntArray,
        val difficulty: List<String>,
        val next: Array<IntArray>,
        val ends: Array<IntArray>,
        val reach: Array<BooleanArray>,
        /** Points a skier can start from at each lift's top. */
        val starts: Array<IntArray>,
        /** For each lift, the lifts it has a way down to. */
        val leadsTo: Array<IntArray>,
        /** Lifts reachable from the base that always lead back into the set. */
        val usable: List<Int>,
        val start: Int,
        val json: String,
    )

    private val mountain: Mountain by lazy { load() }

    private const val TOP_REACH_M = 120.0      // trail points this close to a lift's top are a start
    private const val JUNCTION_M = 30.0        // trails this close are joined
    private const val BOTTOM_REACH_M = 120.0   // run may end this close to a lift's bottom
    private const val MIN_DROP_M = 40.0        // a run drops at least this far

    private fun dist(a: P, b: P) = hypot(a.x - b.x, a.y - b.y)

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
        val trails = ArrayList<List<P>>()
        val difficulty = ArrayList<String>()
        for (w in ways) {
            val tags = w["tags"] as Map<*, *>
            var p = pts(w)
            if (p.first().alt > p.last().alt) p = p.reversed() // now uphill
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
            } else if (p.last().alt - p.first().alt >= 10) {
                trails += p.reversed() // trails run downhill
                difficulty += (tags["piste:difficulty"] as String?) ?: "intermediate"
            }
        }

        val node = ArrayList<P>()
        val trailOfL = ArrayList<Int>()
        for ((ti, t) in trails.withIndex()) for (q in t) { node += q; trailOfL += ti }
        val n = node.size
        val trailOf = trailOfL.toIntArray()

        // Spatial grid for neighbour lookups.
        val cell = 50.0
        val grid = HashMap<Long, MutableList<Int>>()
        fun key(cx: Int, cy: Int) = cx.toLong() * 1_000_003L + cy
        for (i in 0 until n) grid.getOrPut(key(Math.floorDiv(node[i].x.toInt(), 50), Math.floorDiv(node[i].y.toInt(), 50))) { ArrayList() } += i
        fun near(q: P, r: Double): List<Int> {
            val span = kotlin.math.ceil(r / cell).toInt()
            val cx = Math.floorDiv(q.x.toInt(), 50); val cy = Math.floorDiv(q.y.toInt(), 50)
            val out = ArrayList<Int>()
            for (a in cx - span..cx + span) for (b in cy - span..cy + span)
                grid[key(a, b)]?.forEach { if (dist(node[it], q) <= r) out += it }
            return out
        }
        fun isLast(i: Int) = i + 1 >= n || trailOf[i + 1] != trailOf[i]

        val next = Array(n) { i ->
            val out = ArrayList<Int>()
            if (!isLast(i)) out += i + 1
            for (j in near(node[i], JUNCTION_M)) {
                if (trailOf[j] == trailOf[i] || isLast(j)) continue
                if (node[j].alt <= node[i].alt + 5) out += j
            }
            out.toIntArray()
        }
        val ends = Array(n) { i -> lifts.indices.filter { dist(node[i], lifts[it].bottom) <= BOTTOM_REACH_M }.toIntArray() }

        // Which lifts each point can still reach: walk back from each lift's bottom.
        val prev = Array(n) { ArrayList<Int>() }
        for (i in 0 until n) for (j in next[i]) prev[j] += i
        val reach = Array(n) { BooleanArray(lifts.size) }
        for (l in lifts.indices) {
            val todo = ArrayDeque<Int>()
            for (i in 0 until n) if (l in ends[i]) { reach[i][l] = true; todo += i }
            while (todo.isNotEmpty()) {
                val i = todo.removeFirst()
                for (p in prev[i]) if (!reach[p][l]) { reach[p][l] = true; todo += p }
            }
        }
        val starts = Array(lifts.size) { l -> near(lifts[l].top, TOP_REACH_M).sorted().toIntArray() }
        val leadsTo = Array(lifts.size) { l ->
            lifts.indices.filter { e ->
                starts[l].any { reach[it][e] } && lifts[l].top.alt - lifts[e].bottom.alt >= MIN_DROP_M
            }.toIntArray()
        }

        // Keep lifts that can be reached from the base and always lead back into the set.
        val start = lifts.indices.filter { leadsTo[it].isNotEmpty() }.minBy { lifts[it].bottom.alt }
        var usable = lifts.indices.toSet()
        while (true) {
            val seen = hashSetOf(start)
            val todo = ArrayDeque(listOf(start))
            while (todo.isNotEmpty()) {
                val l = todo.removeFirst()
                for (e in leadsTo[l]) if (e in usable && seen.add(e)) todo += e
            }
            val keep = seen.filter { l -> leadsTo[l].any { it in seen } }.toSet()
            if (keep == usable) break
            usable = keep
        }
        val kept = Array(lifts.size) { l -> leadsTo[l].filter { it in usable }.toIntArray() }
        return Mountain(lat0, lon0, lifts, node, trailOf, difficulty, next, ends, reach, starts, kept, usable.sorted(), start, text)
    }

    /** A way down from lift [from]'s top to lift [to]'s bottom, as graph points. */
    private fun route(m: Mountain, from: Int, to: Int, rnd: Random): List<Int> {
        val top = m.lifts[from].top
        val maxAlt = top.alt - MIN_DROP_M
        val firsts = m.starts[from].filter { m.reach[it][to] }
        var at = firsts[rnd.nextInt(firsts.size)]
        val path = arrayListOf(at)
        val visited = hashSetOf(at)
        var stay = 0.6 + 0.35 * rnd.nextDouble() // how much this skier sticks to one trail
        repeat(5000) {
            if (to in m.ends[at] && m.node[at].alt <= maxAlt &&
                (m.next[at].none { m.reach[it][to] && it !in visited } || rnd.nextDouble() < 0.5)
            ) return path
            val opts = m.next[at].filter { m.reach[it][to] && it !in visited }
            val step = when {
                opts.isEmpty() -> return path + shortest(m, at, to, maxAlt).drop(1)
                opts.size > 1 && opts[0] == at + 1 && m.trailOf[at + 1] == m.trailOf[at] && rnd.nextDouble() < stay -> opts[0]
                else -> opts[rnd.nextInt(opts.size)]
            }
            path += step; visited += step; at = step
        }
        return path
    }

    /** Fewest points from [from] to a point next to lift [to]'s bottom. */
    private fun shortest(m: Mountain, from: Int, to: Int, maxAlt: Double): List<Int> {
        val back = HashMap<Int, Int>()
        val todo = ArrayDeque(listOf(from))
        back[from] = from
        while (todo.isNotEmpty()) {
            val i = todo.removeFirst()
            if (to in m.ends[i] && m.node[i].alt <= maxAlt) {
                val out = arrayListOf(i)
                var c = i
                while (c != from) { c = back[c]!!; out += c }
                return out.reversed()
            }
            for (j in m.next[i]) if (j !in back) { back[j] = i; todo += j }
        }
        return listOf(from)
    }

    // ---- simulation (1 Hz) ---------------------------------------------------------------

    private class Sim(val m: Mountain, val startMs: Long, val rnd: Random) {
        val gps = ArrayList<GpsFix>()
        val baro = ArrayList<PressureSample>()
        val jumps = ArrayList<Jump>()
        val motion = ArrayList<MotionSample>()
        // Separate randomness, so adding motion data left the rest of each day as it was.
        val mrnd = Random(startMs)
        /** How much the skier tires by the end: every other day a lot, otherwise not at all. */
        val fade = if (startMs / 86_400_000L / 4 % 2 == 0L) 0.3 else 0.0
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

        /** A second of motion data: linked turns while [skiing], quiet otherwise. */
        fun move(tMs: Long, speed: Double) {
            for (i in 0 until 5) {
                val at = tMs + i * 200L
                var yaw = 4 * (mrnd.nextDouble() - 0.5)
                var load = 1.0
                if (speed >= 3 && skiing) {
                    if (at >= turnEnd) {
                        val tired = fade * t / dayS
                        val jitter = 0.08 + 0.7 * tired
                        turnStart = at
                        turnEnd = at + ((1.5 + 1.0 * paceShare) * 1000 * (1 + jitter * (2 * mrnd.nextDouble() - 1) * 1.7)).toLong().coerceAtLeast(500)
                        turnLeft = !turnLeft
                        swingFrom = heading
                        swingTo = (if (turnLeft) 1 else -1) * (38 + 10 * mrnd.nextDouble()) * (1 - tired)
                    }
                    val d = (turnEnd - turnStart) / 1000.0
                    val u = ((at - turnStart) / 1000.0 / d).coerceIn(0.0, 1.0)
                    heading = swingFrom + (swingTo - swingFrom) * (1 - cos(PI * u)) / 2
                    val dps = (swingTo - swingFrom) * PI / 2 / d * sin(PI * u)
                    yaw += dps
                    side = side * 0.99 + speed * 0.2 * sin(Math.toRadians(heading))
                    // Skidding bleeds off part of the sideways force.
                    val push = 0.75 * speed * Math.toRadians(dps) / 9.81
                    load = sqrt(1 + push * push) + 0.04 * (mrnd.nextDouble() - 0.5)
                }
                val knock = if (skiing) 0.3 + 0.5 * mrnd.nextDouble() + (if (mrnd.nextDouble() < 0.004) 1.5 else 0.0) else 0.05
                motion += MotionSample(at, yaw, load, load + knock)
            }
        }
        var skiing = false
        var turnStart = 0L
        var turnEnd = 0L
        var turnLeft = false
        /** Heading off the trail's line (degrees, left positive) and the swing this turn makes. */
        var heading = 0.0
        var swingFrom = 0.0
        var swingTo = 0.0
        /** Metres left of the trail's line, from the same turns as the motion data. */
        var side = 0.0
        // GPS error drifts slowly; it doesn't jump about from fix to fix.
        var driftX = 0.0
        var driftY = 0.0
        fun drift(d: Double) = d * 0.975 + 2.5 * 0.22 * (mrnd.nextDouble() + mrnd.nextDouble() + mrnd.nextDouble() - 1.5) * 2
        var paceShare = 0.5

        fun tick(speed: Double) {
            val tMs = startMs + t * 1000
            move(tMs, speed)
            driftX = drift(driftX); driftY = drift(driftY)
            val lat = m.lat0 + (y + driftY + 0.4 * gauss()) / 111_320.0
            val lon = m.lon0 + (x + driftX + 0.4 * gauss()) / kx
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

        fun ski(from: Int, to: Int) {
            val nodes = route(m, from, to, rnd)
            val order = listOf("novice", "easy", "intermediate", "advanced", "expert", "extreme", "freeride")
            val hardest = nodes.map { m.difficulty[m.trailOf[it]] }.maxBy { order.indexOf(it) }
            val skill = when (hardest) {
                "novice" -> 6.0; "easy" -> 9.0; "intermediate" -> 12.0; "advanced" -> 12.5; else -> 11.0
            }
            val pace = skill * (0.85 + 0.3 * rnd.nextDouble()) * (1 - fade * t / dayS)
            paceShare = (pace / 14).coerceIn(0.2, 1.0)
            val stopAt = if (rnd.nextDouble() < 0.4) rnd.nextDouble() * 0.7 + 0.15 else -1.0
            val nJumps = if (hardest in setOf("advanced", "expert", "extreme", "intermediate", "freeride")) rnd.nextInt(3) else 0
            val jumpAt = List(nJumps) { 0.1 + 0.8 * rnd.nextDouble() }.sorted().toMutableList()
            var stopped = false
            val path = nodes.map { m.node[it] }
            walkTo(path.first(), 1.5) // from the top station to where the trail begins
            skiing = true
            side = 0.0; heading = 0.0
            if (path.size >= 2) follow(
                path,
                speed = { (pace * (1 + 0.25 * sin(t / 6.0 * PI).let { it * it }) + 1.5 * gauss()).coerceIn(3.0, 27.0) },
                lateral = { side }, // turns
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
            skiing = false
            walkTo(m.lifts[to].bottom, 1.3) // skate over to the lift
        }

        /** Fewest lifts from [from] back to [to] (empty if already there). */
        fun wayBack(from: Int, to: Int): List<Int> {
            if (from == to) return emptyList()
            val prev = HashMap<Int, Int>()
            val todo = ArrayDeque(listOf(from))
            while (todo.isNotEmpty() && to !in prev) {
                val l = todo.removeFirst()
                for (e in m.leadsTo[l]) if (e != from && e !in prev) { prev[e] = l; todo += e }
            }
            if (to !in prev) return emptyList()
            val out = arrayListOf(to)
            var at = to
            while (prev[at] != from) { at = prev[at]!!; out += at }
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
                val options = m.leadsTo[at]
                val to = options[rnd.nextInt(options.size)]
                ski(at, to)
                at = to
                if (!lunched && t > 3 * 3600) {
                    lunched = true
                    val b = m.lifts[at].bottom
                    walkTo(P(b.x - 50, b.y + 40, b.alt), 1.0) // to the lodge
                    stand(35 * 60 + rnd.nextInt(20 * 60))
                    walkTo(b, 1.0)
                }
            }
            // Ski back down to the base and walk to the car.
            for (to in wayBack(at, m.start)) {
                queue(60)
                ride(at)
                ski(at, to)
                at = to
            }
            walkTo(car)
            stand(30)
            return Day(startMs, gps, baro, jumps, m.json, motion)
        }
    }
}
