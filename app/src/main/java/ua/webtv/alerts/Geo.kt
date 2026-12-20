package ua.webtv.alerts

import android.graphics.Path
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.tan

/** Mercator in "degrees of longitude" units, centred on Ukraine: floats stay precise at any zoom. */
object Proj {
    private const val LON0 = 31.5
    private fun merc(lat: Double) = Math.toDegrees(ln(tan(PI / 4 + Math.toRadians(lat) / 2)))
    private val y0 = merc(48.4)
    fun x(lon: Double) = (lon - LON0).toFloat()
    fun y(lat: Double) = (-(merc(lat) - y0)).toFloat()
    fun lon(x: Float) = x + LON0
}

class Poly(val ring: FloatArray) {            // x0,y0,x1,y1,… (outer ring)
    val path = Path()
    val lo = Path()          // simplified outline for the overview (cheaper to rasterise)
    var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    var area = 0f; var cx = 0f; var cy = 0f
    init {
        var a = 0.0; var gx = 0.0; var gy = 0.0
        val n = ring.size / 2
        for (i in 0 until n) {
            val x = ring[2 * i]; val y = ring[2 * i + 1]
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
            val j = (i + 1) % n
            val cr = ring[2 * i].toDouble() * ring[2 * j + 1] - ring[2 * j].toDouble() * ring[2 * i + 1]
            a += cr; gx += (ring[2 * i] + ring[2 * j]) * cr; gy += (ring[2 * i + 1] + ring[2 * j + 1]) * cr
        }
        path.close()
        simplify(ring, 0.012f)
        area = Math.abs(a / 2).toFloat()
        if (a != 0.0) { cx = (gx / (3 * a)).toFloat(); cy = (gy / (3 * a)).toFloat() } else { cx = (minX + maxX) / 2; cy = (minY + maxY) / 2 }
    }
    private fun simplify(r: FloatArray, tol: Float) {
        val n = r.size / 2
        if (n < 12) { lo.set(path); return }
        val keep = BooleanArray(n); keep[0] = true; keep[n - 1] = true
        // rings are closed (first == last): split at the point farthest from the start first
        var far = 1; var fd = -1f
        for (i in 1 until n) { val d = (r[2 * i] - r[0]).let { it * it } + (r[2 * i + 1] - r[1]).let { it * it }; if (d > fd) { fd = d; far = i } }
        keep[far] = true
        val stack = ArrayDeque<IntArray>(); stack.add(intArrayOf(0, far)); stack.add(intArrayOf(far, n - 1))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            var md = 0f; var mi = -1
            val ax = r[2 * a]; val ay = r[2 * a + 1]; val dx = r[2 * b] - ax; val dy = r[2 * b + 1] - ay
            val len = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat().coerceAtLeast(1e-9f)
            for (i in a + 1 until b) {
                val d = Math.abs((r[2 * i] - ax) * dy - (r[2 * i + 1] - ay) * dx) / len
                if (d > md) { md = d; mi = i }
            }
            if (mi >= 0 && md > tol) { keep[mi] = true; stack.add(intArrayOf(a, mi)); stack.add(intArrayOf(mi, b)) }
        }
        var first = true
        for (i in 0 until n) if (keep[i]) { if (first) { lo.moveTo(r[2 * i], r[2 * i + 1]); first = false } else lo.lineTo(r[2 * i], r[2 * i + 1]) }
        lo.close()
    }

    fun contains(px: Float, py: Float): Boolean {
        if (px < minX || px > maxX || py < minY || py > maxY) return false
        var inside = false
        val n = ring.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = ring[2 * i]; val yi = ring[2 * i + 1]; val xj = ring[2 * j]; val yj = ring[2 * j + 1]
            if ((yi > py) != (yj > py) && px < (xj - xi) * (py - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }
}

class Region(val key: String, val name: String, val polys: List<Poly>) {
    val big = polys.maxByOrNull { it.area }!!
    val labelX get() = big.cx
    val labelY get() = big.cy
    val area get() = big.area
}

object Geo {
    fun parse(json: String, nameField: String): List<Region> {
        val out = ArrayList<Region>()
        val feats = JSONObject(json).getJSONArray("features")
        for (i in 0 until feats.length()) {
            val f = feats.getJSONObject(i)
            val props = f.getJSONObject("properties")
            val g = f.getJSONObject("geometry")
            val rings = ArrayList<FloatArray>()
            val c = g.getJSONArray("coordinates")
            if (g.getString("type") == "Polygon") rings += ring(c.getJSONArray(0))
            else for (k in 0 until c.length()) rings += ring(c.getJSONArray(k).getJSONArray(0))
            if (rings.isNotEmpty()) out += Region(props.getString("key"), props.optString(nameField, props.getString("key")), rings.map { Poly(it) })
        }
        return out
    }

    private fun ring(a: JSONArray): FloatArray {
        val n = a.length()
        val r = FloatArray(n * 2)
        for (i in 0 until n) { val p = a.getJSONArray(i); r[2 * i] = Proj.x(p.getDouble(0)); r[2 * i + 1] = Proj.y(p.getDouble(1)) }
        return r
    }
}
