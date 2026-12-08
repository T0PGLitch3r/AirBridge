package com.t0pglitch3r.airbridge.leonida

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.R
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.SecureRandom

/**
 * The Leonida Web Server, on the phone: the PS5's Web Broweser app connects here (port 9050) instead of to a PC.
 * Pages are drawn by Android's WebView; the "Phone screen" page shows this phone's own screen directly.
 */
class LeonidaWebService : Service(), WebRenderCore.Backend {

    private val main = Handler(Looper.getMainLooper())
    private var core: WebRenderCore? = null
    private var page: WebPage? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var phoneMode = false
    private var phoneThread: Thread? = null
    private var vw = 432
    private var vh = 600
    private var lastFeedActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (core != null) return START_NOT_STICKY
        goForeground()
        try {
            val c = WebRenderCore(token(this), PORT, 15, 75, this)
            c.start()
            core = c
        } catch (e: Exception) {
            status.value = "Could not start: port $PORT is busy (${e.message})"
            stopSelf(); return START_NOT_STICKY
        }
        page = WebPage(this, onFrame = { px, w, h -> if (!phoneMode) core?.submitFrame(px, w, h) }, onState = { pushState() }).also { p ->
            p.phoneAvailable = { LeonidaFeed.active }
            p.onPhoneRequested = { enterPhoneMode() }
            try {
                p.create(vw, vh, 1.5f)
            } catch (e: Exception) {
                Log.e(TAG, "page", e)
                status.value = "The browser could not start: ${e.message}"
            }
        }
        running.value = true
        status.value = "Running. PS5 file: webrender.cfg with host=${App.localIpv4()}"
        main.post(feedWatch)
        return START_NOT_STICKY
    }

    private val feedWatch = object : Runnable {
        override fun run() {
            val active = LeonidaFeed.active
            if (active != lastFeedActive) {
                lastFeedActive = active
                page?.refreshStartIfShown()
                if (!active && phoneMode) exitPhoneMode(home = true)
            }
            main.postDelayed(this, 1500)
        }
    }

    private fun goForeground() {
        val stop = PendingIntent.getService(this, 2, Intent(this, LeonidaWebService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Leonida Web Server is running")
            .setContentText("The game's Web Broweser app connects to this phone")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
        if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "leonida-web").apply { acquire() }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airbridge:leonida-web").apply { acquire() }
    }

    // ---------------- state ----------------

    private fun pushState() {
        val c = core ?: return
        val p = page ?: return
        val st = WebRenderCore.State()
        if (phoneMode) {
            st.url = "AirBridge phone screen"; st.title = "Phone screen"; st.back = true
        } else {
            st.url = p.shownUrl(); st.title = p.title()
            st.loading = p.loading; st.load = p.progress.coerceIn(0, 1000)
            st.back = p.web.canGoBack(); st.fwd = p.web.canGoForward()
            st.editing = p.editing; st.password = p.password; st.value = p.value
            st.cursor = p.cursor; st.err = p.err
        }
        c.submitState(st)
    }

    // ---------------- WebRenderCore.Backend (reader thread) ----------------

    override fun onViewport(w: Int, h: Int, zoom: Float) {
        vw = w; vh = h
        main.post { page?.resize(w, h, zoom) }
        status.value = "PS5 connected"
    }

    override fun onPointer(type: Int, button: Int, x: Int, y: Int, dx: Int, dy: Int) {
        if (phoneMode) return
        main.post { page?.pointer(type, x, y, dx, dy) }
    }

    override fun onKey(key: Int) { if (!phoneMode) main.post { page?.key(key) } }

    override fun onText(text: String) { if (!phoneMode) main.post { page?.text(text) } }

    override fun onNav(key: Int, text: String) {
        main.post {
            val p = page ?: return@post
            if (phoneMode) {
                when (key) {
                    1 -> { exitPhoneMode(home = false); p.go(text) }
                    2, 6 -> exitPhoneMode(home = key == 6)
                }
                return@post
            }
            when (key) {
                1 -> p.go(text)
                2 -> p.back()
                3 -> p.forward()
                4 -> p.reload()
                5 -> p.stopLoading()
                6 -> p.loadStart()
            }
        }
    }

    override fun onRefresh() {
        if (phoneMode) return
        page?.lastFrame?.let { core?.submitFrame(it, vw, vh) }
        main.post { page?.web?.invalidate() }
    }

    override fun log(line: String) {
        Log.i(TAG, line)
        if (line.startsWith("session closed")) status.value = "Running. Waiting for the PS5…"
    }

    // ---------------- phone screen page ----------------

    private fun enterPhoneMode() {
        if (!LeonidaFeed.active) { page?.loadStart(); return }
        if (phoneMode) return
        phoneMode = true
        page?.paused = true
        core?.requestFull()
        pushState()
        phoneThread = Thread({ phoneLoop() }, "leonida-phone").apply { isDaemon = true; start() }
    }

    private fun exitPhoneMode(home: Boolean) {
        if (!phoneMode) return
        phoneMode = false
        phoneThread?.interrupt()
        page?.paused = false
        core?.requestFull()
        if (home) page?.loadStart()
        page?.lastFrame?.let { core?.submitFrame(it, vw, vh) }
        pushState()
    }

    /** Phone screen JPEGs (from "Stream to the in-game phone") scaled into the game phone's viewport. */
    private fun phoneLoop() {
        var last = 0L
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var canvasBmp: Bitmap? = null
        while (phoneMode) {
            val (n, jpeg) = LeonidaFeed.next(last) ?: run {
                if (!LeonidaFeed.active) { main.post { exitPhoneMode(home = true) }; return }
                null
            } ?: continue
            if (n == last) continue
            last = n
            val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
            val w = vw; val h = vh
            val out = canvasBmp?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { canvasBmp = it }
            val c = Canvas(out)
            c.drawColor(Color.BLACK)
            val s = minOf(w.toFloat() / src.width, h.toFloat() / src.height)
            val dw = (src.width * s).toInt(); val dh = (src.height * s).toInt()
            val l = (w - dw) / 2; val t = (h - dh) / 2
            c.drawBitmap(src, null, Rect(l, t, l + dw, t + dh), paint)
            src.recycle()
            val px = IntArray(w * h)
            out.getPixels(px, 0, w, 0, 0, w, h)
            if (phoneMode) core?.submitFrame(px, w, h)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(feedWatch)
        phoneMode = false
        phoneThread?.interrupt()
        core?.stop(); core = null
        page?.destroy(); page = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
        running.value = false
        status.value = "Stopped"
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LeonidaWeb"
        const val PORT = 9050
        const val ACTION_STOP = "stop"
        private const val NOTIF_ID = 77

        val running = MutableStateFlow(false)
        val status = MutableStateFlow("")

        /** The password between the PS5 and this phone (kept, so webrender.cfg stays valid). */
        fun token(ctx: Context): String {
            val prefs = ctx.getSharedPreferences("airbridge", Context.MODE_PRIVATE)
            return prefs.getString("leonida_token", null) ?: run {
                val b = ByteArray(18).also { SecureRandom().nextBytes(it) }
                val t = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                prefs.edit().putString("leonida_token", t).apply()
                t
            }
        }

        fun config(ctx: Context): String = WebRenderCore.config(App.localIpv4() ?: "0.0.0.0", PORT, token(ctx))

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, LeonidaWebService::class.java))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, LeonidaWebService::class.java).setAction(ACTION_STOP))
    }
}
