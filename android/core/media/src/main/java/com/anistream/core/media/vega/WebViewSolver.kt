package com.anistream.core.media.vega

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * openWebView for the Android/TV runtime: opens a url in an offscreen WebView so Cloudflare's JS challenge runs in a real
 * browser (a bare fetch gets "Just a moment…") and NetMirror's `userver` ad-visit registers. Returns the vega-app
 * openWebView result as JSON ({data,cookies,cookieMap,userAgent,url}). Runs on the main thread; the WebView is always
 * destroyed. ponytail: one solve at a time is plenty (a mirror unlock runs ~once per 12 h).
 */
object WebViewSolver {
    private val JUST_A_MOMENT = Regex("just a moment|checking your browser|attention required", RegexOption.IGNORE_CASE)

    private fun cookieMap(cookies: String) =
        cookies.split(";").mapNotNull { val i = it.indexOf('='); if (i > 0) it.substring(0, i).trim() to it.substring(i + 1).trim() else null }

    private fun result(url: String, cookies: String, data: String, ua: String?) = buildJsonObject {
        put("data", data); put("cookies", cookies); put("userAgent", ua.orEmpty()); put("url", url)
        put("cookieMap", buildJsonObject { cookieMap(cookies).forEach { (k, v) -> put(k, v) } })
    }.toString()

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solve(context: Context, url: String, optionsJson: String): String = withContext(Dispatchers.Main) {
        val opts = runCatching { Json.parseToJsonElement(optionsJson).jsonObject }.getOrNull()
        val waitForCookie = opts?.get("waitForCookie")?.jsonPrimitive?.contentOrNull
        val timeoutMs = opts?.get("timeoutMs")?.jsonPrimitive?.longOrNull ?: 25000L
        val done = CompletableDeferred<String>()
        val web = WebView(context)
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        var harvesting = false
        fun harvest(view: WebView) {
            if (harvesting || done.isCompleted) return
            harvesting = true
            val finalUrl = view.url ?: url
            val jar = cookies.getCookie(finalUrl) ?: ""
            view.evaluateJavascript("document.documentElement.outerHTML") { html ->
                val data = runCatching { Json.parseToJsonElement(html).jsonPrimitive.content }.getOrDefault("")
                done.complete(result(finalUrl, jar, data, view.settings.userAgentString))
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, finishedUrl: String) {
                // Cloudflare reloads the same url a few times before it clears; recheck a moment after each load settles.
                view.postDelayed({
                    if (done.isCompleted) return@postDelayed
                    if (waitForCookie != null) {
                        if ((cookies.getCookie(view.url ?: finishedUrl) ?: "").contains("$waitForCookie=")) harvest(view)
                    } else {
                        view.evaluateJavascript("document.title") { t -> if (!JUST_A_MOMENT.containsMatchIn(t ?: "")) harvest(view) }
                    }
                }, 2500)
            }
        }
        web.loadUrl(url)
        // On timeout still hand back the cookies we have: the ad-visit may already have registered server-side.
        val out = withTimeoutOrNull(timeoutMs + 8000) { done.await() }
            ?: result(web.url ?: url, cookies.getCookie(web.url ?: url) ?: "", "", web.settings.userAgentString)
        cookies.flush()
        web.stopLoading()
        web.destroy()
        out
    }
}
