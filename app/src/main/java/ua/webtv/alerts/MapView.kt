package ua.webtv.alerts

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/** Flat vector map drawn on a Canvas: oblasts, raions, alerts, threats, legend. */
class MapView(ctx: Context, private val data: DataClient) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    var oblasts: List<Region> = emptyList(); var raions: List<Region> = emptyList()
    var geoMessage: String? = "Завантаження меж областей і районів…"
    var onMenu: () -> Unit = {}

    // camera: world point (cx,cy) under screen centre, scale = px per world unit
    private var cx = 0f; private var cy = 0f; private var scale = 60f
    private var tcx = 0f; private var tcy = 0f; private var tLog = ln(60f)
    private var ovScale = 60f; private var ovCx = 0f; private var ovCy = 0f
    private val maxOct = 4.6f
    private var lastT = 0L
    private val held = HashSet<Int>()
    private val seen = HashMap<Int, Long>()          // last event time per held key (guards against a lost key-up)
    private var holdStart = 0L
    private var okDown = false; private var okLong = false
    private var zoomedIn = false
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val hintUntil = SystemClock.elapsedRealtime() + 12_000

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL, w: Float = 0f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; this.style = style; strokeWidth = w; strokeJoin = Paint.Join.ROUND
    }
    private val bg = Color.parseColor("#0A0C11")
    private val fillLand = paint(Color.parseColor("#141923"))
    private val fillRed = paint(Color.argb(150, 229, 72, 77)); private val fillYellow = paint(Color.argb(140, 245, 165, 36))
    private val lineObl = paint(Color.parseColor("#5C6A80"), Paint.Style.STROKE)
    private val lineRai = paint(Color.parseColor("#2C3544"), Paint.Style.STROKE)
    private val text = paint(Color.WHITE).apply { typeface = Typeface.DEFAULT_BOLD }
    private val halo = paint(Color.parseColor("#0A0C11"), Paint.Style.STROKE).apply { typeface = Typeface.DEFAULT_BOLD }
    private val panel = paint(Color.argb(120, 10, 12, 17))
    private val white = paint(Color.WHITE, Paint.Style.STROKE, 2.2f * dp)
    private val shadow = paint(Color.BLACK, Paint.Style.STROKE, 5f * dp)
    private val m = Matrix(); private val tmp = Path()

    fun setGeo(o: List<Region>, r: List<Region>) {
        oblasts = o; raions = r; sortedObl = o.sortedByDescending { it.area }; sortedRai = r.sortedByDescending { it.area }; geoMessage = if (o.isEmpty()) geoMessage else null
        if (o.isNotEmpty()) { fitOverview(); cx = ovCx; cy = ovCy; scale = ovScale; tcx = cx; tcy = cy; tLog = ln(scale) }
        invalidate()
    }

    private fun fitOverview() {
        var x0 = Float.MAX_VALUE; var y0 = x0; var x1 = -x0; var y1 = x1
        for (r in oblasts) for (p in r.polys) { x0 = min(x0, p.minX); y0 = min(y0, p.minY); x1 = max(x1, p.maxX); y1 = max(y1, p.maxY) }
        val availH = height - 70 * dp
        ovScale = min(width / (x1 - x0 + 0.6f), availH / (y1 - y0 + 0.4f)).coerceAtLeast(10f)
        ovCx = (x0 + x1) / 2; ovCy = (y0 + y1) / 2 + 0.0f
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (oblasts.isNotEmpty()) { val z = scale / ovScale; fitOverview(); scale = ovScale * z; tLog = ln(scale) }
    }

    private fun zoomLevel() = scale / ovScale

    // ---- input ----
    fun handleKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) {
                    if (held.isEmpty()) holdStart = SystemClock.uptimeMillis()
                    held += k; seen[k] = SystemClock.uptimeMillis()
                    if (e.repeatCount == 0) {                         // a single click still moves the map a bit
                        val n = 70 * dp / scale
                        when (k) { KeyEvent.KEYCODE_DPAD_LEFT -> tcx -= n; KeyEvent.KEYCODE_DPAD_RIGHT -> tcx += n
                            KeyEvent.KEYCODE_DPAD_UP -> tcy -= n; else -> tcy += n }
                    }
                } else held -= k
                kick(); return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_ZOOM_IN, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_EQUALS,
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_ZOOM_OUT, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                if (down) { if (e.repeatCount == 0) zoomBy(if (isZoomIn(k)) 0.8f else -0.8f); held += k; seen[k] = SystemClock.uptimeMillis() } else held -= k
                kick(); return true
            }
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> {
                if (down && e.repeatCount == 0) reset(); return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down) {
                    if (e.repeatCount == 0) { okDown = true; okLong = false }
                    else if (okDown && !okLong) { okLong = true; onMenu() }       // long OK = menu
                } else { if (okDown && !okLong) toggleZoom(); okDown = false }     // short OK = zoom toggle
                return true
            }
            KeyEvent.KEYCODE_MENU -> { if (!down) onMenu(); return true }
        }
        return false
    }

    private fun isZoomIn(k: Int) = k in intArrayOf(KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_ZOOM_IN, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_EQUALS)

    fun releaseKeys() { held.clear() }
    fun zoomBy(oct: Float) { tLog = (tLog + oct * ln(2f)).coerceIn(ln(ovScale * 0.85f), ln(ovScale) + maxOct * ln(2f)); kick() }
    fun reset() { tcx = ovCx; tcy = ovCy; tLog = ln(ovScale); zoomedIn = false; kick() }
    fun isZoomed() = zoomLevel() > 1.25f
    private fun toggleZoom() {
        if (zoomLevel() < 2.2f) { tLog = ln(ovScale * 5f); zoomedIn = true } else reset()
        kick()
    }

    // ---- animation ----
    private fun kick() { if (lastT == 0L) { lastT = SystemClock.uptimeMillis(); postOnAnimation(frame) } }
    private val frame = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis(); val dt = min((now - lastT) / 1000f, 0.05f); lastT = now
            // continuous pan while D-pad is held: accelerates from 220 to 900 dp/s
            held.removeAll { now - (seen[it] ?: 0L) > 700 }
            var dx = 0f; var dy = 0f
            for (k in held) when (k) {
                KeyEvent.KEYCODE_DPAD_LEFT -> dx -= 1f; KeyEvent.KEYCODE_DPAD_RIGHT -> dx += 1f
                KeyEvent.KEYCODE_DPAD_UP -> dy -= 1f; KeyEvent.KEYCODE_DPAD_DOWN -> dy += 1f
                else -> if (isZoomIn(k)) tLog += 1.1f * ln(2f) * dt else tLog -= 1.1f * ln(2f) * dt
            }
            tLog = tLog.coerceIn(ln(ovScale * 0.85f), ln(ovScale) + maxOct * ln(2f))
            if (dx != 0f || dy != 0f) {
                val heldFor = (now - holdStart) / 1000f
                val speed = (220f + min(heldFor, 1.2f) / 1.2f * 680f) * dp
                tcx += dx * speed / scale * dt; tcy += dy * speed / scale * dt
            }
            clampTarget()
            val k = 1f - exp(-9f * dt)                      // exponential ease: smooth start and stop
            cx += (tcx - cx) * k; cy += (tcy - cy) * k
            scale = exp(ln(scale) + (tLog - ln(scale)) * k)
            invalidate()
            val moving = held.isNotEmpty() || abs(tcx - cx) * scale > 0.3f || abs(tcy - cy) * scale > 0.3f || abs(tLog - ln(scale)) > 0.002f
            if (moving) postOnAnimation(this) else { lastT = 0L; cx = tcx; cy = tcy; scale = exp(tLog); requestRender(); invalidate() }
        }
    }

    private fun clampTarget() {
        tcx = tcx.coerceIn(ovCx - 8f, ovCx + 8f); tcy = tcy.coerceIn(ovCy - 6f, ovCy + 6f)
    }

    // ---- drawing ----
    // The heavy vector layer (fills, alert colours, outlines) is rasterised on a worker thread into an
    // oversized bitmap; while the camera moves we only transform that bitmap, so panning/zooming stays smooth.
    private var layer: Bitmap? = null
    private var spare: Bitmap? = null
    private var lcx = 0f; private var lcy = 0f; private var lscale = 1f
    private var rendering = false; private var again = false
    private val layerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bmpM = Matrix()
    private var sortedObl: List<Region> = emptyList(); private var sortedRai: List<Region> = emptyList()

    private var sig = ""
    private fun alertSig() = (data.raions.values + data.oblasts.values).joinToString(",") { it.key + it.level } + Lviv.of(data)?.let { it.level + it.sinceMs }
    fun alertsChanged() {
        val n = alertSig()
        if (n != sig) { sig = n; requestRender() }      // re-rasterise only when the alert colouring really changed
        invalidate()
    }

    private fun requestRender() {
        if (oblasts.isEmpty() || width == 0) return
        if (rendering) { again = true; return }
        rendering = true; again = false
        val w = (width * 1.7f).toInt(); val h = (height * 1.7f).toInt()
        val bmp = spare?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val ccx = cx; val ccy = cy; val csc = scale
        val ra = data.raions; val oa = data.oblasts
        Thread { renderLayer(bmp, ccx, ccy, csc, ra, oa); post {
            spare = layer; layer = bmp; lcx = ccx; lcy = ccy; lscale = csc; rendering = false; invalidate()
            if (again) requestRender()
        } }.start()
    }

    private fun renderLayer(bmp: Bitmap, ccx: Float, ccy: Float, csc: Float, ra: Map<String, Alert>, oa: Map<String, Alert>) {
        val c = Canvas(bmp); c.drawColor(bg)
        val z = csc / ovScale
        c.translate(bmp.width / 2f, bmp.height / 2f); c.scale(csc, csc); c.translate(-ccx, -ccy)
        val l = ccx - bmp.width / 2f / csc; val r = ccx + bmp.width / 2f / csc; val t = ccy - bmp.height / 2f / csc; val b = ccy + bmp.height / 2f / csc
        fun vis(p: Poly) = p.maxX >= l && p.minX <= r && p.maxY >= t && p.minY <= b
        val lod = z < 2.5f
        fun path(p: Poly) = if (lod) p.lo else p.path
        for (reg in oblasts) for (p in reg.polys) if (vis(p)) c.drawPath(path(p), fillLand)
        for (reg in raions) ra[reg.key]?.let { a -> val pt = if (a.level == "yellow") fillYellow else fillRed; for (p in reg.polys) if (vis(p)) c.drawPath(path(p), pt) }
        for (reg in oblasts) oa[reg.key]?.let { a -> val pt = if (a.level == "yellow") fillYellow else fillRed; for (p in reg.polys) if (vis(p)) c.drawPath(path(p), pt) }
        val lr = Paint(lineRai); lr.strokeWidth = 1.1f * dp / csc; lr.alpha = (((z - 1.2f) / 1.0f).coerceIn(0f, 1f) * 255).toInt()
        if (lr.alpha > 0) for (reg in raions) for (p in reg.polys) if (vis(p)) c.drawPath(path(p), lr)
        val lo = Paint(lineObl); lo.strokeWidth = (if (z > 2f) 2.2f else 1.6f) * dp / csc
        for (reg in oblasts) for (p in reg.polys) if (vis(p)) c.drawPath(path(p), lo)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(bg)
        if (oblasts.isEmpty()) { drawCentered(c, geoMessage ?: "", height / 2f, 22f); drawChrome(c); return }
        val z = zoomLevel()
        val lay = layer
        if (lay == null) { drawCentered(c, "Малюю карту…", height / 2f, 22f); requestRender() }
        else {
            val k = scale / lscale
            bmpM.reset(); bmpM.postTranslate(-lay.width / 2f, -lay.height / 2f); bmpM.postScale(k, k)
            bmpM.postTranslate((lcx - cx) * scale + width / 2f, (lcy - cy) * scale + height / 2f)
            c.drawBitmap(lay, bmpM, layerPaint)
            val shiftX = abs(lcx - cx) * scale; val shiftY = abs(lcy - cy) * scale
            val outside = shiftX + width / 2f > lay.width / 2f * k * 0.98f || shiftY + height / 2f > lay.height / 2f * k * 0.98f
            if (k < 0.7f || k > 1.45f || outside) requestRender()
        }
        drawLabels(c, z)
        drawThreats(c, z)
        drawChrome(c)
    }

    private fun sx(x: Float) = (x - cx) * scale + width / 2f
    private fun sy(y: Float) = (y - cy) * scale + height / 2f

    private val used = ArrayList<RectF>()
    private fun label(c: Canvas, s: String, x: Float, y: Float, size: Float, alpha: Int = 235) {
        text.textSize = size * sp; halo.textSize = size * sp; halo.strokeWidth = 3.5f * dp
        val w = text.measureText(s); val h = size * sp
        val rc = RectF(x - w / 2 - 4 * dp, y - h, x + w / 2 + 4 * dp, y + h * 0.3f)
        if (rc.right < 0 || rc.left > width || rc.bottom < 0 || rc.top > height) return
        for (u in used) if (RectF.intersects(u, rc)) return
        used += rc
        text.alpha = alpha; halo.alpha = alpha
        c.drawText(s, x - w / 2, y, halo); c.drawText(s, x - w / 2, y, text)
    }

    private fun drawLabels(c: Canvas, z: Float) {
        used.clear()
        text.textAlign = Paint.Align.LEFT; halo.textAlign = Paint.Align.LEFT
        // region names appear with zoom: oblasts from ~1.5x, raions from ~3.2x
        if (z >= 1.5f) for (reg in sortedObl) label(c, short(reg.name), sx(reg.labelX), sy(reg.labelY), if (z > 3f) 20f else 17f, if (z > 3.2f) 150 else 235)
        if (z >= 3.2f) for (reg in sortedRai) label(c, reg.name.removeSuffix(" район"), sx(reg.labelX), sy(reg.labelY), 18f)
    }

    private fun short(n: String) = n.removeSuffix(" область").let { if (it == n) n else "$it обл." }

    private fun typeColor(t: Threat): Int = when (t.type) {
        "missile", "cruise" -> Color.parseColor("#FF3B30")
        "ballistic" -> Color.parseColor("#E5389B")
        "kab" -> Color.parseColor("#C8552B")
        "recon" -> Color.parseColor("#4DA3FF")
        "mig31k", "aviation", "avia", "tu95", "tu22" -> Color.parseColor("#B07CFF")
        else -> Color.parseColor("#FF9F1C")      // uav, fpv, unknown
    }

    private fun drawThreats(c: Canvas, z: Float) {
        val list = data.threats.filter { !it.areaOnly && it.status != "resolved" && !it.lat.isNaN() && !it.lon.isNaN() }
        for (t in list) {
            val x = sx(Proj.x(t.lon)); val y = sy(Proj.y(t.lat))
            if (x < -40 || x > width + 40 || y < -40 || y > height + 40) continue
            val rad = (if (z < 1.5f) 8f else 10f) * dp
            val col = if (t.advisory) Color.parseColor("#8B95A5") else typeColor(t)
            t.heading?.let { h ->
                val a = Math.toRadians(h.toDouble()); val ux = sin(a).toFloat(); val uy = -cos(a).toFloat()
                tmp.reset(); tmp.moveTo(x + ux * rad * 2.1f, y + uy * rad * 2.1f)
                tmp.lineTo(x + ux * rad * 1.0f - uy * rad * 0.8f, y + uy * rad * 1.0f + ux * rad * 0.8f)
                tmp.lineTo(x + ux * rad * 1.0f + uy * rad * 0.8f, y + uy * rad * 1.0f - ux * rad * 0.8f); tmp.close()
                c.drawPath(tmp, paint(col))
            }
            c.drawCircle(x, y, rad + 2 * dp, paint(Color.parseColor("#0A0C11")))
            c.drawCircle(x, y, rad, paint(col))
            if (t.count > 1) { text.textSize = 12f * sp; text.textAlign = Paint.Align.CENTER; text.color = Color.BLACK
                c.drawText(t.count.toString(), x, y + 4.2f * sp, text); text.color = Color.WHITE }
            if (z >= 2.4f) { text.textAlign = Paint.Align.LEFT; halo.textAlign = Paint.Align.LEFT
                label(c, t.locality.ifBlank { t.title }, x, y - rad - 10 * dp, 16f) }
        }
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawCentered(c: Canvas, s: String, y: Float, size: Float) {
        text.textSize = size * sp; text.textAlign = Paint.Align.CENTER; text.color = Color.WHITE
        c.drawText(s, width / 2f, y, text); text.textAlign = Paint.Align.LEFT
    }

    private fun chip(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE, alignRight: Boolean = false): Float {
        text.textSize = size * sp; text.textAlign = Paint.Align.LEFT; text.alpha = 255
        val w = text.measureText(s); val pad = 5 * dp; val h = size * sp
        val x0 = if (alignRight) x - w - 2 * pad else x
        c.drawRoundRect(RectF(x0, y, x0 + w + 2 * pad, y + h + pad * 1.3f), 5 * dp, 5 * dp, panel)
        text.color = color; c.drawText(s, x0 + pad, y + h + pad * 0.5f, text); text.color = Color.WHITE
        return w + 2 * pad
    }

    private fun drawChrome(c: Canvas) {
        val ra = data.raions; val oa = data.oblasts
        // Lviv status (top left): shown only while Lviv has an alert
        Lviv.of(data)?.let { chip(c, Lviv.chipText(it), 10 * dp, 8 * dp, 13f, Color.parseColor(if (it.level == "yellow") "#FFC24D" else "#FF7A7F")) }
        // status + counters (top right)
        val (dot, label) = when (data.link) {
            Link.LIVE -> Color.parseColor("#3DDC84") to "НАЖИВО"
            Link.POLLING -> Color.parseColor("#F5A524") to "РЕЗЕРВНЕ ОПИТУВАННЯ"
            Link.OFFLINE -> Color.parseColor("#E5484D") to if (data.haveData) "НЕМАЄ ЗВ'ЯЗКУ — дані застаріли" else "НЕМАЄ ЗВ'ЯЗКУ"
        }
        val upd = if (data.updatedAt > 0) "  " + timeFmt.format(Date(data.updatedAt)) else ""
        val cnt = if (data.haveData) "Тривог: ${ra.size + oa.size}  •  Загроз: ${data.threats.count { !it.areaOnly }}   " else ""
        chip(c, "$cnt● $label$upd", width - 10 * dp, 8 * dp, 12f, Color.WHITE, true)
        // legend (bottom-left)
        legend(c)
        // zoom controls (right side)
        zoomHud(c)
        // hints
        if (SystemClock.elapsedRealtime() < hintUntil) {
            drawHint(c, "Стрілки — зсув • CH▲▼ / VOL▲▼ — масштаб • OK — збільшити/віддалити • довге OK або Menu — меню • Back — вся Україна")
            postInvalidateDelayed(1000)
        }
    }

    private fun drawHint(c: Canvas, s: String) {
        text.textSize = 12f * sp; val w = text.measureText(s) + 10 * dp
        chip(c, s, (width - w) / 2f, 40 * dp, 12f, Color.parseColor("#C9D3E0"))
    }

    private fun legend(c: Canvas) {
        val items = listOf(Color.argb(255, 229, 72, 77) to "Тривога", Color.argb(255, 245, 165, 36) to "Попередження",
            Color.parseColor("#FF9F1C") to "БпЛА / FPV", Color.parseColor("#FF3B30") to "Ракета", Color.parseColor("#E5389B") to "Балістика",
            Color.parseColor("#C8552B") to "КАБ", Color.parseColor("#4DA3FF") to "Розвідка")
        val sz = 11f; text.textSize = sz * sp
        val rowH = sz * sp + 3 * dp; val w = 112 * dp; val h = items.size * rowH + 6 * dp
        val x0 = 10 * dp; val y0 = height - 6 * dp - h
        c.drawRoundRect(RectF(x0, y0, x0 + w, y0 + h), 5 * dp, 5 * dp, panel)
        items.forEachIndexed { i, (col, s) ->
            val y = y0 + 3 * dp + i * rowH
            val pt = paint(col)
            if (i < 2) c.drawRect(x0 + 6 * dp, y + 2 * dp, x0 + 16 * dp, y + rowH - 2 * dp, pt) else c.drawCircle(x0 + 11 * dp, y + rowH / 2, 4 * dp, pt)
            text.color = Color.parseColor("#E3E8F0"); c.drawText(s, x0 + 22 * dp, y + sz * sp * 0.92f, text)
        }
    }

    private fun zoomHud(c: Canvas) {
        val bw = 46 * dp; val x0 = width - bw - 14 * dp; val yc = height / 2f
        for ((i, s) in listOf("+", "−").withIndex()) {
            val y = yc - bw - 4 * dp + i * (bw + 8 * dp)
            c.drawRoundRect(RectF(x0, y, x0 + bw, y + bw), 10 * dp, 10 * dp, panel)
            text.textSize = 32f * sp; text.textAlign = Paint.Align.CENTER; text.color = Color.WHITE
            c.drawText(s, x0 + bw / 2, y + bw * 0.72f, text); text.textAlign = Paint.Align.LEFT
        }
        text.textSize = 14f * sp; text.textAlign = Paint.Align.CENTER; text.color = Color.parseColor("#C9D3E0")
        c.drawText("×" + String.format(Locale.US, "%.1f", zoomLevel()), x0 + bw / 2, yc + bw + 32 * dp, text); text.textAlign = Paint.Align.LEFT; text.color = Color.WHITE
    }
}
