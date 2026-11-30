package com.axinus.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.content.pm.PackageManager
import android.provider.Settings
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.webkit.JavascriptInterface
import android.widget.Toast
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var fileCb: ValueCallback<Array<Uri>>? = null

    private val micLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private var pendingWake = false
    private var offline = false

    companion object { @Volatile var inst: MainActivity? = null }

    /** wake word while app is alive: start voice WITHOUT bringing the app to front */
    fun wakeInBackground() { runOnUiThread { try { web.evaluateJavascript("var b=document.getElementById('bgo');if(b&&document.body.dataset.m!=='live')b.click();", null) } catch (e: Exception) { } } }

    private fun fireVoice(delay: Long) {
        Handler(Looper.getMainLooper()).postDelayed({
            web.evaluateJavascript("var b=document.getElementById('bgo');if(b)b.click();", null)
        }, delay)
    }

    override fun onResume() {
        super.onResume()
        if (offline) { offline = false; retried = false; resolveAndLoad(false) }
    }

    override fun onDestroy() {
        if (inst === this) inst = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra("wake", false) == true) fireVoice(300)
    }

    private fun showOffline() {
        offline = true
        val h = "<html><body style='background:#000;color:#ece9e3;font-family:sans-serif;text-align:center;padding:60px 24px'><h2 style='font-weight:500'>AXINUS server offline</h2><p style='color:#a39e96;line-height:1.6'>Colab runtime band ho gaya hai.<br>Colab me loader cell chalao. App khud naya URL utha lega.</p><p><a href='javascript:AXAND.retry()' style='display:inline-block;margin-top:18px;padding:12px 26px;border-radius:24px;background:#ece9e3;color:#000;text-decoration:none'>Retry</a></p><p style='margin-top:30px'><a href='javascript:AXAND.setup()' style='color:#a39e96'>Change code / URL</a></p></body></html>"
        web.loadDataWithBaseURL("https://axinus.local/", h, "text/html", "utf-8", null)
    }

    inner class Bridge {
        @JavascriptInterface
        fun retry() { runOnUiThread { offline = false; retried = false; resolveAndLoad(false) } }

        @JavascriptInterface
        fun setup() { runOnUiThread { askUrl() } }

        @JavascriptInterface
        fun wakeOn(): Boolean = WakeService.inst?.listening == true

        @JavascriptInterface
        fun keepAlive() {
            runOnUiThread {
                if (WakeService.inst == null && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, WakeService::class.java)) } catch (e: Exception) { }
                }
            }
        }

        @JavascriptInterface
        fun voiceOff() {
            WakeService.inst?.startListening()
        }

        @JavascriptInterface
        fun wakeSetup() {
            runOnUiThread {
                val pr = getSharedPreferences("axinus", MODE_PRIVATE)
                if (WakeService.inst?.listening == true) {
                    stopService(Intent(this@MainActivity, WakeService::class.java))
                    return@runOnUiThread
                }
                val err = pr.getString("wake_err", "") ?: ""
                if (err.isNotEmpty()) Toast.makeText(this@MainActivity, "Last wake error: $err", Toast.LENGTH_LONG).show()
                pr.edit().remove("wake_err").apply()
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    val pg = pr.getString("wake_prog", "") ?: ""
                    Toast.makeText(this@MainActivity, if (pg.isNotEmpty()) "Wake word: $pg" else "Wake word start ho raha hai (pehli baar ~40MB download, status dobara tap karke dekho)", Toast.LENGTH_LONG).show()
                    ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, WakeService::class.java))
                }
            }
        }

        @JavascriptInterface
        fun setPin(pin: String) {
            getSharedPreferences("axinus", MODE_PRIVATE).edit().putString("pin", pin).apply()
        }

        @JavascriptInterface
        fun autoReplyOn(): Boolean = CallMsg.prefs(this@MainActivity).getBoolean("autoreply", false)

        @JavascriptInterface
        fun setAutoReply(on: Boolean, text: String) {
            CallMsg.prefs(this@MainActivity).edit().putBoolean("autoreply", on).putString("ar_text", text).apply()
            if (on) runOnUiThread {
                val need = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS).filter { ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED }
                if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 22)
            }
        }

        @JavascriptInterface
        fun accessEnabled(): Boolean = AxAccess.inst != null

        @JavascriptInterface
        fun openAccessSettings() {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        @JavascriptInterface
        fun sync(json: String) {
            TaskScheduler.sync(this@MainActivity, json)
        }
    }

    private val fileLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            fileCb?.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)
            )
            fileCb = null
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        val need = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG).filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 21)
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        web.addJavascriptInterface(Bridge(), "AXAND")
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView?, req: WebResourceRequest?, err: WebResourceError?) {
                if (req?.isForMainFrame == true) resolveAndLoad(true)
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                if (url != null && url.startsWith("http") && !url.contains("axinus.local")) {
                    view?.evaluateJavascript("(document.title||'')") { r ->
                        val t = r ?: ""
                        if (t.contains("Cloudflare") || t.contains("Error 10") || t.contains("Error 5")) {
                            if (!retried) { retried = true; resolveAndLoad(false) } else showOffline()
                        } else retried = false
                    }
                }
                if (pendingWake) { pendingWake = false; fireVoice(1500) }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { request.grant(request.resources) }
            }

            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: WebChromeClient.FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = callback
                return try {
                    fileLauncher.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCb = null
                    false
                }
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val saved = getSharedPreferences("axinus", MODE_PRIVATE).getString("url", "") ?: ""
        inst = this
        val code = getSharedPreferences("axinus", MODE_PRIVATE).getString("code", "") ?: ""
        if (intent?.getBooleanExtra("wake", false) == true) pendingWake = true
        if (saved.startsWith("http") || code.isNotEmpty()) resolveAndLoad(false) else askUrl()
    }

    private var retried = false
    /** Auto URL: server publishes its fresh tunnel URL to ntfy topic = code. Falls back to saved URL. */
    private fun resolveAndLoad(isError: Boolean) {
        val prefs = getSharedPreferences("axinus", MODE_PRIVATE)
        val code = prefs.getString("code", "") ?: ""
        val saved = prefs.getString("url", "") ?: ""
        if (isError) { if (retried) { runOnUiThread { showOffline() }; return }; retried = true }
        Thread {
            var u = ""
            if (code.isNotEmpty()) {
                try {
                    val c = java.net.URL("https://ntfy.sh/" + code + "/json?poll=1&since=24h").openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 6000; c.readTimeout = 8000
                    val last = c.inputStream.bufferedReader().readLines().lastOrNull { it.contains("trycloudflare") }
                    if (last != null) {
                        val m = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com").find(last)
                        if (m != null) u = m.value
                    }
                } catch (e: Exception) { }
            }
            if (u.isEmpty()) u = saved
            runOnUiThread {
                if (u.startsWith("http")) {
                    prefs.edit().putString("url", u).apply()
                    web.loadUrl(u)
                } else askUrl()
            }
        }.start()
    }

    private fun askUrl() {
        val prefs = getSharedPreferences("axinus", MODE_PRIVATE)
        val input = EditText(this)
        input.hint = "AXINUS code (auto) ya https://... URL"
        input.setText(prefs.getString("code", "") ?: prefs.getString("url", "https://"))
        AlertDialog.Builder(this)
            .setTitle("AXINUS code ya server URL")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Open") { _, _ ->
                val u = input.text.toString().trim()
                if (u.startsWith("http")) prefs.edit().putString("url", u).remove("code").apply()
                else prefs.edit().putString("code", u).apply()
                retried = false
                resolveAndLoad(false)
            }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
