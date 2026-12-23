package com.xdown.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import java.io.File

class LoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        val root = findViewById<LinearLayout>(R.id.loginRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView = findViewById(R.id.webView)
        val btnSave = findViewById<MaterialButton>(R.id.btnSaveCookies)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }
        }

        webView.loadUrl("https://x.com/i/flow/login")

        btnSave.setOnClickListener {
            exportWebViewCookies()
        }
    }

    private fun exportWebViewCookies() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val rawX = cookieManager.getCookie("https://x.com") ?: ""
        val rawTwitter = cookieManager.getCookie("https://twitter.com") ?: ""

        val cookieMap = linkedMapOf<String, String>()
        listOf(rawTwitter, rawX).forEach { header ->
            header.split(";").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = pair.substring(0, idx).trim()
                    val value = pair.substring(idx + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        cookieMap[key] = value
                    }
                }
            }
        }

        if (!cookieMap.containsKey("auth_token")) {
            Toast.makeText(
                this,
                "Belum terdeteksi login (auth_token kosong). Selesaikan login di X dulu ya!",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val sb = StringBuilder()
        sb.append("# Netscape HTTP Cookie File\n")
        sb.append("# Generated locally by XDownloader\n\n")

        val expiry = "2147483647"
        listOf(".x.com", ".twitter.com").forEach { domain ->
            cookieMap.forEach { (name, value) ->
                sb.append("$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value\n")
            }
        }

        val cookieFile = File(filesDir, "cookies.txt")
        cookieFile.writeText(sb.toString())

        Toast.makeText(this, "Cookies X berhasil disimpan (${cookieMap.size} item)!", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }
}
