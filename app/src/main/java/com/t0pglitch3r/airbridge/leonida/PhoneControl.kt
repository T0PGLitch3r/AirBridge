package com.t0pglitch3r.airbridge.leonida

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.t0pglitch3r.airbridge.App
import java.security.SecureRandom

/**
 * Everything about showing the phone in the game's phone and steering it from there:
 * how the picture fills the screen, and turning game input (normalised 0..1 positions) into real taps and swipes
 * through the accessibility service.
 */
object PhoneControl {
    enum class Fit(val label: String, val css: String) {
        STRETCH("Stretch to fill", "fill"), FILL("Zoom to fill (crops edges)", "cover"), FIT("Fit (black bars)", "contain")
    }

    private val prefs get() = App.instance.getSharedPreferences("airbridge", Context.MODE_PRIVATE)

    var fit: Fit
        get() = runCatching { Fit.valueOf(prefs.getString("phone_fit", Fit.STRETCH.name)!!) }.getOrDefault(Fit.STRETCH)
        set(v) = prefs.edit().putString("phone_fit", v.name).apply()

    /** Use the PC server's exact JPEG encoder instead of Android's fast one (if the picture stays black). */
    var compatPicture: Boolean
        get() = prefs.getBoolean("compat_picture", false)
        set(v) = prefs.edit().putBoolean("compat_picture", v).apply()

    /** Key the MJPEG page must send with input (stops other devices on the network from tapping your phone). */
    val webKey: String by lazy { ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) } }

    val available: Boolean get() = ControlService.instance != null

    // ---------------- picture placement ----------------

    /**
     * Source and destination rectangles to draw a sw x sh frame into w x h with the current fit.
     * [content] is the part of the frame that is real screen (black bars Android put around it are left out).
     */
    fun rects(sw: Int, sh: Int, w: Int, h: Int, content: Rect = Rect(0, 0, sw, sh)): Pair<Rect, Rect> {
        val cw0 = content.width(); val ch0 = content.height()
        return when (fit) {
            Fit.STRETCH -> Rect(content) to Rect(0, 0, w, h)
            Fit.FIT -> {
                val s = minOf(w.toFloat() / cw0, h.toFloat() / ch0)
                val dw = (cw0 * s).toInt(); val dh = (ch0 * s).toInt()
                val l = (w - dw) / 2; val t = (h - dh) / 2
                Rect(content) to Rect(l, t, l + dw, t + dh)
            }
            Fit.FILL -> {
                val s = maxOf(w.toFloat() / cw0, h.toFloat() / ch0)
                val cw = (w / s).toInt(); val ch = (h / s).toInt()
                val l = content.left + (cw0 - cw) / 2; val t = content.top + (ch0 - ch) / 2
                Rect(l, t, l + cw, t + ch) to Rect(0, 0, w, h)
            }
        }
    }

    /** A point on the game's screen (w x h) -> position on the phone (0..1), or null if it's on a black bar. */
    fun toPhone(x: Int, y: Int, w: Int, h: Int, sw: Int, sh: Int, content: Rect = Rect(0, 0, sw, sh)): PointF? {
        val (src, dst) = rects(sw, sh, w, h, content)
        if (x < dst.left || x >= dst.right || y < dst.top || y >= dst.bottom) return null
        val fx = src.left + (x - dst.left) * src.width().toFloat() / dst.width()
        val fy = src.top + (y - dst.top) * src.height().toFloat() / dst.height()
        return PointF((fx - content.left) / content.width(), (fy - content.top) / content.height())
    }

    /**
     * Where the real screen is inside a captured frame: Android sometimes letterboxes the capture with pure black
     * bars (seen on a Pixel 10, Android 17). Only symmetric, fully black edges count, so a dark wallpaper is kept.
     */
    fun contentBounds(bmp: android.graphics.Bitmap, sw: Int, sh: Int): Rect {
        fun black(p: Int) = (p shr 16 and 0xFF) < 10 && (p shr 8 and 0xFF) < 10 && (p and 0xFF) < 10
        val col = IntArray(sh); val row = IntArray(sw)
        fun colBlack(x: Int): Boolean { bmp.getPixels(col, 0, 1, x, 0, 1, sh); var y = 0; while (y < sh) { if (!black(col[y])) return false; y += 3 }; return true }
        fun rowBlack(y: Int): Boolean { bmp.getPixels(row, 0, sw, 0, y, sw, 1); var x = 0; while (x < sw) { if (!black(row[x])) return false; x += 3 }; return true }
        var l = 0; while (l < sw / 3 && colBlack(l)) l++
        var r = 0; while (r < sw / 3 && colBlack(sw - 1 - r)) r++
        var t = 0; while (t < sh / 3 && rowBlack(t)) t++
        var b = 0; while (b < sh / 3 && rowBlack(sh - 1 - b)) b++
        val side = if (l > sw * 0.03 && r > sw * 0.03 && Math.abs(l - r) <= sw * 0.03) minOf(l, r) else 0
        val top = if (t > sh * 0.03 && b > sh * 0.03 && Math.abs(t - b) <= sh * 0.03) minOf(t, b) else 0
        return Rect(side, top, sw - side, sh - top)
    }

    // ---------------- input ----------------

    private val main = Handler(Looper.getMainLooper())
    private val points = ArrayList<PointF>()
    private var downAt = 0L
    private var wheelX = 0f; private var wheelY = 0f; private var wheelDy = 0f; private var wheelDx = 0f
    private val wheelFlush = Runnable { flushWheel() }

    private fun screen(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        App.instance.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private fun px(p: PointF): PointF {
        val (sw, sh) = screen()
        return PointF((p.x.coerceIn(0f, 0.999f) * sw), (p.y.coerceIn(0f, 0.999f) * sh))
    }

    fun press(p: PointF) = main.post {
        points.clear(); points.add(px(p)); downAt = SystemClock.uptimeMillis()
    }

    fun move(p: PointF) = main.post {
        if (points.isEmpty() || points.size > 200) return@post
        val q = px(p)
        val last = points.last()
        if (Math.hypot((q.x - last.x).toDouble(), (q.y - last.y).toDouble()) > 6) points.add(q)
    }

    fun release(p: PointF?) = main.post {
        if (points.isEmpty()) return@post
        if (p != null) points.add(px(p))
        val first = points.first()
        val far = points.maxOf { Math.hypot((it.x - first.x).toDouble(), (it.y - first.y).toDouble()) }
        val held = (SystemClock.uptimeMillis() - downAt).coerceIn(1, 4000)
        val path = Path().apply {
            moveTo(first.x, first.y)
            if (far < 24) lineTo(first.x + 1, first.y) // a tap (or a long press if held)
            else points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        val dur = if (far < 24) (if (held > 450) held.coerceAtLeast(650) else 60L) else held.coerceIn(80, 1500)
        gesture(path, dur)
        points.clear()
    }

    /** Wheel / scroll: dy, dx as a fraction of the phone screen. Collected for a moment, then one swipe. */
    fun wheel(p: PointF, dyFrac: Float, dxFrac: Float) = main.post {
        val q = px(p)
        wheelX = q.x; wheelY = q.y; wheelDy += dyFrac; wheelDx += dxFrac
        main.removeCallbacks(wheelFlush)
        main.postDelayed(wheelFlush, 70)
    }

    private fun flushWheel() {
        val (sw, sh) = screen()
        val dy = (wheelDy * sh).coerceIn(-sh * 0.6f, sh * 0.6f)
        val dx = (wheelDx * sw).coerceIn(-sw * 0.6f, sw * 0.6f)
        wheelDy = 0f; wheelDx = 0f
        if (Math.abs(dy) < 4 && Math.abs(dx) < 4) return
        // scrolling down = finger moving up; start where it fits on screen
        val sx = (wheelX).coerceIn(sw * 0.1f, sw * 0.9f)
        val sy = if (dy > 0) maxOf(wheelY, dy + sh * 0.1f).coerceAtMost(sh * 0.9f) else minOf(wheelY, sh * 0.9f + dy).coerceAtLeast(sh * 0.1f)
        val path = Path().apply { moveTo(sx, sy); lineTo((sx - dx).coerceIn(1f, sw - 1f), (sy - dy).coerceIn(1f, sh - 1f)) }
        gesture(path, 220)
    }

    private fun gesture(path: Path, duration: Long) {
        val svc = ControlService.instance ?: return
        runCatching {
            svc.dispatchGesture(GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build(), null, null)
        }
    }

    fun back() { ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
    fun home() { ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
    fun recents() { ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) }

    // ---------------- typing ----------------

    @Volatile var editing = false
    @Volatile var editValue = ""
    @Volatile var password = false
    var onEditChange: (() -> Unit)? = null

    private fun focused(): AccessibilityNodeInfo? =
        ControlService.instance?.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    /** The PS5 keyboard's text replaces the focused field's text. */
    fun setText(t: String) = main.post {
        val n = focused() ?: return@post
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        })
        editValue = t
        onEditChange?.invoke()
    }

    fun key(k: Int) = main.post {
        when (k) {
            1 -> focused()?.let { n ->
                if (Build.VERSION.SDK_INT >= 30) n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            2 -> focused()?.let { n ->
                val cur = n.text?.toString() ?: ""
                if (cur.isNotEmpty()) n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cur.dropLast(1))
                })
            }
            4 -> back()
            11 -> home()
        }
    }

    internal fun onEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_VIEW_FOCUSED && e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val n = focused()
        val ed = n?.isEditable == true
        val pw = n?.isPassword == true
        val v = if (ed && !pw) n?.text?.toString()?.take(250) ?: "" else ""
        if (ed != editing || v != editValue || pw != password) {
            editing = ed; editValue = v; password = pw
            onEditChange?.invoke()
        }
    }
}

/** Android's way for an app to tap and type on other apps. Switched on by the user in Settings > Accessibility. */
class ControlService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent) { PhoneControl.onEvent(event) }
    override fun onInterrupt() {}
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onUnbind(intent: android.content.Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(intent) }

    companion object {
        @Volatile var instance: ControlService? = null
            internal set
    }
}
