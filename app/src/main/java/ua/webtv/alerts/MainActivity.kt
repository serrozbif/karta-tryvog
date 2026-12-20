package ua.webtv.alerts

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Color
import android.content.Intent
import android.provider.Settings
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

private const val EMBED_URL = "https://neptun.in.ua/embed/map?lang=uk"
private const val SITE_URL = "https://neptun.in.ua/"

private fun isNeptun(url: String): Boolean {
    val u = Uri.parse(url)
    return u.scheme == "https" && (u.host == "neptun.in.ua" || u.host?.endsWith(".neptun.in.ua") == true)
}

class MainActivity : ComponentActivity() {
    companion object {
        /** Set only while this screen is resumed; read by KeyService (same process). */
        @Volatile var foreground: MainActivity? = null
        @Volatile var volumeZoom = true
    }
    private lateinit var root: FrameLayout
    private lateinit var map: MapView
    private lateinit var data: DataClient
    private val alertsListener: () -> Unit = { if (::map.isInitialized) map.alertsChanged() }
    private var web: WebView? = null
    private var oblasts: List<Region>? = null
    private var raions: List<Region>? = null
    private var lastBack = 0L
    private var menu: AlertDialog? = null
    private val dp by lazy { resources.displayMetrics.density }
    private val net by lazy { getSystemService(ConnectivityManager::class.java) }
    private val netCb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { runOnUiThread { data.refreshNow(); if (oblasts == null || raions == null) loadGeo() } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0A0C11")) }
        setContentView(root)
        hideBars()

        data = Hub.get(this)
        data.listeners += alertsListener
        androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, AlertsService::class.java))
        map = MapView(this, data).apply { onMenu = { showMenu() } }
        root.addView(map, FrameLayout.LayoutParams(-1, -1).apply { bottomMargin = (18 * dp).toInt() })
        // Attribution required by the NEPTUN API terms + safety disclaimer.
        root.addView(TextView(this).apply {
            text = "Дані: Карта повітряних тривог — NEPTUN (neptun.in.ua)  •  Не замінює офіційні сигнали повітряної тривоги"
            setTextColor(Color.parseColor("#AEB8C6")); textSize = 11f; gravity = Gravity.CENTER; maxLines = 1
            setBackgroundColor(Color.parseColor("#0A0C11"))
        }, FrameLayout.LayoutParams(-1, (18 * dp).toInt(), Gravity.BOTTOM))

        onBackPressedDispatcher.addCallback(this) {
            when {
                web != null -> closeFallback()
                map.isZoomed() -> map.reset()                     // Back = whole Ukraine first
                else -> {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBack < 2500) finish() else {
                        lastBack = now
                        Toast.makeText(this@MainActivity, "Натисніть «Назад» ще раз, щоб вийти", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        loadGeo()
        data.start()
    }

    private var geoLoading = false
    private fun loadGeo() {
        if (geoLoading) return
        geoLoading = true
        data.loadGeo("oblasts", "region") { o -> oblasts = o; maybeSetGeo() }
        data.loadGeo("raions", "rayon") { r -> raions = r; geoLoading = false; maybeSetGeo() }
    }

    private fun maybeSetGeo() {
        val o = oblasts; val r = raions
        if (o == null || r == null) {
            if (o == null && r == null) map.geoMessage = "Не вдалося завантажити межі. Повтор при появі мережі.\nМожна відкрити резервну веб-карту: Menu."
            return
        }
        map.setGeo(o, r)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (web == null && e.keyCode != KeyEvent.KEYCODE_BACK && ::map.isInitialized && map.handleKey(e)) return true
        return super.dispatchKeyEvent(e)
    }

    // ---- menu ----
    private fun showMenu() {
        if (menu?.isShowing == true) return
        val items = arrayOf("Вся Україна", "Наблизити", "Віддалити", "Оновити дані зараз", "Керування (підказка)",
            "Резервна веб-карта NEPTUN", "Кнопки VOL = масштаб (налаштування)",
            "Звук тривоги: " + (if (AlertPrefs.sound(this)) "увімкнено (вимкнути)" else "вимкнено (увімкнути)"), "Фонова робота й оверлей: дозволи", "Про застосунок і ліцензії", "Вийти")
        menu = AlertDialog.Builder(this).setTitle("Карта тривог")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> map.reset(); 1 -> map.zoomBy(1f); 2 -> map.zoomBy(-1f)
                    3 -> { data.refreshNow(); if (oblasts == null) loadGeo() }
                    4 -> info("Керування", CHEAT)
                    5 -> openFallback()
                    6 -> setupVolume()
                    7 -> { AlertPrefs.setSound(this, !AlertPrefs.sound(this)); Toast.makeText(this, if (AlertPrefs.sound(this)) "Звук тривоги увімкнено" else "Звук тривоги вимкнено", Toast.LENGTH_SHORT).show() }
                    8 -> askPermissions()
                    9 -> info("Про застосунок і ліцензії", CREDITS)
                    else -> finish()
                }
            }.show()
    }

    private fun info(title: String, msg: String) { menu = AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("Закрити", null).show() }

    // ---- fallback: official NEPTUN embed in a WebView ----
    @SuppressLint("SetJavaScriptEnabled")
    private fun openFallback() {
        if (web != null) return
        val w = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0C11"))
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.allowFileAccess = false; settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.isForMainFrame && !isNeptun(r.url.toString())
            }
            loadUrl(EMBED_URL)
        }
        web = w
        root.addView(w, FrameLayout.LayoutParams(-1, -1).apply { bottomMargin = (18 * dp).toInt() })
        w.requestFocus()
        Toast.makeText(this, "Резервна веб-карта. «Назад» — до власної карти", Toast.LENGTH_LONG).show()
    }

    private fun closeFallback() { web?.let { root.removeView(it); it.destroy() }; web = null }

    private fun hideBars() {
        WindowCompat.getInsetsController(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }
    override fun onStart() { super.onStart(); runCatching { net.registerDefaultNetworkCallback(netCb) }; data.start() }
    /** VOL keys go to the map only while the map itself is on screen (not over the menu or the web fallback). */
    fun mapForVolume(): MapView? = if (web == null && menu?.isShowing != true && ::map.isInitialized) map else null

    private fun volEnabledInSystem(): Boolean = (Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
        .contains("$packageName/${KeyService::class.java.name}")

    private fun askPermissions() {
        val msg = StringBuilder()
        if (!Settings.canDrawOverlays(this)) {
            msg.append("Дозвольте показ поверх інших застосунків. ")
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        }
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            msg.append("Дозвольте роботу у фоні без обмежень. ")
            runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        }
        Toast.makeText(this, if (msg.isEmpty()) "Усі дозволи вже надано" else msg.toString(), Toast.LENGTH_LONG).show()
    }

    private fun setupVolume() {
        if (volEnabledInSystem()) {
            volumeZoom = !volumeZoom
            getSharedPreferences("prefs", 0).edit().putBoolean("volzoom", volumeZoom).apply()
            Toast.makeText(this, if (volumeZoom) "VOL+/VOL− = масштаб карти" else "VOL+/VOL− = системна гучність", Toast.LENGTH_LONG).show()
            return
        }
        val svc = "$packageName/${KeyService::class.java.name}"
        val ok = runCatching {
            val cur = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (cur.isNullOrEmpty()) svc else "$cur:$svc")
            Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }.isSuccess
        if (ok) Toast.makeText(this, "Увімкнено: VOL+/VOL− змінюють масштаб", Toast.LENGTH_LONG).show()
        else {
            Toast.makeText(this, "Увімкніть «Карта тривог: VOL = масштаб» у Спеціальних можливостях", Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
    }

    override fun onResume() { super.onResume(); foreground = this; volumeZoom = getSharedPreferences("prefs", 0).getBoolean("volzoom", true) }
    override fun onPause() { foreground = null; if (::map.isInitialized) map.releaseKeys(); super.onPause() }
    override fun onStop() { runCatching { net.unregisterNetworkCallback(netCb) }; super.onStop() }
    override fun onDestroy() { data.listeners -= alertsListener; closeFallback(); super.onDestroy() }
}

private const val CHEAT = """Стрілки — плавний зсув карти (чим довше тримаєте, тим швидше).
VOL+ / VOL− (після одноразового налаштування — див. Menu), CH▲ / CH▼, Page Up/Down, +/− — масштаб (утримуйте для плавного).
OK (коротко) — наблизити / повернути загальний вигляд.
OK (довго) або Menu — це меню.
Back — вся Україна; ще раз Back двічі — вихід.
0, Play/Pause, червона кнопка, Info — швидко «вся Україна».
Угорі зліва з'являється напис лише коли у Львівській області тривога чи попередження.
Поверх інших застосунків (фільм тощо) тривога Львівщини показується на весь екран; OK або Назад — закрити. Звук і дозволи — у цьому меню."""

private const val CREDITS = """УВАГА: NEPTUN — інформаційний агрегатор, а не офіційна система оповіщення. Цей застосунок не замінює офіційні сигнали повітряної тривоги.

Дані: «Карта повітряних тривог України — NEPTUN» (https://neptun.in.ua), відкритий API (REST + WebSocket) за умовами https://neptun.in.ua/api-terms: безкоштовно, лише читання, з обов'язковою атрибуцією, без гарантій.
NEPTUN — інформаційний агрегатор, а не офіційна система оповіщення. Дані можуть мати неточності й затримки; завжди керуйтеся офіційними сигналами тривоги.

Межі областей і районів: файли oblasts.geojson та raions.geojson, на які посилається документація API NEPTUN (https://neptun.in.ua/developers). Окремої ліцензії на них NEPTUN не вказує, тож застосунок не вкладає їх у себе, а завантажує на пристрій і кешує (оновлення раз на добу).

Звук сирени: «Air Raid Alert - Ukraine during russian invasion 2022» (фрагмент 14 с), автор Lystopad, Wikimedia Commons, ліцензія CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0). Джерело: https://commons.wikimedia.org/wiki/File:Air_Raid_Alert_-_Ukraine_during_russian_invasion_2022.ogg . Фрагмент обрізано, перекодовано в MP3 і вирівняно за гучністю; поширюється на тих самих умовах (CC BY-SA 4.0).

Назва, логотип і бренд NEPTUN належать проєкту й тут не використовуються.
Бібліотеки: OkHttp (Apache-2.0), AndroidX (Apache-2.0). Шрифт системний (Roboto, Apache-2.0).
Застосунок неофіційний."""
