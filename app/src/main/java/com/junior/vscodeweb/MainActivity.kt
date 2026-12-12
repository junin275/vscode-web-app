package com.junior.vscodeweb

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var bar: ProgressBar
    @Volatile private var loaded = false
    @Volatile private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    // Links externos (ex.: login OAuth do Codex): abre no navegador do sistema.
                    // O callback volta pra localhost (servidor segue rodando em background).
                    if (request.isForMainFrame && !url.startsWith(SERVER_URL)) {
                        openExternalUrl(url)
                        return true
                    }
                    return false
                }
            }
            webChromeClient = object : WebChromeClient() {
                // window.open() (login OAuth etc.): captura a URL e abre no navegador do sistema
                override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                    val nw = WebView(this@MainActivity)
                    nw.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, req: android.webkit.WebResourceRequest?): Boolean {
                            val u = req?.url?.toString() ?: return true
                            openExternalUrl(u)
                            v?.destroy()
                            return true
                        }
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    transport.webView = nw
                    resultMsg.sendToTarget()
                    return true
                }
            }
            visibility = View.INVISIBLE
        }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#1e1e1e"))
            setPadding(64, 64, 64, 64)
        }
        val title = TextView(this).apply {
            text = "VS Code Web"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        statusView = TextView(this).apply {
            text = ServerService.statusText
            textSize = 15f
            setTextColor(Color.parseColor("#9cdcfe"))
            gravity = Gravity.CENTER
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        overlay.addView(title)
        overlay.addView(statusView)
        overlay.addView(bar, LinearLayout.LayoutParams(-1, 10).apply { topMargin = 40 })
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Limpa cache do WebView quando o app atualiza (senao o HTML antigo fica preso)
        try {
            val vn = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
            if (prefs.getString("seen_version", "") != vn) {
                web.clearCache(true)
                prefs.edit().putString("seen_version", vn).apply()
            }
        } catch (e: Exception) { }

        enterFullscreen()
        maybeRequestStorage()
        startForegroundService(Intent(this, ServerService::class.java))

        Thread { pollUntilReady() }.start()
    }

    private fun pollUntilReady() {
        while (!destroyed && !loaded) {
            runOnUiThread {
                statusView.text = ServerService.statusText
                val p = ServerService.progressPct
                if (p >= 0) { bar.isIndeterminate = false; bar.progress = p } else { bar.isIndeterminate = true }
            }
            if (ServerService.ready || httpOk()) {
                runOnUiThread {
                    if (!loaded) {
                        loaded = true
                        overlay.visibility = View.GONE
                        web.visibility = View.VISIBLE
                        web.loadUrl(SERVER_URL)
                    }
                }
                return
            }
            Thread.sleep(1000)
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            web.loadUrl(url)
        }
    }

    private fun httpOk(): Boolean {
        return try {
            val c = (URL(SERVER_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000; readTimeout = 2000; instanceFollowRedirects = false
            }
            val code = c.responseCode
            c.disconnect()
            code in 200..399
        } catch (e: Exception) {
            false
        }
    }

    private fun maybeRequestStorage() {
        try {
            if (!Environment.isExternalStorageManager()) {
                val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
                if (!prefs.getBoolean("asked_storage", false)) {
                    prefs.edit().putBoolean("asked_storage", true).apply()
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null)))
                }
            }
        } catch (e: Exception) { }
    }

    private fun enterFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterFullscreen()
    }

    @Deprecated("deprecated")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else moveTaskToBack(true)
    }

    override fun onDestroy() {
        destroyed = true
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        const val SERVER_URL = "http://127.0.0.1:8080/"
    }
}
