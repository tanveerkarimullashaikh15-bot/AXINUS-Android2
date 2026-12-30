package com.axinus.ai

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Family safety: with the owner's consent, shares this phone's location with the family server. A permanent notification is shown; sharing can be stopped from it. */
class FamService : Service(), LocationListener {
    companion object { const val CH = "axinus_family" }
    private var lm: LocationManager? = null
    private var base = ""
    private var baseT = 0L
    private var lastPush = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val p = getSharedPreferences("axinus", MODE_PRIVATE)
        if (i?.action == "stop") {
            p.edit().putBoolean("fam_on", false).apply()
            stopForeground(true); stopSelf()
            return START_NOT_STICKY
        }
        p.edit().putBoolean("fam_on", true).apply()
        goForeground()
        startUpdates()
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "Family location sharing", NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 3, Intent(this, FamService::class.java).setAction("stop"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("AXINUS Family: location sharing is ON")
            .setContentText("Your family can see this phone's location. Tap Stop to turn it off.")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop sharing", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(11, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(11, n)
    }

    @SuppressLint("MissingPermission")
    private fun startUpdates() {
        val m = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm = m
        try { m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 20000L, 15f, this) } catch (e: Exception) { }
        try { m.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30000L, 30f, this) } catch (e: Exception) { }
        try {
            val l = m.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: m.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (l != null && System.currentTimeMillis() - l.time < 120000L && l.accuracy < 150f) push(l)
        } catch (e: Exception) { }
    }

    override fun onLocationChanged(l: Location) { push(l) }
    override fun onProviderEnabled(provider: String) { }
    override fun onProviderDisabled(provider: String) { }

    override fun onDestroy() {
        try { lm?.removeUpdates(this) } catch (e: Exception) { }
        super.onDestroy()
    }

    private fun resolve(code: String): String {
        if (base.isNotEmpty() && System.currentTimeMillis() - baseT < 600000L) return base
        try {
            val c = URL("https://ntfy.sh/" + code + "/json?poll=1&since=24h").openConnection() as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 8000
            val last = c.inputStream.bufferedReader().readLines().lastOrNull { Regex("trycloudflare|lhr\\.life|ngrok").containsMatchIn(it) }
            val m = if (last != null) Regex("https://[a-z0-9.-]+\\.(trycloudflare\\.com|lhr\\.life|ngrok[a-z-]*\\.(app|dev|io))").find(last) else null
            if (m != null) { base = m.value; baseT = System.currentTimeMillis() }
        } catch (e: Exception) { }
        return base
    }

    private var lastGood = 0L
    private fun push(l: Location) {
        val now = System.currentTimeMillis()
        if (l.accuracy <= 100f) lastGood = now
        else if (now - lastGood < 180000L || l.accuracy > 1500f) return
        if (now - lastPush < 15000L) return
        lastPush = now
        val p = getSharedPreferences("axinus", MODE_PRIVATE)
        val code = p.getString("fam_code", "") ?: ""
        val tok = p.getString("fam_token", "") ?: ""
        if (code.isEmpty() || tok.isEmpty()) return
        val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        Thread {
            try {
                var u = resolve(code)
                if (u.isEmpty()) return@Thread
                val h = URL(u.trimEnd('/') + "/fam/push").openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.connectTimeout = 10000; h.readTimeout = 15000; h.doOutput = true
                h.setRequestProperty("Content-Type", "application/json")
                val body = JSONObject().put("t", tok).put("lat", l.latitude).put("lon", l.longitude).put("acc", l.accuracy.toDouble()).put("spd", l.speed.toDouble()).put("bat", bat).put("ts", l.time)
                h.outputStream.use { it.write(body.toString().toByteArray()) }
                val rc = h.responseCode
                h.disconnect()
                if (rc >= 500) baseT = 0L
            } catch (e: Exception) { baseT = 0L }
        }.start()
    }
}
