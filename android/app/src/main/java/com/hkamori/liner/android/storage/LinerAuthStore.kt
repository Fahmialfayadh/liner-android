package com.hkamori.liner.android.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.hkamori.liner.android.net.LinerHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class LinerAuthStore(context: Context) {
    private val prefs: SharedPreferences = createSecurePrefs(context)
    private val deadRefreshCodes = setOf("INVALID_REFRESH_TOKEN", "REFRESH_SESSION_EXPIRED")

    companion object {
        private const val KEY_LINER = "liner_auth_session"
        private const val KEY_YOUTUBE = "youtube_auth_session"

        private fun createSecurePrefs(context: Context): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    "liner_secure_auth",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (_: Throwable) {
                context.getSharedPreferences("liner_secure_auth_fallback", Context.MODE_PRIVATE)
            }
        }
    }

    fun getSessionJson(isYoutube: Boolean = false): String {
        return prefs.getString(if (isYoutube) KEY_YOUTUBE else KEY_LINER, null) ?: ""
    }

    fun setSessionJson(sessionJson: String?, isYoutube: Boolean = false): String? {
        val key = if (isYoutube) KEY_YOUTUBE else KEY_LINER
        if (sessionJson.isNullOrBlank()) {
            prefs.edit().remove(key).apply()
            return null
        }
        return try {
            val obj = JSONObject(sessionJson)
            val access = obj.optString("accessToken")
            val refresh = obj.optString("refreshToken")
            if (access.isEmpty() || refresh.isEmpty()) {
                prefs.edit().remove(key).apply()
                null
            } else {
                val normalized = obj.toString()
                prefs.edit().putString(key, normalized).apply()
                normalized
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun refresh(apiBaseUrl: String, usedRefreshToken: String?): String {
        val currentRaw = getSessionJson(false)
        if (currentRaw.isEmpty()) {
            return JSONObject().put("outcome", "no_session").put("session", JSONObject.NULL).toString()
        }
        val current = try {
            JSONObject(currentRaw)
        } catch (_: Throwable) {
            setSessionJson(null, false)
            return JSONObject().put("outcome", "signed_out").put("session", JSONObject.NULL).toString()
        }
        val currentRefresh = current.optString("refreshToken")
        if (!usedRefreshToken.isNullOrEmpty() && usedRefreshToken != currentRefresh) {
            return JSONObject().put("outcome", "rotated").put("session", current).toString()
        }

        val cleanBase = apiBaseUrl.trimEnd('/')
        if (!cleanBase.startsWith("https://")) {
            return JSONObject()
                .put("outcome", "transient")
                .put("session", current)
                .put("reason", "untrusted api base url")
                .toString()
        }

        var reason = ""
        repeat(2) {
            val reqBody = JSONObject().put("refreshToken", currentRefresh).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url("$cleanBase/v1/auth/refresh")
                .post(reqBody)
            val host = try { java.net.URI(cleanBase).host ?: "" } catch (_: Throwable) { "" }
            LinerHttpClient.applyOutboundHeaders(reqBuilder, "$cleanBase/v1/auth/refresh", host, emptyMap())

            try {
                LinerHttpClient.client.newCall(reqBuilder.build()).execute().use { res ->
                    val bodyStr = res.body?.string().orEmpty()
                    if (res.isSuccessful) {
                        val next = JSONObject(bodyStr)
                        val merged = JSONObject(current.toString())
                        val keys = next.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            merged.put(k, next.get(k))
                        }
                        val stored = setSessionJson(merged.toString(), false)
                        return if (stored != null) {
                            JSONObject().put("outcome", "refreshed").put("session", JSONObject(stored)).toString()
                        } else {
                            JSONObject().put("outcome", "transient").put("session", current).put("reason", "malformed refresh").toString()
                        }
                    }
                    val code = try { JSONObject(bodyStr).optString("code") } catch (_: Throwable) { "" }
                    reason = listOf(res.code.toString(), code).filter { it.isNotEmpty() }.joinToString(" ")
                    if (res.code != 401 && res.code != 403) {
                        return JSONObject().put("outcome", "transient").put("session", current).put("reason", reason).toString()
                    }
                    if (code in deadRefreshCodes) {
                        setSessionJson(null, false)
                        return JSONObject().put("outcome", "signed_out").put("session", JSONObject.NULL).put("reason", reason).toString()
                    }
                }
            } catch (e: Throwable) {
                return JSONObject()
                    .put("outcome", "transient")
                    .put("session", current)
                    .put("reason", e.message ?: "network error")
                    .toString()
            }
        }
        return JSONObject().put("outcome", "transient").put("session", current).put("reason", reason).toString()
    }
}
