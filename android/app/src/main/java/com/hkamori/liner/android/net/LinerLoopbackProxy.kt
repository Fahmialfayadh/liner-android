package com.hkamori.liner.android.net

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.hkamori.liner.android.storage.LinerMediaStores
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LinerLoopbackProxy(private val context: Context) {
    private val pool = Executors.newCachedThreadPool()
    private val token: String = ByteArray(18).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = 0
        private set

    fun getToken(): String = token

    fun start() {
        if (serverSocket != null) return
        val latch = CountDownLatch(1)
        pool.execute {
            try {
                val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                val socket = ServerSocket(0, 50, ipv4Loopback)
                serverSocket = socket
                port = socket.localPort
                latch.countDown()
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute {
                        try {
                            handleClient(client)
                        } catch (_: Throwable) {
                            try { client.close() } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val s = baos.toString("ISO-8859-1")
                return if (s.endsWith("\r")) s.dropLast(1) else s
            }
            baos.write(b)
        }
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLineAscii(input) ?: break
            val size = line.substringBefore(";").trim().toIntOrNull(16) ?: break
            if (size == 0) {
                // Consume trailing headers
                while (true) {
                    val tail = readLineAscii(input) ?: break
                    if (tail.isEmpty()) break
                }
                break
            }
            val buf = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(buf, read, size - read)
                if (n <= 0) break
                read += n
            }
            out.write(buf, 0, read)
            readLineAscii(input) // CRLF
        }
        return out.toByteArray()
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            map[k] = v
        }
        return map
    }

    private fun appendCorsHeaders(sb: StringBuilder, reqHeaders: Map<String, String>) {
        val origin = reqHeaders.entries.firstOrNull { it.key.equals("origin", true) }?.value ?: "*"
        val acrh = reqHeaders.entries.firstOrNull { it.key.equals("access-control-request-headers", true) }?.value
        val allowHeaders = if (!acrh.isNullOrBlank()) {
            acrh
        } else {
            "authorization, content-type, accept, x-api-version, x-liner-platform, x-liner-version, x-liner-os, x-liner-edge, x-liner-user-agent, x-liner-proxy-token, x-youtube-client-name, x-youtube-client-version, x-origin, x-goog-visitor-id, x-goog-api-key, x-user-agent, range, if-none-match, cache-control"
        }
        sb.append("Access-Control-Allow-Origin: ").append(origin).append("\r\n")
        sb.append("Access-Control-Allow-Private-Network: true\r\n")
        sb.append("Access-Control-Allow-Headers: ").append(allowHeaders).append("\r\n")
        sb.append("Access-Control-Allow-Methods: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS\r\n")
        sb.append("Access-Control-Expose-Headers: *, cf-mitigated, x-edge-emulator, retry-after, date, x-request-id, x-instance, x-liner-instance, etag, content-range, content-length\r\n")
        sb.append("Access-Control-Max-Age: 600\r\n")
    }

    private fun sendSimple(
        out: BufferedOutputStream,
        status: Int,
        reason: String,
        body: ByteArray = ByteArray(0),
        reqHeaders: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(" ").append(reason).append("\r\n")
        appendCorsHeaders(sb, reqHeaders)
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 60_000
            val input = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullPath = parts[1]

            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                sendSimple(out, 204, "No Content", reqHeaders = headers)
                return
            }

            val pathOnly = fullPath.substringBefore('?')
            val query = parseQuery(fullPath.substringAfter('?', ""))
            val headerToken = headers.entries.firstOrNull { it.key.equals("x-liner-proxy-token", true) }?.value
            val providedToken = headerToken ?: query["t"]
            if (providedToken != token) {
                sendSimple(out, 403, "Forbidden", "invalid proxy token".toByteArray())
                return
            }

            if (pathOnly.startsWith("/__local/")) {
                handleLocal(out, method, pathOnly, headers)
                return
            }

            if (pathOnly != "/__proxy") {
                sendSimple(out, 404, "Not Found")
                return
            }

            val targetUrl = query["url"]
            if (targetUrl.isNullOrEmpty()) {
                sendSimple(out, 400, "Bad Request", "missing url".toByteArray())
                return
            }

            val contentLength = headers.entries
                .firstOrNull { it.key.equals("content-length", true) }
                ?.value?.toIntOrNull() ?: 0
            val isChunked = headers.entries
                .firstOrNull { it.key.equals("transfer-encoding", true) }
                ?.value?.contains("chunked", true) == true

            val bodyBytes = when {
                isChunked -> readChunkedBody(input)
                contentLength > 0 -> {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    buf.copyOf(read)
                }
                else -> null
            }

            forwardHttp(out, method, targetUrl, headers, bodyBytes)
        }
    }

    private fun handleLocal(
        out: BufferedOutputStream,
        method: String,
        pathOnly: String,
        headers: Map<String, String>,
    ) {
        val rest = pathOnly.removePrefix("/__local/")
        val slash = rest.indexOf('/')
        if (slash <= 0) {
            sendSimple(out, 404, "Not Found")
            return
        }
        val bucket = rest.substring(0, slash)
        val id = rest.substring(slash + 1)
        val located = LinerMediaStores.locateByUrl(context, bucket, id)
        if (located == null || !located.file.exists()) {
            sendSimple(out, 404, "Not Found")
            return
        }
        val size = located.file.length()
        val rangeHeader = headers.entries.firstOrNull { it.key.equals("range", true) }?.value
        val rangeMatch = rangeHeader?.let { Regex("^bytes=(\\d*)-(\\d*)$").find(it.trim()) }
        val start: Long
        val end: Long
        val status: Int
        val reason: String
        if (rangeMatch != null && (rangeMatch.groupValues[1].isNotEmpty() || rangeMatch.groupValues[2].isNotEmpty())) {
            val g1 = rangeMatch.groupValues[1]
            val g2 = rangeMatch.groupValues[2]
            start = if (g1.isNotEmpty()) g1.toLong() else (size - g2.toLong()).coerceAtLeast(0L)
            end = if (g1.isNotEmpty() && g2.isNotEmpty()) g2.toLong().coerceAtMost(size - 1) else size - 1
            if (start > end || start >= size) {
                sendSimple(out, 416, "Range Not Satisfiable", extraHeaders = mapOf("Content-Range" to "bytes */$size"))
                return
            }
            status = 206
            reason = "Partial Content"
        } else {
            start = 0L
            end = (size - 1).coerceAtLeast(0L)
            status = 200
            reason = "OK"
        }
        val length = if (size == 0L) 0L else (end - start + 1)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        appendCorsHeaders(sb, headers)
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Type: ${located.mimeType}\r\n")
        sb.append("Content-Length: $length\r\n")
        if (status == 206) sb.append("Content-Range: bytes $start-$end/$size\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

        if (method != "HEAD" && length > 0) {
            RandomAccessFile(located.file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(16 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        out.flush()
    }

    private fun forwardHttp(
        out: BufferedOutputStream,
        method: String,
        targetUrl: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
    ) {
        val uri = try {
            URI(targetUrl)
        } catch (_: Throwable) {
            sendSimple(out, 400, "Bad Request", "invalid target url".toByteArray())
            return
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            sendSimple(out, 400, "Bad Request", "unsupported scheme".toByteArray())
            return
        }
        try {
            val contentType = headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
            val reqBody = when (method) {
                "GET", "HEAD", "DELETE" -> null
                else -> (bodyBytes ?: ByteArray(0)).toRequestBody(contentType?.toMediaTypeOrNull())
            }
            val reqBuilder = Request.Builder().url(targetUrl).method(method, reqBody)
            LinerHttpClient.applyOutboundHeaders(reqBuilder, targetUrl, uri.host ?: "", headers)

            LinerHttpClient.client.newCall(reqBuilder.build()).execute().use { res ->
                val sb = StringBuilder()
                val msg = res.message.ifEmpty { "OK" }
                sb.append("HTTP/1.1 ").append(res.code).append(" ").append(msg).append("\r\n")
                appendCorsHeaders(sb, headers)

                val dropResHeaders = setOf(
                    "transfer-encoding",
                    "content-length",
                    "connection",
                    "access-control-allow-origin",
                    "access-control-allow-headers",
                    "access-control-allow-methods",
                    "access-control-expose-headers",
                    "access-control-allow-credentials",
                    "access-control-allow-private-network",
                )
                for (i in 0 until res.headers.size) {
                    val name = res.headers.name(i)
                    val value = res.headers.value(i)
                    if (name.equals("set-cookie", true) && !uri.host.isNullOrEmpty()) {
                        try {
                            CookieManager.getInstance().setCookie("https://${uri.host}", value)
                        } catch (_: Throwable) {
                        }
                        continue
                    }
                    if (name.lowercase() !in dropResHeaders) {
                        sb.append(name).append(": ").append(value).append("\r\n")
                    }
                }
                val stream = res.body?.byteStream()
                val cl = res.body?.contentLength() ?: -1L
                val useStream = stream != null && method != "HEAD" && res.code != 204 && res.code != 304
                if (useStream && cl >= 0) {
                    sb.append("Content-Length: ").append(cl).append("\r\n")
                }
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

                if (useStream) {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        out.flush()
                    }
                } else {
                    out.flush()
                }
            }
        } catch (e: Throwable) {
            Log.e("LinerProxy", "Proxy forward failed for $method $targetUrl", e)
            sendSimple(out, 502, "Bad Gateway", (e.message ?: "proxy error").toByteArray(), reqHeaders = headers)
        }
    }
}
