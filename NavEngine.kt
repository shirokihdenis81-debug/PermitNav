package com.sotfar.permitnav

import org.json.JSONObject
import kotlin.math.*

/** One maneuver from the permit route. */
data class Step(
    val road: String,
    val text: String,
    val lat: Double,
    val lon: Double,
    val via: List<Pair<Double, Double>> = emptyList()
)

/** What the UI shows after every GPS fix. */
data class NavState(
    val stepIndex: Int,          // index of the next maneuver in steps
    val distToNextM: Double,     // meters to the next maneuver along the route
    val alongM: Double,          // meters traveled along the route
    val totalM: Double,
    val speedMps: Double,
    val offRoute: Boolean,
    val finished: Boolean
)

/** Route geometry + position matching + voice prompt decisions. No Android code here. */
class NavEngine(val steps: List<Step>) {

    private val lat = ArrayList<Double>()
    private val lon = ArrayList<Double>()
    private val cum: DoubleArray
    val manAt: DoubleArray            // distance along the route of each maneuver
    val totalM: Double

    init {
        require(steps.size >= 2) { "В маршруте меньше двух точек" }
        val man = ArrayList<Int>()
        for (s in steps) {
            for (v in s.via) { lat += v.first; lon += v.second }
            lat += s.lat; lon += s.lon
            man += lat.size - 1
        }
        cum = DoubleArray(lat.size)
        for (i in 1 until lat.size) cum[i] = cum[i - 1] + dist(lat[i - 1], lon[i - 1], lat[i], lon[i])
        manAt = DoubleArray(man.size) { cum[man[it]] }
        totalM = cum.last()
    }

    // ---- position matching ----
    private var seg = 0
    private var along = 0.0
    private var offCount = 0
    private var offRoute = false
    private var offAnnounced = false

    /** Point on the route at a given distance (used by simulation). */
    fun pointAt(d: Double): Pair<Double, Double> {
        val x = d.coerceIn(0.0, totalM)
        var i = 0
        while (i < cum.size - 2 && cum[i + 1] < x) i++
        val len = cum[i + 1] - cum[i]
        val t = if (len > 0) (x - cum[i]) / len else 0.0
        return Pair(lat[i] + (lat[i + 1] - lat[i]) * t, lon[i] + (lon[i + 1] - lon[i]) * t)
    }

    /** Feed one GPS fix. Returns state plus any phrases to speak now. */
    fun update(fLat: Double, fLon: Double, speedMps: Double): Pair<NavState, List<String>> {
        // search a window around the last segment; full scan if lost
        val from = if (offRoute) 0 else max(0, seg - 3)
        val to = if (offRoute) cum.size - 2 else min(cum.size - 2, seg + 60)
        var best = Double.MAX_VALUE; var bestSeg = seg; var bestAlong = along
        for (i in from..to) {
            val (d, t) = project(fLat, fLon, i)
            val a = cum[i] + t * (cum[i + 1] - cum[i])
            // small penalty for going backwards, so a parallel return road doesn't win
            val score = d + if (a < along - 300) 500.0 else 0.0
            if (score < best) { best = score; bestSeg = i; bestAlong = a }
        }
        val lateral = project(fLat, fLon, bestSeg).first
        if (lateral > OFF_ROUTE_M) offCount++ else { offCount = 0; offRoute = false; offAnnounced = false }
        if (offCount >= 5) offRoute = true
        if (!offRoute) { seg = bestSeg; along = bestAlong }

        val say = ArrayList<String>()
        if (offRoute && !offAnnounced) { say += "Внимание. Вы ушли с маршрута пермита."; offAnnounced = true }

        var k = 1
        while (k < manAt.size && manAt[k] <= along + 5) k++
        val finished = k >= manAt.size
        val distNext = if (finished) 0.0 else manAt[k] - along

        if (!offRoute) {
            if (finished && !finishSaid) { say += "Финиш маршрута пермита."; finishSaid = true }
            if (!finished) prompt(k, distNext, speedMps)?.let { say += it }
        }
        return Pair(NavState(k, distNext, along, totalM, speedMps, offRoute, finished), say)
    }

    // ---- voice prompts ----
    private val fired = HashMap<Int, Int>()   // maneuver -> closest stage already spoken
    private var finishSaid = false

    /**
     * Stages, largest distance first. Highway (> 50 mph): 2 mi, 1 mi, ~15 s before.
     * City: 0.5 mi, 500 ft, final (~6 s before, at least 200 ft).
     * If several stages are crossed at once, only the closest one is spoken.
     */
    fun prompt(k: Int, d: Double, v: Double): String? {
        val hw = v > HIGHWAY_MPS
        val lead = v * SPEECH_LEAD_S
        val stages: List<Pair<Double, String>> = if (hw) listOf(
            MI * 2 to "Через 2 мили",
            MI to "Через милю",
            max(v * 15, 300.0) to "Сейчас"
        ) else listOf(
            MI / 2 to "Через полмили",
            500 * FT to "Через 500 футов",
            max(v * 6, 200 * FT) to "Сейчас"
        )
        val done = fired[k] ?: -1                 // closest stage already handled
        var hit = -1
        for (i in stages.indices) if (d <= stages[i].first + lead) hit = i
        if (hit <= done) return null
        fired[k] = hit
        // don't say "через 2 мили" when we're already much closer (e.g. route just loaded): wait for the next stage
        if (hit < stages.size - 1 && d < stages[hit].first * 0.7) return null
        return "${stages[hit].second}. ${steps[k].text}"
    }

    // ---- geometry ----
    private fun project(pLat: Double, pLon: Double, i: Int): Pair<Double, Double> {
        val k = cos(Math.toRadians(pLat)) * R
        val ax = Math.toRadians(lon[i]) * k; val ay = Math.toRadians(lat[i]) * R
        val bx = Math.toRadians(lon[i + 1]) * k; val by = Math.toRadians(lat[i + 1]) * R
        val px = Math.toRadians(pLon) * k; val py = Math.toRadians(pLat) * R
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        val t = if (l2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0.0, 1.0)
        return Pair(hypot(px - (ax + t * dx), py - (ay + t * dy)), t)
    }

    companion object {
        const val R = 6371000.0
        const val MI = 1609.344
        const val FT = 0.3048
        const val HIGHWAY_MPS = 22.35     // 50 mph
        const val SPEECH_LEAD_S = 3.0     // a phrase takes ~3 s to say
        const val OFF_ROUTE_M = 250.0

        fun dist(a1: Double, o1: Double, a2: Double, o2: Double): Double {
            val dLat = Math.toRadians(a2 - a1); val dLon = Math.toRadians(o2 - o1)
            val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a1)) * cos(Math.toRadians(a2)) * sin(dLon / 2).pow(2)
            return 2 * R * asin(sqrt(h))
        }

        /** Parses the JSON that the "Пермит на карте" page copies. */
        fun parse(json: String): Pair<String, List<Step>> {
            val o = JSONObject(json.trim())
            val title = listOf(o.optString("state"), o.optString("permit_no")).filter { it.isNotBlank() }.joinToString(" · ")
            val arr = o.getJSONArray("steps")
            val list = ArrayList<Step>()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                if (!s.has("lat") || !s.has("lon")) continue
                val via = ArrayList<Pair<Double, Double>>()
                s.optJSONArray("via")?.let { va ->
                    for (j in 0 until va.length()) { val p = va.getJSONArray(j); via += Pair(p.getDouble(0), p.getDouble(1)) }
                }
                list += Step(s.optString("road"), s.optString("text"), s.getDouble("lat"), s.getDouble("lon"), via)
            }
            return Pair(title, list)
        }

        fun fmtDist(m: Double): String = when {
            m >= MI * 0.2 -> String.format("%.1f mi", m / MI)
            else -> "${(m / FT / 10).roundToInt() * 10} ft"
        }
    }
}
