package ua.webtv.alerts

import java.text.SimpleDateFormat
import java.util.*

/** The only region the owner cares about: Львівська область (the oblast itself or any of its raions). */
object Lviv {
    const val NAME = "Львівська область"
    private const val KEY = "львівська"

    /** Debug builds only (see AlertsService): "red" | "yellow" | "none" overrides the real data. */
    /** A simulation is never kept: it expires by itself after DEBUG_TTL_MS and then only real data counts. */
    const val DEBUG_TTL_MS = 20_000L
    @Volatile private var dbg: String? = null
    @Volatile private var debugSince = 0L
    val debug: String? get() = dbg?.takeIf { System.currentTimeMillis() - debugSince < DEBUG_TTL_MS }
    fun setDebug(v: String?) { dbg = v; debugSince = System.currentTimeMillis() }

    class State(val level: String, val sinceMs: Long, val types: List<String>)

    fun of(d: DataClient): State? {
        when (val dv = debug) {
            "none" -> return null
            "red", "yellow" -> return State(dv, debugSince, listOf("БпЛА"))
        }
        val o = d.oblasts[KEY]
        val rs = d.raions.values.filter { it.oblast == NAME }
        val all = listOfNotNull(o) + rs
        if (all.isEmpty()) return null
        val level = if (all.any { it.level != "yellow" }) "red" else "yellow"
        val since = all.map { parse(it.since) }.filter { it > 0 }.minOrNull() ?: 0L
        val types = d.threats.filter { it.region == NAME && !it.advisory && it.status == "active" }.map { it.title }.filter { it.isNotBlank() }.distinct()
        return State(level, since, types)
    }

    private fun parse(s: String): Long = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s.take(19))!!.time
    }.getOrDefault(0L)

    fun hhmm(ms: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
    fun title(l: String) = if (l == "yellow") "ПОПЕРЕДЖЕННЯ" else "ТРИВОГА"
    fun levelName(l: String) = if (l == "yellow") "жовтий рівень — попередження" else "червоний рівень — тривога"

    /** Top-left chip on the map; null (nothing drawn) when Lviv is calm. */
    fun chipText(s: State): String =
        "$NAME: " + (if (s.level == "yellow") "попередження" else "тривога") + (if (s.sinceMs > 0) " з ${hhmm(s.sinceMs)}" else "")
}
