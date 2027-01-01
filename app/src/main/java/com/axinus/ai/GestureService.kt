package com.axinus.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.KeyEvent
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Hand-gesture control. The FRONT camera is read on this phone only (nothing is saved or sent anywhere),
 * a visible notification stays while it runs, and it stops on screen-off, on the notification "Stop" button, or after 20 min without a gesture.
 * Gestures: index finger pointing UP = scroll up, pointing DOWN = scroll down (repeats while held), fist = back, open palm held ~2 s = pause/play, thumbs-up = like (YouTube).
 */
class GestureService : LifecycleService() {
    companion object {
        @Volatile var running = false
        private const val CH = "axinus_gesture"
        private const val MODEL_URL = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
    }

    private var landmarker: HandLandmarker? = null
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private var lastFrame = 0L
    private var lastFire = SystemClock.uptimeMillis()
    private var curPose = ""
    private var poseSince = 0L
    private var cool = 0L
    private var holdFired = false
    private var cand = ""
    private var candN = 0
    private val trail = ArrayList<Pair<Long, Float>>()
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { stopSelf() }
    }

    private fun err(m: String) { getSharedPreferences("axinus", MODE_PRIVATE).edit().putString("gest_err", m.take(140)).apply() }
    private fun toast(t: String) { main.post { Toast.makeText(applicationContext, t, Toast.LENGTH_SHORT).show() } }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        running = true
        goForeground()
        try { registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF)) } catch (e: Exception) { }
        toast("Gesture mode ON (model load ho raha hai)")
        exec.execute {
            val f = ensureModel()
            if (f == null) { toast("Gesture model download nahi hua (net check karo)"); main.post { stopSelf() }; return@execute }
            try {
                val bytes = f.readBytes()
                val bb = ByteBuffer.allocateDirect(bytes.size); bb.put(bytes); bb.rewind()
                val opts = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(bb).build())
                    .setRunningMode(RunningMode.VIDEO).setNumHands(1)
                    .setMinHandDetectionConfidence(0.5f).setMinHandPresenceConfidence(0.5f).setMinTrackingConfidence(0.5f).build()
                landmarker = HandLandmarker.createFromOptions(applicationContext, opts)
                main.post { startCamera() }
            } catch (e: Exception) { err("landmarker: " + (e.message ?: e.javaClass.simpleName)); toast("Gesture start fail: " + (e.message ?: "").take(60)); main.post { stopSelf() } }
        }
        return START_NOT_STICKY
    }

    private fun ensureModel(): File? {
        val f = File(filesDir, "hand_landmarker.task")
        if (f.exists() && f.length() > 1_000_000) return f
        return try {
            val c = URL(MODEL_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 40000
            c.inputStream.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            if (f.length() > 1_000_000) f else { f.delete(); null }
        } catch (e: Exception) { err("model download: " + (e.message ?: "")); f.delete(); null }
    }

    private var lastNote = 0L
    private fun note(text: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastNote < 800) return
        lastNote = now
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(9, buildNote(text)) } catch (e: Exception) { }
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "AXINUS gesture mode", NotificationManager.IMPORTANCE_LOW))
        }
        val n = buildNote("Front camera haath dekh raha hai (phone par hi, save/send nahi)")
        if (Build.VERSION.SDK_INT >= 29) startForeground(9, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) else startForeground(9, n)
    }

    private fun buildNote(text: String): android.app.Notification {
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 4, Intent(this, GestureService::class.java).setAction("stop"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("AXINUS gesture mode ON")
            .setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW).build()
        return n
    }

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            try {
                val p = fut.get(); provider = p
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                analysis.setAnalyzer(exec) { proxy -> try { onImage(proxy) } catch (e: Exception) { err("frame: " + (e.message ?: "")) } finally { proxy.close() } }
                p.unbindAll()
                p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                toast("Gesture ready: haath dikhao")
            } catch (e: Exception) { err("camera: " + (e.message ?: e.javaClass.simpleName)); toast("Camera start fail: " + (e.message ?: "").take(60)); stopSelf() }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onImage(proxy: ImageProxy) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFrame < 70) return
        lastFrame = now
        val lm = landmarker ?: return
        var bmp: Bitmap = proxy.toBitmap()
        val rot = proxy.imageInfo.rotationDegrees
        if (rot != 0) { val m = Matrix(); m.postRotate(rot.toFloat()); bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true) }
        val res = lm.detectForVideo(BitmapImageBuilder(bmp).build(), now)
        val hands = res.landmarks()
        onHand(if (hands.isEmpty()) null else hands[0], now)
        if (now - lastFire > 20 * 60 * 1000L) { toast("Gesture mode band (20 min koi gesture nahi)"); main.post { stopSelf() } }
    }

    private fun dist(a: NormalizedLandmark, b: NormalizedLandmark): Float {
        val dx = a.x() - b.x(); val dy = a.y() - b.y(); return sqrt(dx * dx + dy * dy)
    }
    private fun ext(l: List<NormalizedLandmark>, tip: Int, pip: Int): Boolean = dist(l[0], l[tip]) > dist(l[0], l[pip]) * 1.12f

    private fun onHand(l: List<NormalizedLandmark>?, now: Long) {
        if (l == null || l.size < 21) { curPose = ""; cand = ""; candN = 0; trail.clear(); note("Haath nahi dikh raha (frame me lao, roshni check karo)"); return }
        val n = listOf(Pair(8, 6), Pair(12, 10), Pair(16, 14), Pair(20, 18)).count { ext(l, it.first, it.second) }
        val thumbExt = dist(l[4], l[17]) > dist(l[3], l[17]) * 1.08f
        val sc = dist(l[0], l[9])   // palm length: makes every threshold independent of how far the hand is
        val thumbUp = n == 0 && thumbExt && (l[5].y() - l[4].y()) > 0.35f * sc
        val onlyIndex = ext(l, 8, 6) && !ext(l, 12, 10) && !ext(l, 16, 14) && !ext(l, 20, 18)
        val raw = when { n >= 4 -> "open"; thumbUp -> "thumb"; n == 0 && !thumbExt -> "fist"; onlyIndex -> "point"; else -> "other" }
        if (raw == cand) candN++ else { cand = raw; candN = 1 }
        val pose = if (candN >= 3) cand else curPose      // same sign for 3 frames (~0.2 s) before it counts: kills flicker
        if (pose.isEmpty()) return
        if (pose != curPose) { curPose = pose; poseSince = now; holdFired = false }
        note("Haath dikha: " + (when (pose) { "open" -> "khula haath"; "fist" -> "mutthi"; "point" -> "ek ungli"; "thumb" -> "thumbs-up"; else -> "koi sign nahi" }))
        val y = l[9].y()
        trail.add(Pair(now, y))
        while (trail.size > 1 && now - trail[0].first > 700) trail.removeAt(0)
        if (now < cool) return
        when (pose) {
            "open" -> {
                val mn = trail.minOf { it.second }; val mx = trail.maxOf { it.second }
                if (!holdFired && now - poseSince > 2000 && mx - mn < 0.06f) { holdFired = true; fire("pause") }
            }
            "point" -> {   // index finger only: pointing UP = scroll up, pointing DOWN = scroll down (repeats while held)
                val d = l[8].y() - l[5].y(); val fl = dist(l[5], l[8])
                if (now - poseSince > 350 && abs(d) > 0.6f * fl) fire(if (d < 0) "up" else "down")
            }
            "fist" -> if (!holdFired && now - poseSince > 700) { holdFired = true; fire("back") }
            "thumb" -> if (!holdFired && now - poseSince > 600) { holdFired = true; fire("like") }
        }
    }

    private fun fire(g: String) {
        val now = SystemClock.uptimeMillis()
        cool = now + (if (g == "up" || g == "down") 1200L else 2500L); lastFire = now
        main.post {
            try {
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)) else v.vibrate(40)
            } catch (e: Exception) { }
            val a = AxAccess.inst
            when (g) {
                "up", "down" -> a?.act(JSONObject().put("a", "scroll").put("d", g))
                "back" -> a?.act(JSONObject().put("a", "back"))
                "pause" -> {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                }
                "like" -> a?.clickText(listOf("like this video"), false)
            }
            if (a == null && g != "pause") toast("Accessibility ON nahi hai")
        }
    }

    override fun onDestroy() {
        running = false
        try { unregisterReceiver(screenOff) } catch (e: Exception) { }
        try { provider?.unbindAll() } catch (e: Exception) { }
        try { landmarker?.close() } catch (e: Exception) { }
        try { exec.shutdown() } catch (e: Exception) { }
        super.onDestroy()
    }
}
