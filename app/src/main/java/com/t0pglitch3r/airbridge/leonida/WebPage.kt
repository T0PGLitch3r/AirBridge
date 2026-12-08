package com.t0pglitch3r.airbridge.leonida

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.http.SslError
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * A real browser page drawn off-screen: a WebView in a Presentation on a private virtual display, whose pixels come
 * back through an ImageReader. Hardware-accelerated, so video and canvas pages render. All calls on the main thread.
 */
@SuppressLint("SetJavaScriptEnabled")
class WebPage(
    private val ctx: Context,
    private val onFrame: (IntArray, Int, Int) -> Unit,
    private val onState: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("leonida-web-capture").also { it.start() }
    private val capHandler = Handler(capThread.looper)
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var presentation: Presentation? = null
    lateinit var web: WebView
        private set
    private var w = 432
    private var h = 600
    private var zoom = 1f
    private var downTime = 0L
    private var down = false
    private var bitmap: Bitmap? = null
    @Volatile var lastFrame: IntArray? = null
        private set
    @Volatile var paused = false
    /** Only copy pixels while a PS5 is connected. */
    var wanted: () -> Boolean = { true }

    // page state for the PS5's address bar
    var loading = false; var progress = 0; var err = 0; var cursor = 0
    var editing = false; var password = false; var value = ""
    var onStartPage = true

    var phoneAvailable: () -> Boolean = { false }
    var onPhoneRequested: () -> Unit = {}

    fun create(width: Int, height: Int, z: Float) {
        w = width; h = height; zoom = z
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val r = newReader()
        val vd = dm.createVirtualDisplay("leonida-web", w, h, dpi(), r.surface, 0) // private: owned by this app
        display = vd
        val p = Presentation(ctx, vd.display)
        web = WebView(p.context)
        setupWebView()
        p.setContentView(web)
        p.show()
        presentation = p
        loadStart()
    }

    private fun dpi() = (160 * zoom).toInt()

    private fun newReader(): ImageReader {
        reader?.close()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ ir -> grab(ir) }, capHandler)
        reader = r
        return r
    }

    fun resize(width: Int, height: Int, z: Float) {
        if (width == w && height == h && z == zoom) return
        w = width; h = height; zoom = z
        val r = newReader()
        display?.resize(w, h, dpi())
        display?.surface = r.surface
        bitmap = null
        web.requestLayout(); web.invalidate()
    }

    private fun grab(ir: ImageReader) {
        val img = try { ir.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            if (img.width != w || img.height != h || paused || !wanted()) return
            val plane = img.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            val bmp = bitmap?.takeIf { it.width == rowPixels && it.height == h }
                ?: Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
            bmp.copyPixelsFromBuffer(plane.buffer)
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            lastFrame = px
            if (!paused) onFrame(px, w, h)
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    private fun setupWebView() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false) // target=_blank opens here
            builtInZoomControls = false
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = false
        }
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        android.webkit.CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // YouTube / Google cookie consent answered "reject all", like the PC server does
            setCookie("https://www.youtube.com", "SOCS=CAI; domain=.youtube.com; path=/; secure")
            setCookie("https://www.google.com", "SOCS=CAI; domain=.google.com; path=/; secure")
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "leonida") {
                    if (u.host == "phone") onPhoneRequested() else loadStart()
                    return true
                }
                if (u.scheme != "http" && u.scheme != "https") return true
                if (literalPrivate(u.host)) { showError(u.toString(), "private and local addresses are not allowed", -1); return true }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val host = request.url.host ?: return null
                if ((request.url.scheme == "http" || request.url.scheme == "https") && isPrivate(host)) {
                    if (request.isForMainFrame) main.post { err = -1; onState() }
                    return WebResourceResponse("text/html", "utf-8", 403, "Forbidden", emptyMap(),
                        ByteArrayInputStream(errorHtml(request.url.toString(), "private and local addresses are not allowed").toByteArray()))
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loading = true; progress = 100; editing = false; password = false; value = ""
                onStartPage = url == START_URL
                onState()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                loading = false
                onStartPage = url == START_URL
                onState()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                onStartPage = url == START_URL
                onState()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                val code = when (error.errorCode) {
                    ERROR_HOST_LOOKUP -> -2
                    ERROR_TIMEOUT -> -4
                    ERROR_FAILED_SSL_HANDSHAKE -> -5
                    ERROR_REDIRECT_LOOP -> -6
                    else -> -3
                }
                showError(request.url.toString(), error.description?.toString() ?: "error", code)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) { progress = newProgress * 10; onState() }
            override fun onReceivedTitle(view: WebView, title: String?) { onState() }
            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.confirm(); return true }
            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.confirm(); return true }
        }
        web.setBackgroundColor(0xFF0E1116.toInt())
    }

    fun showError(url: String, why: String, code: Int) {
        err = code
        web.loadDataWithBaseURL(null, errorHtml(url, why), "text/html", "utf-8", null)
        onState()
    }

    fun loadStart() {
        err = 0
        web.loadDataWithBaseURL(START_URL, startHtml(phoneAvailable()), "text/html", "utf-8", null)
    }

    fun refreshStartIfShown() { if (onStartPage) loadStart() }

    // ---------------- input ----------------

    fun pointer(type: Int, x: Int, y: Int, dx: Int, dy: Int) {
        val fx = x.toFloat(); val fy = y.toFloat()
        val now = SystemClock.uptimeMillis()
        when (type) {
            1 -> if (down) touch(MotionEvent.ACTION_MOVE, fx, fy, now) else {
                hover(fx, fy, now)
                cursorSoon(fx, fy)
            }
            2 -> { down = true; downTime = now; touch(MotionEvent.ACTION_DOWN, fx, fy, now) }
            3 -> {
                if (down) touch(MotionEvent.ACTION_UP, fx, fy, now)
                down = false
                main.postDelayed({ refreshFocus() }, 150)
            }
            4 -> scroll(fx, fy, dx, dy, now)
        }
    }

    private fun touch(action: Int, x: Float, y: Float, now: Long) {
        val e = MotionEvent.obtain(downTime, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        web.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun hover(x: Float, y: Float, now: Long) {
        val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0)
        e.source = InputDevice.SOURCE_MOUSE
        web.dispatchGenericMotionEvent(e)
        e.recycle()
    }

    private fun scroll(x: Float, y: Float, dx: Int, dy: Int, now: Long) {
        val vc = ViewConfiguration.get(web.context)
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y
            setAxisValue(MotionEvent.AXIS_VSCROLL, -dy / vc.scaledVerticalScrollFactor)
            setAxisValue(MotionEvent.AXIS_HSCROLL, dx / vc.scaledHorizontalScrollFactor)
        })
        val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0)
        web.dispatchGenericMotionEvent(e)
        e.recycle()
    }

    private var cursorPending: Runnable? = null
    private fun cursorSoon(x: Float, y: Float) {
        cursorPending?.let { main.removeCallbacks(it) }
        val r = Runnable {
            web.evaluateJavascript(cursorJs(x / zoom, y / zoom)) { v ->
                val c = v?.toIntOrNull() ?: 0
                if (c != cursor) { cursor = c; onState() }
            }
        }
        cursorPending = r
        main.postDelayed(r, 80)
    }

    fun key(k: Int) {
        val code = KEYS[k] ?: return
        val now = SystemClock.uptimeMillis()
        web.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        web.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        main.postDelayed({ refreshFocus() }, 100)
    }

    fun text(t: String) {
        if (t.isEmpty()) {
            web.evaluateJavascript(SELECT_JS, null)
            main.postDelayed({ key(2) }, 30)
            return
        }
        web.evaluateJavascript("$SELECT_JS;document.execCommand('insertText',false,${JSONObject.quote(t)});", null)
        main.postDelayed({ refreshFocus() }, 100)
    }

    fun refreshFocus() {
        web.evaluateJavascript(FOCUS_JS) { v ->
            try {
                val a = JSONArray(v)
                editing = a.getInt(0) == 1; password = a.getInt(1) == 1; value = a.getString(2)
            } catch (_: Exception) { editing = false }
            onState()
        }
    }

    fun go(text: String): Boolean {
        val url = target(text) ?: run { err = -1; onState(); return false }
        err = 0
        if (url == "leonida://phone") { onPhoneRequested(); return true }
        val host = hostOf(url)
        if (literalPrivate(host)) { showError(url, "private and local addresses are not allowed", -1); return true }
        web.loadUrl(url)
        return true
    }

    private fun hostOf(url: String): String? = try { URI(url).host } catch (_: Exception) { null }

    fun back() { if (web.canGoBack()) web.goBack() }
    fun forward() { if (web.canGoForward()) web.goForward() }
    fun reload() = web.reload()
    fun stopLoading() = web.stopLoading()

    fun shownUrl(): String = if (onStartPage) "Leonida start page" else (web.url ?: "")
    fun title(): String = if (onStartPage) "Leonida" else (web.title ?: "")

    fun destroy() {
        runCatching { presentation?.dismiss() }
        runCatching { web.destroy() }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        capThread.quitSafely()
    }

    companion object {
        const val START_URL = "https://leonida.start/"

        private val KEYS = mapOf(
            1 to KeyEvent.KEYCODE_ENTER, 2 to KeyEvent.KEYCODE_DEL, 3 to KeyEvent.KEYCODE_TAB, 4 to KeyEvent.KEYCODE_ESCAPE,
            5 to KeyEvent.KEYCODE_DPAD_LEFT, 6 to KeyEvent.KEYCODE_DPAD_UP, 7 to KeyEvent.KEYCODE_DPAD_RIGHT,
            8 to KeyEvent.KEYCODE_DPAD_DOWN, 9 to KeyEvent.KEYCODE_PAGE_UP, 10 to KeyEvent.KEYCODE_PAGE_DOWN,
            11 to KeyEvent.KEYCODE_MOVE_HOME, 12 to KeyEvent.KEYCODE_MOVE_END,
        )

        private const val DEEP_ACTIVE = "let e=document.activeElement;while(e&&e.shadowRoot&&e.shadowRoot.activeElement)e=e.shadowRoot.activeElement;"
        private const val FOCUS_JS = "(()=>{$DEEP_ACTIVE const ed=!!e&&(e.isContentEditable||e.tagName==='TEXTAREA'||(e.tagName==='INPUT'&&!/^(button|submit|reset|checkbox|radio|file|image|range|color|hidden)$/i.test(e.type)));" +
                "return ed?[1,e.type==='password'?1:0,String(e.isContentEditable?e.innerText:e.value||'').slice(0,512)]:[0,0,''];})()"
        private const val SELECT_JS = "(()=>{$DEEP_ACTIVE if(e&&e.select)e.select();else if(e&&e.isContentEditable)document.execCommand('selectAll');})()"
        private fun cursorJs(x: Float, y: Float) = "(()=>{let e=document.elementFromPoint($x,$y);if(!e)return 0;" +
                "if(e.closest('a[href],button,select,summary,label,[role=button],[role=link],[onclick]'))return 1;" +
                "const c=getComputedStyle(e).cursor;return c==='pointer'?1:c==='text'||e.isContentEditable||/^(INPUT|TEXTAREA)$/.test(e.tagName)?2:0;})()"

        private val PHONE_WORDS = Regex("^(phone|my phone|phone screen|airbridge)$", RegexOption.IGNORE_CASE)

        /** The address bar's text -> URL (same rules as the PC server), "leonida://phone", or null. */
        fun target(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty() || t.length > 2048) return null
            if (PHONE_WORDS.matches(t)) return "leonida://phone"
            if (Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE).containsMatchIn(t) &&
                !Regex("^[^\\s/:]+\\.[^\\s/:]+:\\d+").containsMatchIn(t)
            ) {
                return try {
                    val u = URI(t)
                    if (u.scheme.equals("http", true) || u.scheme.equals("https", true)) t else null
                } catch (_: Exception) { null }
            }
            if (Regex("\\s").containsMatchIn(t) || !Regex("^[^/]+\\.[a-z0-9-]{2,}(:\\d+)?(/.*)?$", RegexOption.IGNORE_CASE).matches(t))
                return "https://duckduckgo.com/?q=" + URLEncoder.encode(t, "UTF-8").replace("+", "%20")
            return "https://$t"
        }

        private val privateCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

        private fun privateAddr(a: InetAddress): Boolean = a.isLoopbackAddress || a.isSiteLocalAddress ||
                a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress ||
                (a is Inet4Address && a.address[0].toInt() and 0xFF == 100 && (a.address[1].toInt() and 0xC0) == 64) ||
                (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

        /** Host written as a private IP, "localhost" or a ".local" name (no DNS: safe on the main thread). */
        fun literalPrivate(host: String?): Boolean {
            val h = host?.trim('[', ']')?.lowercase() ?: return false
            if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")) return true
            val ipLike = Regex("^[0-9.]+$").matches(h) || h.contains(':')
            return ipLike && runCatching { privateAddr(InetAddress.getByName(h)) }.getOrDefault(false)
        }

        /** Like the PC server's proxy: pages may not reach the home network. Resolves names (background thread). */
        fun isPrivate(host: String): Boolean {
            if (literalPrivate(host)) return true
            val now = System.currentTimeMillis()
            privateCache[host]?.let { (v, at) -> if (now - at < 60_000) return v }
            val v = runCatching { InetAddress.getAllByName(host).any { privateAddr(it) } }.getOrDefault(false)
            privateCache[host] = v to now
            return v
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        fun errorHtml(url: String, why: String) = """<meta name=viewport content="width=device-width"><body style="font:16px sans-serif;padding:24px;color:#ddd;background:#0e1116">
<h2>This page cannot be opened</h2><p style="word-break:break-all">${esc(url)}</p><p style="color:#888">${esc(why)}</p>"""

        fun startHtml(phoneLive: Boolean): String {
            val tile = if (phoneLive)
                """<a class=t href="leonida://phone"><b>&#128241; Phone screen</b><span>Your phone is streaming. Tap to watch it here.</span></a>"""
            else
                """<div class="t off"><b>&#128241; Phone screen</b><span>In AirBridge tap <i>Stream to the in-game phone</i>. The tile lights up by itself.</span></div>"""
            return """<!doctype html><html><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>Leonida</title>
<style>body{margin:0;font:16px sans-serif;background:#0e1116;color:#e8ecf2;padding:22px}h1{font-size:22px;margin:4px 0 4px}p.s{color:#8a93a3;font-size:13px;margin:0 0 18px}
form{display:flex;gap:8px;margin-bottom:18px}input{flex:1;font-size:17px;padding:12px;border-radius:12px;border:0;background:#1d232c;color:#fff}
button{font-size:16px;padding:0 16px;border:0;border-radius:12px;background:#3d8bff;color:#fff}
.t{display:block;text-decoration:none;color:inherit;background:#181c23;border:2px solid #3d8bff;border-radius:16px;padding:18px}
.t b{display:block;font-size:19px;margin-bottom:6px}.t span{color:#8a93a3;font-size:14px}.off{border-color:#2a313c;opacity:.75}</style></head>
<body><h1>Leonida Web</h1><p class=s>Running on your phone (AirBridge)</p><form action="https://duckduckgo.com/" method=get><input name=q placeholder="Search or type an address" autocomplete=off><button>Go</button></form>
$tile</body></html>"""
        }
    }
}
