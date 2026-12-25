package com.hkamori.liner.android.plugins

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.activity.result.ActivityResult
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.hkamori.liner.android.MainActivity
import com.hkamori.liner.android.net.LinerHttpClient
import com.hkamori.liner.android.storage.LinerMediaStores
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.Executors

@CapacitorPlugin(name = "LinerStorage")
class LinerStoragePlugin : Plugin() {
    private val ioPool = Executors.newCachedThreadPool()

    private fun authStore() = (activity as? MainActivity)?.authStore

    @PluginMethod
    fun setAuthSession(call: PluginCall) {
        val store = authStore() ?: run {
            call.reject("Activity unavailable")
            return
        }
        val raw = call.getString("sessionJson")
        val stored = store.setSessionJson(raw, false)
        call.resolve(JSObject().put("sessionJson", stored))
    }

    @PluginMethod
    fun refreshAuthSession(call: PluginCall) {
        val store = authStore() ?: run {
            call.reject("Activity unavailable")
            return
        }
        val baseUrl = call.getString("apiBaseUrl").orEmpty()
        val refreshToken = call.getString("refreshToken")
        ioPool.execute {
            try {
                val resultJson = store.refresh(baseUrl, refreshToken)
                call.resolve(JSObject().put("resultJson", resultJson))
            } catch (t: Throwable) {
                call.reject(t.message ?: "Refresh failed")
            }
        }
    }

    @PluginMethod
    fun setYoutubeAuthSession(call: PluginCall) {
        val store = authStore() ?: run {
            call.reject("Activity unavailable")
            return
        }
        val raw = call.getString("sessionJson")
        val stored = store.setSessionJson(raw, true)
        call.resolve(JSObject().put("sessionJson", stored))
    }

    @PluginMethod
    fun fetchCover(call: PluginCall) {
        val url = call.getString("url").orEmpty()
        if (url.isEmpty()) {
            call.resolve(JSObject().put("dataUrl", null))
            return
        }
        ioPool.execute {
            try {
                val req = Request.Builder().url(url).get().build()
                LinerHttpClient.client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        call.resolve(JSObject().put("dataUrl", null))
                        return@execute
                    }
                    val bytes = res.body?.bytes() ?: ByteArray(0)
                    val mime = (res.header("content-type") ?: "image/jpeg").substringBefore(";").trim()
                    if (bytes.isEmpty()) {
                        call.resolve(JSObject().put("dataUrl", null))
                        return@execute
                    }
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    call.resolve(JSObject().put("dataUrl", "data:$mime;base64,$b64"))
                }
            } catch (_: Throwable) {
                call.resolve(JSObject().put("dataUrl", null))
            }
        }
    }

    @PluginMethod
    fun putAudioCache(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        val base64 = call.getString("base64").orEmpty()
        val mimeType = call.getString("mimeType") ?: "audio/webm"
        ioPool.execute {
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val (key, size, ok) = LinerMediaStores.audioCache(context).put(trackId, bytes, mimeType)
                call.resolve(JSObject().put("key", key).put("byteSize", size).put("ok", ok))
            } catch (_: Throwable) {
                call.resolve(JSObject().put("key", "").put("byteSize", 0).put("ok", false))
            }
        }
    }

    @PluginMethod
    fun putAudioCacheFromUrl(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        val url = call.getString("url").orEmpty()
        val mimeType = call.getString("mimeType") ?: ""
        ioPool.execute {
            try {
                val uri = URI(url)
                val reqBuilder = Request.Builder().url(url).get()
                LinerHttpClient.applyOutboundHeaders(reqBuilder, url, uri.host ?: "", emptyMap())
                LinerHttpClient.client.newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) {
                        call.resolve(JSObject().put("key", "").put("byteSize", 0).put("ok", false))
                        return@execute
                    }
                    val bytes = res.body?.bytes() ?: ByteArray(0)
                    val resolvedMime = mimeType.ifEmpty { res.header("content-type") ?: "audio/webm" }
                    val (key, size, ok) = LinerMediaStores.audioCache(context).put(trackId, bytes, resolvedMime)
                    call.resolve(JSObject().put("key", key).put("byteSize", size).put("ok", ok))
                }
            } catch (_: Throwable) {
                call.resolve(JSObject().put("key", "").put("byteSize", 0).put("ok", false))
            }
        }
    }

    @PluginMethod
    fun hasAudioCache(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        ioPool.execute {
            val (exists, size, key) = LinerMediaStores.audioCache(context).has(trackId)
            call.resolve(JSObject().put("exists", exists).put("byteSize", size).put("key", key))
        }
    }

    @PluginMethod
    fun deleteAudioCache(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        ioPool.execute {
            val ok = LinerMediaStores.audioCache(context).delete(trackId)
            call.resolve(JSObject().put("ok", ok))
        }
    }

    @PluginMethod
    fun clearAudioCache(call: PluginCall) {
        ioPool.execute {
            val ok = LinerMediaStores.audioCache(context).clear()
            call.resolve(JSObject().put("ok", ok))
        }
    }

    @PluginMethod
    fun getAudioCacheStats(call: PluginCall) {
        ioPool.execute {
            val store = LinerMediaStores.audioCache(context)
            val (bytes, count) = store.stats()
            call.resolve(JSObject().put("totalBytes", bytes).put("count", count).put("path", store.getPath()))
        }
    }

    private fun dirSize(f: File?, depth: Int = 0): Long {
        if (f == null || depth > 8) return 0L
        return try {
            if (!f.exists()) return 0L
            if (f.isFile) return f.length()
            f.listFiles()?.sumOf { dirSize(it, depth + 1) } ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    @PluginMethod
    fun getCacheStats(call: PluginCall) {
        ioPool.execute {
            val (audioBytes, _) = LinerMediaStores.audioCache(context).stats()
            val httpBytes = dirSize(context.cacheDir)
            call.resolve(
                JSObject()
                    .put("cacheSize", audioBytes + httpBytes)
                    .put("httpCacheSize", httpBytes)
                    .put("codeCacheSize", dirSize(context.codeCacheDir))
                    .put("serviceWorkerSize", 0)
                    .put("indexedDbSize", 0)
                    .put("localStorageSize", 0)
                    .put("blobStorageSize", audioBytes)
                    .put("cachePath", context.filesDir.absolutePath),
            )
        }
    }

    @PluginMethod
    fun clearCoversCache(call: PluginCall) {
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun clearHttpCache(call: PluginCall) {
        val act = activity ?: run {
            call.resolve(JSObject().put("ok", false))
            return
        }
        act.runOnUiThread {
            try { bridge.webView.clearCache(true) } catch (_: Throwable) {}
            call.resolve(JSObject().put("ok", true))
        }
    }

    @PluginMethod
    fun localTracksList(call: PluginCall) {
        ioPool.execute {
            call.resolve(JSObject().put("json", LinerMediaStores.localTracks(context).listJson()))
        }
    }

    @PluginMethod
    fun localTracksPick(call: PluginCall) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(call, intent, "handleLocalTracksPicked")
    }

    @ActivityCallback
    private fun handleLocalTracksPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            call.resolve(JSObject().put("json", "null"))
            return
        }
        val uris = mutableListOf<Uri>()
        result.data?.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } ?: result.data?.data?.let { uris.add(it) }

        ioPool.execute {
            val resJson = LinerMediaStores.localTracks(context).importUris(context, uris)
            call.resolve(JSObject().put("json", resJson))
        }
    }

    @PluginMethod
    fun localTracksRemove(call: PluginCall) {
        val arr = call.getArray("ids")
        val ids = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        ioPool.execute {
            LinerMediaStores.localTracks(context).remove(ids)
            call.resolve()
        }
    }

    @PluginMethod
    fun localTracksRemoveAll(call: PluginCall) {
        ioPool.execute {
            val count = LinerMediaStores.localTracks(context).removeAll()
            call.resolve(JSObject().put("count", count))
        }
    }

    @PluginMethod
    fun localTracksUsage(call: PluginCall) {
        ioPool.execute {
            val (count, bytes) = LinerMediaStores.localTracks(context).usage()
            call.resolve(JSObject().put("count", count).put("bytes", bytes))
        }
    }

    @PluginMethod
    fun savedTracksList(call: PluginCall) {
        ioPool.execute {
            call.resolve(JSObject().put("json", LinerMediaStores.savedTracks(context).listJson()))
        }
    }

    @PluginMethod
    fun savedTracksSave(call: PluginCall) {
        val raw = call.getString("json").orEmpty()
        ioPool.execute {
            try {
                val obj = JSONObject(raw)
                val meta = obj.getJSONObject("meta")
                val audioBytes = Base64.decode(obj.getString("audioBase64"), Base64.DEFAULT)
                val mimeType = obj.optString("mimeType", "audio/webm")
                val coverBytes = obj.optString("coverBase64").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.DEFAULT) }
                val coverMime = obj.optString("coverMimeType").takeIf { it.isNotEmpty() }
                val lyricsState = obj.optString("lyricsState").takeIf { it.isNotEmpty() }
                val lyricsJson = if (obj.has("lyrics") && !obj.isNull("lyrics")) obj.get("lyrics").toString() else null
                val res = LinerMediaStores.savedTracks(context).save(meta, audioBytes, mimeType, coverBytes, coverMime, lyricsState, lyricsJson)
                call.resolve(JSObject().put("json", res))
            } catch (_: Throwable) {
                call.resolve(JSObject().put("json", "null"))
            }
        }
    }

    @PluginMethod
    fun savedTracksRemove(call: PluginCall) {
        val arr = call.getArray("trackIds")
        val ids = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        ioPool.execute {
            val count = LinerMediaStores.savedTracks(context).remove(ids)
            call.resolve(JSObject().put("count", count))
        }
    }

    @PluginMethod
    fun savedTracksRemoveAll(call: PluginCall) {
        ioPool.execute {
            val count = LinerMediaStores.savedTracks(context).removeAll()
            call.resolve(JSObject().put("count", count))
        }
    }

    @PluginMethod
    fun savedTracksUsage(call: PluginCall) {
        ioPool.execute {
            val (count, bytes, free) = LinerMediaStores.savedTracks(context).usage()
            call.resolve(JSObject().put("count", count).put("bytes", bytes).put("freeBytes", free))
        }
    }

    @PluginMethod
    fun savedTracksUsageOf(call: PluginCall) {
        val arr = call.getArray("trackIds")
        val ids = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        ioPool.execute {
            val (count, bytes) = LinerMediaStores.savedTracks(context).usageOf(ids)
            call.resolve(JSObject().put("count", count).put("bytes", bytes))
        }
    }

    @PluginMethod
    fun savedTracksGetLyrics(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        ioPool.execute {
            val json = LinerMediaStores.savedTracks(context).getLyricsJson(trackId)
            call.resolve(JSObject().put("json", json))
        }
    }

    @PluginMethod
    fun savedTracksSetLyrics(call: PluginCall) {
        val trackId = call.getString("trackId").orEmpty()
        val state = call.getString("state") ?: "missing"
        val lyricsJson = call.getString("lyricsJson")
        ioPool.execute {
            val ok = LinerMediaStores.savedTracks(context).setLyrics(trackId, state, lyricsJson)
            call.resolve(JSObject().put("ok", ok))
        }
    }

    @PluginMethod
    fun diagnoseNetwork(call: PluginCall) {
        val arr = call.getArray("hosts")
        val hosts = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }.take(5)
        ioPool.execute {
            val dnsArr = JSONArray()
            for (h in hosts) {
                val t0 = System.currentTimeMillis()
                try {
                    val addrs = InetAddress.getAllByName(h).map { it.hostAddress ?: "" }
                    dnsArr.put(
                        JSONObject()
                            .put("host", h)
                            .put("ok", true)
                            .put("addresses", JSONArray(addrs))
                            .put("ms", System.currentTimeMillis() - t0),
                    )
                } catch (e: Throwable) {
                    dnsArr.put(
                        JSONObject()
                            .put("host", h)
                            .put("ok", false)
                            .put("error", e.message ?: "dns failed")
                            .put("ms", System.currentTimeMillis() - t0),
                    )
                }
            }
            val result = JSONObject()
                .put("dns", dnsArr)
                .put("tcp", JSONArray())
                .put("tls", JSONArray())
                .put("controls", JSONArray())
                .put("trace", JSONObject.NULL)
                .put("platform", "android")
            call.resolve(JSObject().put("json", result.toString()))
        }
    }

    @PluginMethod
    fun probeNetwork(call: PluginCall) {
        val optionsRaw = call.getString("json") ?: "{}"
        ioPool.execute {
            val opts = try { JSONObject(optionsRaw) } catch (_: Throwable) { JSONObject() }
            val apiUrl = opts.optString("apiUrl").takeIf { it.isNotEmpty() }
            fun probe(url: String): Pair<Boolean, Int> = try {
                val req = Request.Builder().url(url).head().build()
                LinerHttpClient.client.newCall(req).execute().use { Pair(it.isSuccessful || it.code in 300..499, it.code) }
            } catch (_: Throwable) {
                Pair(false, 0)
            }
            val (cfOk, _) = probe("https://1.1.1.1/cdn-cgi/trace")
            val (ytOk, _) = probe("https://music.youtube.com/robots.txt")
            val apiObj = apiUrl?.let {
                val (ok, status) = probe(it)
                JSONObject().put("ok", ok).put("status", status).put("failure", if (ok) JSONObject.NULL else "failed")
            }
            val out = JSONObject()
                .put("internet", cfOk || ytOk)
                .put("cloudflare", cfOk)
                .put("api", apiObj ?: JSONObject.NULL)
                .put("youtube", ytOk)
                .put("youtubeFailure", if (ytOk) JSONObject.NULL else "failed")
                .put("country", JSONObject.NULL)
                .put("remoteStatus", JSONObject.NULL)
            call.resolve(JSObject().put("json", out.toString()))
        }
    }
}
