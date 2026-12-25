package com.hkamori.liner.android.bridge

import android.os.Build
import android.webkit.JavascriptInterface
import com.hkamori.liner.android.net.LinerHttpClient
import com.hkamori.liner.android.net.LinerLoopbackProxy
import com.hkamori.liner.android.storage.LinerAuthStore
import org.json.JSONObject

class LinerSyncJsInterface(
    private val proxy: LinerLoopbackProxy,
    private val authStore: LinerAuthStore,
    private val appVersion: String,
    private val takePendingDeeplink: () -> String,
) {
    @JavascriptInterface
    fun getProxyConfigSync(): String {
        return JSONObject()
            .put("port", proxy.port)
            .put("token", proxy.getToken())
            .toString()
    }

    @JavascriptInterface
    fun getAuthSessionSync(): String = authStore.getSessionJson(false)

    @JavascriptInterface
    fun getYoutubeAuthSessionSync(): String = authStore.getSessionJson(true)

    @JavascriptInterface
    fun getAppVersionSync(): String = appVersion

    @JavascriptInterface
    fun getDeviceModelSync(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    @JavascriptInterface
    fun setEdgeKeySync(key: String) {
        LinerHttpClient.setEdgeKey(key.ifBlank { null })
    }

    @JavascriptInterface
    fun takePendingDeeplinkSync(): String = takePendingDeeplink()

    @JavascriptInterface
    fun resolveLocalMediaUrlSync(rawUrl: String): String {
        if (!rawUrl.startsWith("liner-local://")) return rawUrl
        val without = rawUrl.removePrefix("liner-local://")
        val slash = without.indexOf('/')
        if (slash <= 0) return rawUrl
        val bucket = without.substring(0, slash)
        val id = without.substring(slash + 1)
        return "http://127.0.0.1:${proxy.port}/__local/$bucket/$id?t=${proxy.getToken()}"
    }
}
