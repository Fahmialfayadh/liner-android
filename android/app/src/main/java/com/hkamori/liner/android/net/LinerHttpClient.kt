package com.hkamori.liner.android.net

import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LinerHttpClient {
    val EDGE_HOSTS = setOf(
        "api.tryliner.fun",
        "staging.tryliner.fun",
        "api.liner.wtf",
    )

    private val EDGE_ZONES = setOf("tryliner.fun", "liner.wtf")
    private val EDGE_KEY_REGEX = Regex("^[A-Za-z0-9_-]{16,128}$")
    private val CLEARANCE_REGEX = Regex("^[A-Za-z0-9._-]{16,2048}$")

    @Volatile
    private var edgeKey: String? = null

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun setEdgeKey(key: String?) {
        edgeKey = if (key != null && EDGE_KEY_REGEX.matches(key)) key else null
    }

    fun getEdgeKey(): String? = edgeKey

    fun isEdgeHost(host: String): Boolean {
        return EDGE_HOSTS.contains(host.lowercase())
    }

    private fun readClearanceCookie(): String? {
        return try {
            val cm = CookieManager.getInstance()
            for (zone in EDGE_ZONES) {
                val raw = cm.getCookie("https://api.$zone") ?: cm.getCookie("https://$zone") ?: continue
                for (part in raw.split(";")) {
                    val trimmed = part.trim()
                    if (trimmed.startsWith("cf_clearance=")) {
                        val value = trimmed.removePrefix("cf_clearance=").trim()
                        if (CLEARANCE_REGEX.matches(value)) return value
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun isYoutubeHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "googlevideo.com" || h.endsWith(".googlevideo.com")
    }

    fun isAppleMusicHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "api.music.apple.com" || h == "amp-api.music.apple.com"
    }

    fun youtubeOriginFor(url: String): String {
        return if (url.contains("://www.youtube.com/")) {
            "https://www.youtube.com"
        } else {
            "https://music.youtube.com"
        }
    }

    fun applyOutboundHeaders(
        builder: Request.Builder,
        targetUrl: String,
        host: String,
        incomingHeaders: Map<String, String>,
    ) {
        val lowerHost = host.lowercase()
        val isEdge = isEdgeHost(lowerHost)
        val isYt = isYoutubeHost(lowerHost)
        val isApple = isAppleMusicHost(lowerHost)

        var userAgentOverride: String? = null
        var incomingCookie: String? = null
        var hasEdgeHeader = false

        val skipHeaders = setOf(
            "host",
            "connection",
            "content-length",
            "transfer-encoding",
            "accept-encoding",
            "x-liner-proxy-token",
            "origin",
            "referer",
        )

        for ((name, value) in incomingHeaders) {
            val lower = name.lowercase()
            when {
                lower == "x-liner-user-agent" -> userAgentOverride = value
                lower == "x-liner-edge" -> {
                    hasEdgeHeader = true
                    builder.header("x-liner-edge", value)
                }
                lower == "cookie" -> incomingCookie = value
                lower in skipHeaders -> Unit
                else -> builder.header(name, value)
            }
        }

        if (isEdge) {
            val key = edgeKey
            if (!hasEdgeHeader && !key.isNullOrEmpty()) {
                builder.header("x-liner-edge", key)
            }
            val clearance = readClearanceCookie()
            if (!clearance.isNullOrEmpty()) {
                val pair = "cf_clearance=$clearance"
                val others = incomingCookie
                    ?.split(";")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() && !it.startsWith("cf_clearance=") }
                    ?: emptyList()
                builder.header("Cookie", (listOf(pair) + others).joinToString("; "))
            } else if (!incomingCookie.isNullOrEmpty()) {
                builder.header("Cookie", incomingCookie)
            }
        } else if (isYt || isApple) {
            val origin = if (isApple) "https://music.apple.com" else youtubeOriginFor(targetUrl)
            builder.header("Origin", origin)
            builder.header("Referer", "$origin/")
            if (!userAgentOverride.isNullOrEmpty()) {
                builder.header("User-Agent", userAgentOverride)
            }
        } else if (!userAgentOverride.isNullOrEmpty()) {
            builder.header("User-Agent", userAgentOverride)
        }
    }
}
