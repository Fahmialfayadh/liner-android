package com.hkamori.liner.android.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.hkamori.liner.android.net.LinerHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PoTokenWebViewWorker(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val mintCache = LinkedHashMap<String, Pair<String, Long>>()
    private val solvedNCache = LinkedHashMap<String, String>()
    private val signatureTimestamps = HashMap<String, Int>()
    private var tvSessionCache: Pair<String, Long>? = null

    private var webView: WebView? = null
    private var readyFuture: CompletableFuture<Void>? = null
    private var idleShutdownRunnable: Runnable? = null

    companion object {
        private const val BOTGUARD_PAGE = "https://www.youtube.com/robots.txt"
        private const val IDLE_SHUTDOWN_MS = 5 * 60_000L
        private const val TIMEOUT_SEC = 25L
        private val INTERPRETER_HOSTS = setOf("www.google.com", "www.gstatic.com")
    }

    private fun scheduleIdleShutdown() {
        idleShutdownRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (pending.isEmpty()) destroyWorker()
        }
        idleShutdownRunnable = r
        mainHandler.postDelayed(r, IDLE_SHUTDOWN_MS)
    }

    private fun destroyWorker() {
        mainHandler.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {
            }
            webView = null
            readyFuture = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureStarted(): CompletableFuture<Void> {
        readyFuture?.let { return it }
        val fut = CompletableFuture<Void>()
        readyFuture = fut

        mainHandler.post {
            try {
                val wv = WebView(context.applicationContext)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = true
                wv.addJavascriptInterface(Bridge(), "__linerPoTokenBridge")
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val req = request ?: return null
                        val uaOverride = req.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals("x-liner-user-agent", true) }
                            ?.value
                        if (uaOverride.isNullOrEmpty()) return null
                        return try {
                            val okReq = Request.Builder().url(req.url.toString())
                            for ((k, v) in req.requestHeaders) {
                                if (!k.equals("x-liner-user-agent", true) && !k.equals("user-agent", true)) {
                                    okReq.header(k, v)
                                }
                            }
                            okReq.header("User-Agent", uaOverride)
                            val res = LinerHttpClient.client.newCall(okReq.build()).execute()
                            val ct = res.header("content-type") ?: "text/html"
                            val mime = ct.substringBefore(";").trim()
                            val charset = if (ct.contains("charset=", true)) ct.substringAfter("charset=").substringBefore(";").trim() else "UTF-8"
                            val bytes = res.body?.bytes() ?: ByteArray(0)
                            res.close()
                            WebResourceResponse(mime, charset, ByteArrayInputStream(bytes))
                        } catch (_: Throwable) {
                            null
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url == BOTGUARD_PAGE) {
                            try {
                                val script = context.assets.open("potoken-worker.js").bufferedReader().use { it.readText() }
                                view?.evaluateJavascript(script, null)
                            } catch (e: Throwable) {
                                fut.completeExceptionally(e)
                            }
                        }
                    }
                }
                webView = wv
                wv.loadUrl(BOTGUARD_PAGE)
            } catch (e: Throwable) {
                fut.completeExceptionally(e)
            }
        }
        return fut
    }

    private fun invokeWorker(method: String, payloadJson: String): String {
        ensureStarted().get(TIMEOUT_SEC, TimeUnit.SECONDS)
        val id = nextId.getAndIncrement()
        val fut = CompletableFuture<String>()
        pending[id] = fut
        val escapedMethod = JSONObject.quote(method)
        val escapedPayload = JSONObject.quote(payloadJson)
        mainHandler.post {
            val wv = webView
            if (wv == null) {
                pending.remove(id)?.completeExceptionally(IllegalStateException("PoToken worker destroyed"))
            } else {
                wv.evaluateJavascript("window.__linerPoTokenRun && window.__linerPoTokenRun($id, $escapedMethod, $escapedPayload)", null)
            }
        }
        return try {
            fut.get(TIMEOUT_SEC, TimeUnit.SECONDS)
        } finally {
            pending.remove(id)
            scheduleIdleShutdown()
        }
    }

    fun call(method: String, payloadJson: String): String {
        return when (method) {
            "mint" -> {
                val id = JSONObject(payloadJson).optString("identifier")
                synchronized(mintCache) {
                    val hit = mintCache[id]
                    if (hit != null && System.currentTimeMillis() < hit.second) {
                        return JSONObject.quote(hit.first)
                    }
                }
                val raw = invokeWorker("mint", payloadJson)
                val obj = JSONObject(raw)
                val token = obj.optString("token")
                val exp = obj.optLong("expiresAt", System.currentTimeMillis() + 3600_000L)
                synchronized(mintCache) {
                    mintCache[id] = Pair(token, exp)
                    while (mintCache.size > 256) {
                        mintCache.remove(mintCache.keys.first())
                    }
                }
                JSONObject.quote(token)
            }
            "tv-session" -> {
                synchronized(this) {
                    val hit = tvSessionCache
                    if (hit != null && System.currentTimeMillis() < hit.second) {
                        return hit.first
                    }
                }
                val raw = invokeWorker("tv-session", "{}")
                val obj = JSONObject(raw)
                val exp = obj.optLong("expiresAt", System.currentTimeMillis() + 3600_000L)
                val sessionJson = obj.optJSONObject("session")?.toString() ?: raw
                synchronized(this) { tvSessionCache = Pair(sessionJson, exp) }
                sessionJson
            }
            "solve-n" -> {
                val payload = JSONObject(payloadJson)
                val playerId = payload.optString("playerId")
                val valuesArr = payload.optJSONArray("values") ?: JSONArray()
                val values = (0 until valuesArr.length()).map { valuesArr.getString(it) }
                val missing = synchronized(solvedNCache) {
                    values.filter { !solvedNCache.containsKey("$playerId:$it") }.distinct()
                }
                if (missing.isNotEmpty()) {
                    val req = JSONObject().put("playerId", playerId).put("values", JSONArray(missing)).toString()
                    val raw = invokeWorker("solve-n", req)
                    val res = JSONObject(raw)
                    val ts = res.optInt("signatureTimestamp", 0)
                    val solved = res.optJSONArray("values") ?: JSONArray()
                    synchronized(solvedNCache) {
                        signatureTimestamps[playerId] = ts
                        for (i in missing.indices) {
                            if (i < solved.length()) {
                                solvedNCache["$playerId:${missing[i]}"] = solved.getString(i)
                            }
                        }
                        while (solvedNCache.size > 1024) {
                            solvedNCache.remove(solvedNCache.keys.first())
                        }
                    }
                }
                synchronized(solvedNCache) {
                    val out = JSONArray()
                    for (v in values) out.put(solvedNCache["$playerId:$v"] ?: v)
                    JSONObject()
                        .put("signatureTimestamp", signatureTimestamps[playerId] ?: 0)
                        .put("values", out)
                        .toString()
                }
            }
            else -> invokeWorker(method, payloadJson)
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onReady() {
            readyFuture?.complete(null)
        }

        @JavascriptInterface
        fun onResult(id: Int, valueJson: String, error: String) {
            val fut = pending.remove(id) ?: return
            if (error.isNotEmpty()) {
                fut.completeExceptionally(RuntimeException(error))
            } else {
                fut.complete(valueJson.ifEmpty { "null" })
            }
        }

        @JavascriptInterface
        fun fetchInterpreterSync(url: String): String {
            return try {
                val uri = URI(url)
                if (uri.scheme != "https" || uri.host !in INTERPRETER_HOSTS) {
                    return JSONObject().put("ok", false).put("error", "interpreter host not allowed").toString()
                }
                val req = Request.Builder().url(url).get().build()
                LinerHttpClient.client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        return JSONObject().put("ok", false).put("error", "HTTP ${res.code}").toString()
                    }
                    JSONObject().put("ok", true).put("body", res.body?.string().orEmpty()).toString()
                }
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "download failed").toString()
            }
        }
    }
}
