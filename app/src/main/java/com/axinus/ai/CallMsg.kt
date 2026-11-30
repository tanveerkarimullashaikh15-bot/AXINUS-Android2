package com.axinus.ai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Missed-call assistant: unanswered call -> one SMS to the caller; caller's reply -> server inbox ("Messages for Sir"). */
object CallMsg {
    const val DEF = "Hello, Tanveer sir abhi busy hain. Aap apna message yahin SMS me likh dijiye, main unhe bata dunga. - AXINUS (Tanveer's assistant)"
    @Volatile var ringing = false
    @Volatile var answered = false
    @Volatile var number = ""

    fun prefs(c: Context) = c.getSharedPreferences("axinus", Context.MODE_PRIVATE)
    fun digits(n: String) = n.filter { it.isDigit() }.takeLast(10)

    fun contactName(c: Context, num: String): String {
        return try {
            val u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num))
            c.contentResolver.query(u, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else "" } ?: ""
        } catch (e: Exception) { "" }
    }

    fun post(c: Context, num: String, text: String) {
        Thread {
            try {
                val p = prefs(c)
                val base = p.getString("url", "") ?: ""
                val pin = p.getString("pin", "") ?: ""
                if (!base.startsWith("http") || pin.isEmpty()) return@Thread
                val h = URL(base.trimEnd('/') + "/api/inbox_add").openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.connectTimeout = 10000; h.readTimeout = 20000; h.doOutput = true
                h.setRequestProperty("Content-Type", "application/json"); h.setRequestProperty("X-Pin", pin)
                val args = JSONArray().put(num).put(text).put("sms").put(contactName(c, num))
                h.outputStream.use { it.write(JSONObject().put("args", args).toString().toByteArray()) }
                h.responseCode
                h.disconnect()
            } catch (e: Exception) { }
        }.start()
    }
}

class CallWatch : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val st = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        when (st) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                CallMsg.ringing = true; CallMsg.answered = false
                val n = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                if (!n.isNullOrEmpty()) CallMsg.number = n
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> { if (CallMsg.ringing) CallMsg.answered = true }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                val missed = CallMsg.ringing && !CallMsg.answered
                val n = CallMsg.number
                CallMsg.ringing = false; CallMsg.answered = false; CallMsg.number = ""
                val p = CallMsg.prefs(c)
                if (!missed || n.length < 10 || !p.getBoolean("autoreply", false)) return
                val d = CallMsg.digits(n)
                val last = p.getLong("ar_" + d, 0L)
                if (System.currentTimeMillis() - last < 6 * 3600 * 1000L) return
                try {
                    val txt = p.getString("ar_text", null)?.takeIf { it.isNotBlank() } ?: CallMsg.DEF
                    val sm = SmsManager.getDefault()
                    sm.sendMultipartTextMessage(n, null, sm.divideMessage(txt), null, null)
                    p.edit().putLong("ar_" + d, System.currentTimeMillis()).putLong("pend_" + d, System.currentTimeMillis()).apply()
                } catch (e: Exception) { }
            }
        }
    }
}

class SmsWatch : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val p = CallMsg.prefs(c)
        if (!p.getBoolean("autoreply", false)) return
        val ms = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        val from = ms.firstOrNull()?.originatingAddress ?: return
        val d = CallMsg.digits(from)
        val t = p.getLong("pend_" + d, 0L)
        if (t == 0L || System.currentTimeMillis() - t > 3 * 3600 * 1000L) return
        val body = ms.joinToString("") { it.messageBody ?: "" }
        if (body.isNotBlank()) CallMsg.post(c, from, body)
    }
}
