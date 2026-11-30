package com.axinus.ai

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.RemoteInput
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/** Notification reader (user must enable Notification access once). Keeps the last notifications in memory only. */
class NotifWatch : NotificationListenerService() {
    companion object {
        @Volatile var inst: NotifWatch? = null
        val items = ArrayList<StatusBarNotification>()
    }
    override fun onListenerConnected() { inst = this }
    override fun onListenerDisconnected() { if (inst === this) inst = null }
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName) return
        val f = n.notification.flags
        if (f and Notification.FLAG_ONGOING_EVENT != 0 || f and Notification.FLAG_GROUP_SUMMARY != 0) return
        synchronized(items) {
            items.removeAll { it.key == n.key }
            items.add(n)
            while (items.size > 60) items.removeAt(0)
        }
    }
}

object SysTools {
    @Volatile var data = ""
    private var pendKey = ""
    private var pendText = ""
    private var torchOn = false
    private val SECRET = Regex("(?i)(otp|one.time|verification code|passcode|password|\\b\\d{6}\\b)")

    private fun label(s: Context, pkg: String): String = try {
        s.packageManager.getApplicationLabel(s.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    private fun hasReply(n: StatusBarNotification): Boolean {
        val acts = n.notification.actions ?: return false
        return acts.any { a -> a.remoteInputs != null && a.remoteInputs.isNotEmpty() }
    }

    fun run(s: AxAccess, k: String, r: JSONObject): String? {
        val q = r.optString("q")
        data = ""
        return when (k) {
            "sys" -> {
                val a = when (q) {
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    "screenshot" -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
                    "lock" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                    "power" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> -1
                }
                if (a < 0) "Not completed: '$q' samajh nahi aaya."
                else if (s.performGlobalAction(a)) "Done: $q ho gaya." else "Not completed: $q nahi ho paya."
            }
            "volume" -> {
                val am = s.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val st = AudioManager.STREAM_MUSIC
                val num = q.filter { it.isDigit() }.toIntOrNull()
                when {
                    q == "up" -> am.adjustStreamVolume(st, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    q == "down" -> am.adjustStreamVolume(st, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    q == "mute" -> am.setStreamVolume(st, 0, AudioManager.FLAG_SHOW_UI)
                    q == "max" -> am.setStreamVolume(st, am.getStreamMaxVolume(st), AudioManager.FLAG_SHOW_UI)
                    num != null -> am.setStreamVolume(st, (num.coerceIn(0, 100) * am.getStreamMaxVolume(st) / 100), AudioManager.FLAG_SHOW_UI)
                    else -> return "Not completed: volume '$q' samajh nahi aaya."
                }
                "Done: volume $q kar diya."
            }
            "brightness" -> {
                if (!Settings.System.canWrite(s)) {
                    try { s.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:" + s.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
                    return "Not completed: 'Modify system settings' allow nahi hai. Settings khuli hai, AXINUS ko allow karke dobara bolo."
                }
                val pct = q.filter { it.isDigit() }.toIntOrNull() ?: return "Not completed: brightness percent batao (0-100)."
                Settings.System.putInt(s.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                Settings.System.putInt(s.contentResolver, Settings.System.SCREEN_BRIGHTNESS, pct.coerceIn(1, 100) * 255 / 100)
                "Done: brightness $pct% kar di."
            }
            "open_url" -> {
                if (!(q.startsWith("https://") || q.startsWith("http://") || q.startsWith("geo:") || q.startsWith("google.navigation:"))) return "Not completed: sirf http/https/geo link allowed."
                try { s.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(q)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); Thread.sleep(1200); "Done: link khul gaya." }
                catch (e: Exception) { "Not completed: link nahi khula." }
            }
            "torch" -> {
                val on = q != "off"
                val cm = s.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                try { cm.setTorchMode(cm.cameraIdList[0], on); torchOn = on; "Done: torch " + (if (on) "ON" else "OFF") }
                catch (e: Exception) { "Not completed: torch nahi chala (" + (e.message ?: "").take(40) + ")" }
            }
            "toggle" -> {
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                Thread.sleep(1000)
                val x = s.clickText(listOf(q), false)
                Thread.sleep(400)
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                if (x == "ok") "Done: Quick Settings me '$q' tile dabaya." else "Not completed: '$q' tile nahi mila ($x)."
            }
            "clip_get" -> {
                val cm = s.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.coerceToText(s)?.toString() ?: ""
                if (t.isEmpty()) "Not completed: clipboard khali hai." else { data = t.take(4000); "Done: clipboard padh liya." }
            }
            "clip_set" -> {
                val cm = s.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ax", r.optString("text")))
                "Done: clipboard me copy ho gaya."
            }
            "notifs" -> {
                if (NotifWatch.inst == null) {
                    try { s.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
                    return "Not completed: Notification access ON nahi hai. Settings kholi hai, AXINUS ko allow karo."
                }
                val arr = JSONArray()
                synchronized(NotifWatch.items) {
                    for (n in NotifWatch.items.takeLast(40).reversed()) {
                        val app = label(s, n.packageName)
                        if (q.isNotEmpty() && !app.contains(q, true) && !n.packageName.contains(q, true)) continue
                        val ex = n.notification.extras
                        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
                        var text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
                        if (SECRET.containsMatchIn(title + " " + text)) text = "[hidden: OTP/sensitive]"
                        arr.put(JSONObject().put("app", app).put("title", title.take(60)).put("text", text.take(240)).put("age_min", (System.currentTimeMillis() - n.postTime) / 60000).put("reply", if (hasReply(n)) 1 else 0))
                    }
                }
                data = arr.toString()
                "Done: ${arr.length()} notifications mili."
            }
            "notif_reply" -> {
                val app = q
                var found: StatusBarNotification? = null
                synchronized(NotifWatch.items) {
                    found = NotifWatch.items.lastOrNull { (label(s, it.packageName).contains(app, true) || it.packageName.contains(app, true)) && hasReply(it) }
                }
                val n = found ?: return "Not completed: '$app' ki koi reply-able notification nahi mili (pehle us chat se message aana chahiye)."
                pendKey = n.key; pendText = r.optString("text")
                val who = n.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: app
                "Done: $who ko reply tayyar: '${pendText.take(80)}'. Bhejne ke liye 'haan, bhej do' boliye, cancel ke liye 'nahi'."
            }
            else -> null
        }
    }

    fun sendReply(s: Context): String {
        val key = pendKey; val txt = pendText
        pendKey = ""; pendText = ""
        if (key.isEmpty()) return "Not completed: koi pending reply nahi hai."
        val n = synchronized(NotifWatch.items) { NotifWatch.items.firstOrNull { it.key == key } } ?: return "Not completed: notification ab nahi mili."
        for (a in n.notification.actions ?: emptyArray()) {
            val ris = a.remoteInputs
            if (ris != null && ris.isNotEmpty()) {
                val i = Intent()
                val b = Bundle()
                for (ri in ris) b.putCharSequence(ri.resultKey, txt)
                RemoteInput.addResultsToIntent(ris, i, b)
                return try { a.actionIntent.send(s, 0, i); "Done: reply bhej diya." } catch (e: Exception) { "Not completed: " + (e.message ?: "").take(60) }
            }
        }
        return "Not completed: is notification me reply option nahi hai."
    }
}
