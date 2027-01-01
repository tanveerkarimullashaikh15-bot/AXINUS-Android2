package com.axinus.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.graphics.Path
import android.graphics.Bitmap
import android.util.Base64
import android.view.Display
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

class AxAccess : AccessibilityService() {

    companion object {
        @Volatile var inst: AxAccess? = null
        val BLOCK_PKG = listOf("paisa", "phonepe", "paytm", "bhim", "bank", "wallet", "upi")
        val BLOCK_TEXT = Regex("(?i)(\\bpay\\b|send money|transfer|buy now|place order|confirm order|delete|uninstall|\\bupi\\b|\\botp\\b|factory reset|\\bsend\\b)")
    }

    private var nodes: List<AccessibilityNodeInfo> = emptyList()
    private val main = Handler(Looper.getMainLooper())
    private var cursor: CursorView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null

    override fun onServiceConnected() {
        inst = this
        main.post { addCursor() }
        PhoneAgent.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        inst = null
        PhoneAgent.stop()
        main.post { removeCursor() }
        super.onDestroy()
    }

    // ---------- cursor overlay ----------
    private fun addCursor() {
        try {
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val v = CursorView(this)
            v.visibility = View.GONE
            val p = WindowManager.LayoutParams(
                120, 140,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.START
            p.x = 300; p.y = 600
            wm?.addView(v, p)
            cursor = v; lp = p
        } catch (e: Exception) {
        }
    }

    private fun removeCursor() {
        try { cursor?.let { wm?.removeView(it) } } catch (e: Exception) { }
        cursor = null
    }

    fun showCursor(on: Boolean) {
        main.post { cursor?.visibility = if (on) View.VISIBLE else View.GONE }
    }

    private fun moveCursor(x: Int, y: Int) {
        main.post {
            val v = cursor ?: return@post
            val p = lp ?: return@post
            v.visibility = View.VISIBLE
            val sx = p.x; val sy = p.y
            val tx = x - 60; val ty = y - 70
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 180
            a.addUpdateListener {
                val f = it.animatedValue as Float
                p.x = (sx + (tx - sx) * f).toInt()
                p.y = (sy + (ty - sy) * f).toInt()
                try { wm?.updateViewLayout(v, p) } catch (e: Exception) { }
            }
            a.start()
        }
        Thread.sleep(210)
    }

    // ---------- reading the screen ----------
    fun screen(): String {
        val root = rootInActiveWindow ?: return JSONObject().put("pkg", "").put("items", JSONArray()).toString()
        val list = ArrayList<AccessibilityNodeInfo>()
        val arr = JSONArray()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 40 || list.size >= 140) return
            if (n.isVisibleToUser && !n.isPassword) {
                val t0 = (n.text?.toString() ?: n.contentDescription?.toString() ?: "")
                val t = (if (t0.isEmpty() && n.isClickable) childText(n, 0) else t0).take(80)
                if (t.isNotEmpty() || n.isClickable || n.isEditable) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    list.add(n)
                    val o = JSONObject().put("i", list.size - 1).put("t", t)
                    val dmw = resources.displayMetrics.widthPixels; val dmh = resources.displayMetrics.heightPixels
                    if (dmw > 0 && dmh > 0) o.put("x", r.centerX() * 1000 / dmw).put("y", r.centerY() * 1000 / dmh)
                    if (n.isClickable) o.put("c", 1)
                    if (n.isEditable) o.put("e", 1)
                    if (n.isScrollable) o.put("s", 1)
                    if (dmw > 0 && dmh > 0) o.put("w", r.width() * 1000 / dmw).put("h", r.height() * 1000 / dmh)
                    if (n.isChecked) o.put("k", 1)
                    if (n.isSelected) o.put("sel", 1)
                    if (Build.VERSION.SDK_INT >= 30) n.stateDescription?.toString()?.let { if (it.isNotEmpty()) o.put("st", it.take(30)) }
                    n.viewIdResourceName?.substringAfter(":id/")?.let { o.put("r", it.take(40)) }
                    n.collectionItemInfo?.let { o.put("rc", "" + it.rowIndex + "," + it.columnIndex) }
                    arr.put(o)
                }
            }
            for (k in 0 until n.childCount) {
                val c = n.getChild(k)
                if (c != null) walk(c, d + 1)
            }
        }
        walk(root, 0)
        nodes = list
        return JSONObject().put("pkg", root.packageName?.toString() ?: "").put("items", arr).toString()
    }

    private fun childText(n: AccessibilityNodeInfo, d: Int): String {
        if (d > 3) return ""
        val sb = StringBuilder()
        for (k in 0 until n.childCount) {
            val c = n.getChild(k) ?: continue
            val x = c.text?.toString() ?: c.contentDescription?.toString() ?: ""
            if (x.isNotEmpty()) sb.append(x).append(" | ") else sb.append(childText(c, d + 1))
            if (sb.length > 70) break
        }
        return sb.toString().trim().trimEnd('|').trim()
    }

    fun currentPkg(): String = rootInActiveWindow?.packageName?.toString() ?: ""

    // ---------- acting ----------
    private fun tapXY(x: Int, y: Int): Boolean {
        val p = Path()
        p.moveTo(x.toFloat(), y.toFloat())
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 80)).build()
        return dispatchGesture(g, null, null)
    }


    // ---------- screen vision ----------
    /** screenshot -> base64 JPEG (max 720px wide). returns "ERR: ..." on failure */
    fun shotB64(): String {
        if (Build.VERSION.SDK_INT < 30) return "ERR: Android 11+ chahiye screenshot ke liye."
        val pkg = currentPkg().lowercase()
        if (BLOCK_PKG.any { pkg.contains(it) }) return "ERR: payment/bank app screen hai, privacy ke liye screenshot nahi liya."
        main.post { cursor?.visibility = View.INVISIBLE }
        Thread.sleep(180)
        val latch = CountDownLatch(1); var out = "ERR: screenshot nahi mila."
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, java.util.concurrent.Executors.newSingleThreadExecutor(), object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    try {
                        val hb = r.hardwareBuffer
                        val bm = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)!!.copy(Bitmap.Config.ARGB_8888, false)
                        hb.close()
                        val w = minOf(540, bm.width); val h = bm.height * w / bm.width
                        val sc = Bitmap.createScaledBitmap(bm, w, h, true)
                        val bo = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 55, bo)
                        out = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
                    } catch (e: Exception) { out = "ERR: " + e.message }
                    latch.countDown()
                }
                override fun onFailure(code: Int) { out = "ERR: screenshot fail code $code (kuch der baad try karo)"; latch.countDown() }
            })
            latch.await(6, TimeUnit.SECONDS)
        } catch (e: Exception) { out = "ERR: " + e.message }
        main.post { cursor?.visibility = View.VISIBLE }
        return out
    }

    private fun deepestAt(n: AccessibilityNodeInfo, x: Int, y: Int, d: Int = 0): AccessibilityNodeInfo? {
        val r = Rect(); n.getBoundsInScreen(r)
        if (!r.contains(x, y) || d > 30) return null
        for (i in 0 until n.childCount) { val c = n.getChild(i) ?: continue; val f = deepestAt(c, x, y, d + 1); if (f != null) return f }
        return n
    }

    /** tap at normalised 0..1000 coordinates; refuses send/pay/delete style targets */
    fun tapNorm(nx: Int, ny: Int, approved: Boolean): String {
        val dm = resources.displayMetrics
        val x = (nx.coerceIn(0, 1000) * dm.widthPixels / 1000.0).toInt(); val y = (ny.coerceIn(0, 1000) * dm.heightPixels / 1000.0).toInt()
        val pkg = currentPkg().lowercase()
        if (BLOCK_PKG.any { pkg.contains(it) }) return "BLOCKED: payment/bank app par tap nahi karunga."
        if (!approved) {
            var n = rootInActiveWindow?.let { deepestAt(it, x, y) }
            var k = 0
            while (n != null && k < 4) { if (BLOCK_TEXT.containsMatchIn(labelOf(n))) return "BLOCKED: '${labelOf(n).take(30)}' sensitive button hai, aap khud dabao."; n = n.parent; k++ }
        }
        moveCursor(x, y)
        return if (tapXY(x, y)) "ok" else "tap fail"
    }

    private fun scrollNode(down: Boolean): Boolean {
        // biggest scrollable area = the main feed (the first one is often a sideways chip row, which made "scroll up" do nothing)
        val r = Rect()
        val n = nodes.filter { it.isScrollable }.maxByOrNull { nd -> nd.getBoundsInScreen(r); r.width().toLong() * r.height() } ?: return false
        val b = Rect(); n.getBoundsInScreen(b)
        if (b.height() < b.width() / 2) return false
        val act = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return n.performAction(act)
    }

    private fun swipe(down: Boolean): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val a = dm.heightPixels * (if (down) 0.70f else 0.30f)
        val b = dm.heightPixels * (if (down) 0.30f else 0.70f)
        val p = Path()
        p.moveTo(x, a); p.lineTo(x, b)
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 250)).build()
        return dispatchGesture(g, null, null)
    }

    private fun node(i: Int): AccessibilityNodeInfo? = nodes.getOrNull(i)

    private fun center(n: AccessibilityNodeInfo): Pair<Int, Int> {
        val r = Rect()
        n.getBoundsInScreen(r)
        return Pair(r.centerX(), r.centerY())
    }

    /** returns "ok", "BLOCKED:...", or an error text */
    fun act(o: JSONObject): String {
        return try {
            when (o.optString("a")) {
                "open" -> openApp(o.optString("app"))
                "click" -> {
                    val n = node(o.optInt("i", -1)) ?: return "no such item"
                    clickNode(n, false)
                }
                "type" -> {
                    val n = node(o.optInt("i", -1)) ?: return "no such item"
                    if (!n.isEditable) return "item editable nahi hai, pehle us box par click karo"
                    val (x, y) = center(n)
                    moveCursor(x, y)
                    n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val txt = o.optString("t")
                    val b = Bundle()
                    b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, txt)
                    var ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
                    if (!ok) {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ax", txt))
                        ok = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    }
                    if (!ok) return "type failed"
                    if (o.optBoolean("submit")) {
                        Thread.sleep(300)
                        if (!imeEnter(n)) return "ok (typed, enter nahi dab paya - search button par click karo)"
                    }
                    "ok typed '" + txt.take(30) + "'"
                }
                "enter" -> {
                    val n = nodes.firstOrNull { it.isEditable && it.isFocused } ?: node(o.optInt("i", -1)) ?: return "koi text box nahi"
                    if (imeEnter(n)) "ok" else "enter failed"
                }
                "scroll" -> {
                    val down = o.optString("d") != "up"
                    if (scrollNode(down) || swipe(down)) "ok" else "scroll failed"
                }
                "back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "ok" else "back failed"
                "home" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) "ok" else "home failed"
                "qs" -> if (performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) "ok" else "qs failed"
                "wait" -> "ok"
                "tap" -> tapNorm(o.optInt("x"), o.optInt("y"), false)
                else -> "unknown action"
            }
        } catch (e: Exception) {
            "error: " + (e.message ?: "").take(60)
        }
    }


    private fun labelOf(n: AccessibilityNodeInfo) = (n.text?.toString() ?: n.contentDescription?.toString() ?: "")

    fun clickNode(n: AccessibilityNodeInfo, approved: Boolean): String {
        val label = labelOf(n)
        if (!approved && BLOCK_TEXT.containsMatchIn(label)) return "BLOCKED: '" + label.take(30) + "' sensitive hai, aap khud tap karo"
        val (x, y) = center(n)
        moveCursor(x, y)
        var t: AccessibilityNodeInfo? = n
        var done = false
        var hop = 0
        while (t != null && hop < 5 && !done) {
            if (t.isClickable) done = t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            t = t.parent
            hop++
        }
        if (!done) done = tapXY(x, y)
        return if (done) "ok" else "click failed"
    }

    /** click first visible item whose text/description matches any of the words (exact match preferred) */
    fun clickText(words: List<String>, approved: Boolean): String {
        screen()
        val ws = words.map { it.lowercase().trim() }.filter { it.isNotEmpty() }
        val hit = nodes.firstOrNull { n -> labelOf(n).lowercase().trim() in ws }
            ?: nodes.firstOrNull { n -> val l = labelOf(n).lowercase(); ws.any { l.contains(it) } }
            ?: return "nahi mila: " + words.joinToString("/")
        return clickNode(hit, approved)
    }

    fun hasText(words: List<String>): Boolean {
        screen()
        val ws = words.map { it.lowercase() }
        return nodes.any { n -> val l = labelOf(n).lowercase(); ws.any { l == it || l.contains(it) } }
    }

    fun waitPkg(part: String, ms: Long): Boolean {
        val t = System.currentTimeMillis()
        while (System.currentTimeMillis() - t < ms) {
            if (currentPkg().lowercase().contains(part)) return true
            Thread.sleep(150)
        }
        return false
    }

    fun typeFocused(txt: String, submit: Boolean): String {
        screen()
        val n = nodes.firstOrNull { it.isEditable && it.isFocused } ?: nodes.firstOrNull { it.isEditable } ?: return "koi text box nahi dikha"
        val i = nodes.indexOf(n)
        return act(JSONObject().put("a", "type").put("i", i).put("t", txt).put("submit", submit))
    }

    fun splitScreen(): Boolean = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)

    fun launchApp(name: String): String = openApp(name)

    private fun imeEnter(n: AccessibilityNodeInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= 30) n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) else false
    }

    private fun openApp(name: String): String {
        val pm = packageManager
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val want = name.trim().lowercase()
        if (want.isEmpty()) return "app naam khaali"
        val hit = pm.queryIntentActivities(q, 0).firstOrNull { it.loadLabel(pm).toString().lowercase().contains(want) }
            ?: return "app nahi mila: " + name
        val pkg = hit.activityInfo.packageName
        if (BLOCK_PKG.any { pkg.lowercase().contains(it) }) return "BLOCKED: payment/bank app nahi khol sakta"
        val i = pm.getLaunchIntentForPackage(pkg) ?: return "launch intent nahi mila"
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
        return "ok"
    }
}
