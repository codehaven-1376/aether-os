package com.aetheros.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * OPTIONAL, MANUAL-ONLY WebView for swarm provider web login/inspection.
 *
 * AETHER-OS never automates this page: no JavaScript bridge is installed, no
 * credentials are read, filled, or scraped, and no CAPTCHA is bypassed. The
 * primary swarm route is the official API with a user-supplied key. Automating
 * a logged-in provider account in a WebView risks account restriction, which
 * is why this screen is manual and clearly labelled.
 */
class WebViewActivity : ComponentActivity() {

    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val banner = TextView(this).apply {
            text = "Manual only - not automated"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(120, 70, 0))
            textSize = 13f
            val pad = (12 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val view = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            webViewClient = WebViewClient()
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Deliberately no addJavascriptInterface: nothing bridges into the page.
        }
        webView = view

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                banner,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(view)
        }
        setContentView(root)

        val url = intent?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_URL
        view.loadUrl(url)
    }

    override fun onDestroy() {
        webView?.let {
            it.stopLoading()
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val DEFAULT_URL = "https://chatgpt.com"
    }
}
