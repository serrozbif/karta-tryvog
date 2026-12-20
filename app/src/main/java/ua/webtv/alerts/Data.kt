package ua.webtv.alerts

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

const val BASE = "https://neptun.in.ua"
// Honest client identification. (A fake browser UA gets a Cloudflare challenge; we never try to pass it.)
const val CLIENT_UA = "KartaTryvog/1.0 (Android TV; personal use; neptun open API)"

/** One shared connection for the foreground service and the map screen. */
object Hub {
    @Volatile private var d: DataClient? = null
    fun get(ctx: Context): DataClient = d ?: synchronized(this) { d ?: DataClient(ctx.applicationContext).also { d = it } }
}

class Alert(val key: String, val name: String, val oblast: String, val level: String, val since: String)

class Threat(val id: String, val type: String, val title: String, val region: String, val locality: String,
             val lat: Double, val lon: Double, val heading: Float?, val count: Int,
             val advisory: Boolean, val areaOnly: Boolean, val status: String) {
    companion object {
        fun of(o: JSONObject) = Threat(o.optString("id"), o.optString("type"), o.optString("title"),
            o.optString("region"), o.optString("locality"), o.optDouble("lat", Double.NaN), o.optDouble("lon", Double.NaN),
            if (o.isNull("heading") || !o.has("heading")) null else o.optDouble("heading").toFloat(),
            o.optInt("count", 0), o.optBoolean("advisory"), o.optBoolean("areaOnly"), o.optString("status", "active"))
    }
}

enum class Link { LIVE, POLLING, OFFLINE }

/**
 * Neptun open API client: WebSocket stream (preferred) with a gentle REST fallback.
 * REST is never polled faster than every 30 s (limit in the API terms: 5 s).
 */
class DataClient(private val ctx: Context) {
    /** UI and the background service both listen; callbacks run on the main thread. */
    val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private fun onChange() { for (l in listeners) l() }
    fun notifyChanged() = main.post { onChange() }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private var backoff = 5_000L
    private var running = false
    private var lastFrame = 0L

    @Volatile var raions = emptyMap<String, Alert>(); private set
    @Volatile var oblasts = emptyMap<String, Alert>(); private set
    private val threatMap = LinkedHashMap<String, Threat>()
    val threats: List<Threat> get() = synchronized(threatMap) { threatMap.values.toList() }
    var link = Link.OFFLINE; private set
    var updatedAt = 0L; private set
    var haveData = false; private set

    private val reconnect = Runnable { openSocket() }
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            if (link != Link.LIVE) fetchRest()
            main.postDelayed(this, 30_000)
        }
    }
    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            if (link == Link.LIVE && System.currentTimeMillis() - lastFrame > 120_000) { ws?.cancel(); setLink(Link.OFFLINE); scheduleReconnect() }
            main.postDelayed(this, 30_000)
        }
    }

    fun start() {
        if (running) return
        running = true
        fetchRest(); openSocket()
        main.postDelayed(poll, 30_000); main.postDelayed(watchdog, 30_000)
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        ws?.cancel(); ws = null
    }

    /** Called when the network comes back or the user asks for a refresh. */
    fun refreshNow() {
        if (!running) return
        main.removeCallbacks(reconnect)
        backoff = 5_000
        fetchRest()
        if (link != Link.LIVE) { ws?.cancel(); openSocket() }
    }

    private fun setLink(l: Link) { if (link != l) { link = l; onChange() } }

    private fun openSocket() {
        if (!running) return
        ws?.cancel()
        val req = Request.Builder().url("wss://neptun.in.ua/api/v1/stream").header("User-Agent", CLIENT_UA).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            // resync alerts after every (re)connect (fetchRest in onOpen)
            override fun onOpen(w: WebSocket, r: Response) { main.post { backoff = 5_000; lastFrame = System.currentTimeMillis(); setLink(Link.LIVE); fetchRest() } }
            override fun onMessage(w: WebSocket, text: String) { handleFrame(text); main.post { lastFrame = System.currentTimeMillis() } }
            override fun onFailure(w: WebSocket, t: Throwable, r: Response?) { main.post { if (w === ws) { setLink(if (haveData) Link.POLLING else Link.OFFLINE); scheduleReconnect() } } }
            override fun onClosed(w: WebSocket, code: Int, reason: String) { main.post { if (w === ws) { setLink(if (haveData) Link.POLLING else Link.OFFLINE); scheduleReconnect() } } }
        })
    }

    private fun scheduleReconnect() {
        if (!running) return
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, backoff)
        backoff = (backoff * 2).coerceAtMost(60_000)
    }

    private fun handleFrame(text: String) {
        try {
            val env = JSONObject(text)
            val d = env.optJSONObject("data")
            when (env.optString("type")) {
                "snapshot" -> d?.optJSONArray("threats")?.let { a ->
                    synchronized(threatMap) { threatMap.clear(); for (i in 0 until a.length()) Threat.of(a.getJSONObject(i)).let { threatMap[it.id] = it } }
                }
                "upsert" -> d?.let { synchronized(threatMap) { Threat.of(it).let { t -> threatMap[t.id] = t } } }
                "remove" -> d?.let { synchronized(threatMap) { threatMap.remove(it.optString("id")) } }
                "alerts" -> d?.let { parseAlerts(it) }
                else -> return
            }
            main.post { haveData = true; updatedAt = System.currentTimeMillis(); onChange() }
        } catch (_: Exception) { /* ignore malformed frame */ }
    }

    private fun parseAlerts(o: JSONObject) {
        fun map(k: String) = HashMap<String, Alert>().also { m ->
            o.optJSONArray(k)?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { x ->
                m[x.getString("key")] = Alert(x.getString("key"), x.optString("name"), x.optString("oblast"), x.optString("level", "red"), x.optString("since")) } }
        }
        raions = map("raions"); oblasts = map("oblasts")
    }

    private var restBusy = false
    private fun fetchRest() {
        if (restBusy) return
        restBusy = true
        io.execute {
            try {
                parseAlerts(JSONObject(get("/api/v1/alerts")))
                if (link != Link.LIVE) {
                    val a = JSONObject(get("/api/v1/threats")).optJSONArray("threats")
                    synchronized(threatMap) { threatMap.clear(); if (a != null) for (i in 0 until a.length()) Threat.of(a.getJSONObject(i)).let { threatMap[it.id] = it } }
                }
                main.post { haveData = true; updatedAt = System.currentTimeMillis(); if (link == Link.OFFLINE) link = Link.POLLING; onChange() }
            } catch (_: Exception) {
                main.post { if (link != Link.LIVE) { link = Link.OFFLINE; onChange() } }
            } finally { restBusy = false }
        }
    }

    // ---- boundaries: downloaded from the files the API docs point to, cached on disk ----
    fun loadGeo(name: String, field: String, cb: (List<Region>?) -> Unit) {
        io.execute {
            val f = File(ctx.filesDir, "$name.geojson")
            var text: String? = null
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < 24 * 3600_000L) text = runCatching { f.readText() }.getOrNull()
            if (text == null) {
                text = runCatching { get("/$name.geojson").also { f.writeText(it) } }.getOrNull() ?: runCatching { f.readText() }.getOrNull()
            }
            val parsed = text?.let { runCatching { Geo.parse(it, field) }.getOrNull() }
            main.post { cb(parsed) }
        }
    }

    private fun get(path: String): String {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", CLIENT_UA)
        c.setRequestProperty("Accept", "application/json")
        try {
            if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }
}
