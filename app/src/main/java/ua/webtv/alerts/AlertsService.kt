package ua.webtv.alerts

import android.app.*
import android.content.*
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** Sound on/off, stored for the Menu switch. Default: on. */
object AlertPrefs {
    fun sound(c: Context) = c.getSharedPreferences("alerts", 0).getBoolean("sound", true)
    fun setSound(c: Context, v: Boolean) = c.getSharedPreferences("alerts", 0).edit().putBoolean("sound", v).apply()
}

/**
 * Keeps the NEPTUN connection alive in the background (foreground service, minimal silent notification) and
 * shows a full-screen overlay when Львівська область gets an alert, changes level, or the alert ends.
 */
class AlertsService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var data: DataClient
    private lateinit var overlay: AlertOverlay
    private var announced: String? = null          // level we already told the owner about (null = calm)
    private var clearPending = false
    private val listener: () -> Unit = { evaluate() }
    private val clearRun = Runnable {
        clearPending = false
        if (Lviv.of(data) == null && announced != null) { announced = null; overlay.showClear() }
    }
    private val net by lazy { getSystemService(ConnectivityManager::class.java) }
    private val netCb = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(n: Network) { main.post { data.refreshNow() } } }
    private var debugReceiver: BroadcastReceiver? = null
    /** End of a simulation: drop it silently (no siren, no "Відбій") and fall back to real data only. */
    private val endDebug = Runnable {
        Lviv.setDebug(null); main.removeCallbacks(clearRun); clearPending = false
        announced = null; overlay.hide()
        data.notifyChanged()                       // re-evaluates with real data (may legitimately announce a real alert)
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, notification())
        data = Hub.get(this)
        overlay = AlertOverlay(this)
        data.listeners += listener
        data.start()
        runCatching { net.registerDefaultNetworkCallback(netCb) }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) registerDebug()
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int { evaluate(); return START_STICKY }

    override fun onDestroy() {
        data.listeners -= listener
        runCatching { net.unregisterNetworkCallback(netCb) }
        debugReceiver?.let { runCatching { unregisterReceiver(it) } }
        overlay.hide()
        super.onDestroy()
    }

    private fun evaluate() {
        if (!data.haveData && Lviv.debug == null) return          // nothing known yet: stay quiet
        val st = Lviv.of(data)
        if (st != null) {
            main.removeCallbacks(clearRun); clearPending = false
            if (st.level != announced) { announced = st.level; overlay.show(st) }   // new alert or level change: once
            else overlay.update(st)                                                   // same alert: refresh text only
        } else if (announced != null && !clearPending) {
            clearPending = true
            main.postDelayed(clearRun, if (Lviv.debug != null) 0 else 10_000)         // debounce short data glitches
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("bg", "Фонова робота", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "bg") else Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        return b.setSmallIcon(R.drawable.icon).setContentTitle("Карта тривог").setContentText("Стежить за Львівською областю")
            .setContentIntent(pi).setOngoing(true).build()
    }

    /** Debug builds only: adb shell am broadcast -a ua.webtv.alerts.DEBUG_ALERT --es level red|yellow|none|off */
    private fun registerDebug() {
        debugReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val l = i.getStringExtra("level")
                main.removeCallbacks(endDebug)
                if (l == null || l == "off") { endDebug.run(); return }
                Lviv.setDebug(l)
                main.postDelayed(endDebug, Lviv.DEBUG_TTL_MS)
                data.notifyChanged()
            }
        }
        val f = IntentFilter("ua.webtv.alerts.DEBUG_ALERT")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(debugReceiver, f, Context.RECEIVER_EXPORTED) else registerReceiver(debugReceiver, f)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        runCatching { c.startForegroundService(Intent(c, AlertsService::class.java)) }
    }
}

/** Full-screen message on top of every app (TYPE_APPLICATION_OVERLAY). OK or Back dismisses it. */
class AlertOverlay(private val ctx: Context) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var title: TextView? = null; private var sub: TextView? = null; private var time: TextView? = null
    private val autoHide = Runnable { hide() }
    private var restore: Runnable? = null

    private fun tv(size: Float, bold: Boolean = false) = TextView(ctx).apply {
        setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, size); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD; setPadding(48, 12, 48, 12)
    }

    private fun ensure(): Boolean {
        if (root != null) return true
        if (!Settings.canDrawOverlays(ctx)) return false
        val lp = WindowManager.LayoutParams(-1, -1,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT)
        val v = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            isFocusable = true; isFocusableInTouchMode = true
            val t = tv(52f, true); val s = tv(28f); val m = tv(24f); val h = tv(18f).apply { alpha = 0.8f; text = "OK або Назад — закрити" }
            title = t; sub = s; time = m
            addView(t); addView(s); addView(m); addView(h)
            setOnKeyListener { _, code, e ->
                if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (e.action == KeyEvent.ACTION_UP) hide(); true
                } else false
            }
        }
        return runCatching { wm.addView(v, lp); root = v; v.requestFocus(); true }.getOrDefault(false)
    }

    private fun bind(st: Lviv.State) {
        val red = st.level != "yellow"
        root?.setBackgroundColor(Color.parseColor(if (red) "#FAA81E26" else "#FAB07A08"))
        title?.text = "${Lviv.title(st.level)} — ${Lviv.NAME}"
        sub?.text = "Рівень: " + Lviv.levelName(st.level) + (if (st.types.isNotEmpty()) " • " + st.types.joinToString(", ") else "")
        time?.text = (if (st.sinceMs > 0) "З ${Lviv.hhmm(st.sinceMs)} • " else "") + "оновлено ${Lviv.hhmm(System.currentTimeMillis())}"
    }

    fun show(st: Lviv.State) {
        main.removeCallbacks(autoHide)
        if (ensure()) bind(st)
        if (AlertPrefs.sound(ctx)) siren()
    }

    fun update(st: Lviv.State) { if (root != null) bind(st) }

    fun showClear() {
        main.removeCallbacks(autoHide)
        if (ensure()) {
            root?.setBackgroundColor(Color.parseColor("#FA1E6B43"))
            title?.text = "Відбій — ${Lviv.NAME}"
            sub?.text = "Тривогу у Львівській області скасовано"
            time?.text = Lviv.hhmm(System.currentTimeMillis())
            main.postDelayed(autoHide, 12_000)
        }
        if (AlertPrefs.sound(ctx)) clearTone()
    }

    fun hide() {
        main.removeCallbacks(autoHide); stopSiren()
        root?.let { runCatching { wm.removeView(it) } }; root = null
    }

    private var player: MediaPlayer? = null

    /** Alarm stream at moderate level; a lower alarm volume is raised only while the sound plays, then put back. */
    private fun raiseAlarm() {
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java)
            val old = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val want = (am.getStreamMaxVolume(AudioManager.STREAM_ALARM) * 0.6f).toInt().coerceAtLeast(1)
            restoreAlarm()
            if (old < want) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0)
                restore = Runnable { runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, old, 0) }; restore = null }
            }
        }
    }
    private fun restoreAlarm() { restore?.let { main.removeCallbacks(it); it.run() } }

    private fun stopSiren() {
        player?.let { runCatching { it.stop() }; it.release() }; player = null
        restoreAlarm()
    }

    /** New alert / level change: real air-raid siren (res/raw/siren.mp3, ~14 s) on the alarm stream. */
    private fun siren() {
        stopSiren(); raiseAlarm()
        runCatching {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            val mp = MediaPlayer.create(ctx, R.raw.siren, attrs, 0) ?: return
            mp.setOnCompletionListener { stopSiren() }
            mp.start(); player = mp
        }.onFailure { restoreAlarm() }
    }

    /** Відбій: short calm double beep, different from the siren. */
    private fun clearTone() {
        stopSiren(); raiseAlarm()
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 60)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 600)
            main.postDelayed({ tg.release(); restoreAlarm() }, 1000)
        }.onFailure { restoreAlarm() }
    }
}
