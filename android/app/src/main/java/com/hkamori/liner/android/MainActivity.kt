package com.hkamori.liner.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.getcapacitor.BridgeActivity
import com.getcapacitor.BridgeWebViewClient
import com.hkamori.liner.android.bridge.LinerSyncJsInterface
import com.hkamori.liner.android.net.LinerLoopbackProxy
import com.hkamori.liner.android.plugins.LinerPlayerPlugin
import com.hkamori.liner.android.plugins.LinerPoTokenPlugin
import com.hkamori.liner.android.plugins.LinerStoragePlugin
import com.hkamori.liner.android.plugins.LinerSystemPlugin
import com.hkamori.liner.android.storage.LinerAuthStore
import com.hkamori.liner.android.storage.LinerMediaStores
import com.hkamori.liner.android.youtube.PoTokenWebViewWorker
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.PrintWriter
import java.io.StringWriter

class MainActivity : BridgeActivity() {
    lateinit var loopbackProxy: LinerLoopbackProxy
    lateinit var authStore: LinerAuthStore
    lateinit var poTokenWorker: PoTokenWebViewWorker

    @Volatile
    private var pendingDeeplinkJson: String = ""

    companion object {
        private const val CRASH_FILE = "last_crash.txt"
        private var crashHandlerInstalled = false
    }

    private fun installCrashLogger() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val crashFile = File(applicationContext.filesDir, CRASH_FILE)
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val report = buildString {
                    appendLine("Thread: ${thread.name}")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
                    appendLine("Time: ${System.currentTimeMillis()}")
                    appendLine(sw.toString())
                }
                crashFile.writeText(report.take(12_000))
                Log.e("LinerCrash", report)
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun recordRendererCrash(detail: String) {
        try {
            val crashFile = File(applicationContext.filesDir, CRASH_FILE)
            val report = "WebView RenderProcessGone\nDevice: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})\n$detail"
            crashFile.writeText(report)
            Log.e("LinerCrash", report)
        } catch (_: Throwable) {
        }
    }

    private fun showLastCrashIfAny() {
        val crashFile = File(applicationContext.filesDir, CRASH_FILE)
        if (!crashFile.exists()) return
        val report = try {
            crashFile.readText()
        } catch (_: Throwable) {
            ""
        }
        crashFile.delete()
        if (report.isBlank()) return
        runOnUiThread {
            try {
                AlertDialog.Builder(this)
                    .setTitle("Crash log terakhir")
                    .setMessage(report.take(3500))
                    .setPositiveButton("Copy") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Liner Crash", report))
                        Toast.makeText(this, "Crash log disalin", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Tutup", null)
                    .show()
            } catch (_: Throwable) {
            }
        }
    }

    override fun load() {
        try {
            val wv = findViewById<WebView>(com.getcapacitor.android.R.id.webview)
            val versionName = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "2.2.0"
            } catch (_: Throwable) {
                "2.2.0"
            }
            wv?.addJavascriptInterface(
                LinerSyncJsInterface(loopbackProxy, authStore, versionName) { takePendingDeeplinkJson() },
                "__linerNativeSync",
            )
        } catch (t: Throwable) {
            Log.e("LinerCrash", "Failed attaching sync JS bridge", t)
        }
        super.load()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLogger()
        LinerMediaStores.init(this)
        val app = application as? LinerApplication
        if (app != null) {
            authStore = app.authStore
            loopbackProxy = app.loopbackProxy
        } else {
            authStore = LinerAuthStore(this)
            loopbackProxy = LinerLoopbackProxy(this).also {
                try {
                    it.start()
                } catch (t: Throwable) {
                    Log.e("LinerCrash", "Failed to start loopback proxy", t)
                }
            }
        }
        poTokenWorker = PoTokenWebViewWorker(this)

        registerPlugin(LinerPlayerPlugin::class.java)
        registerPlugin(LinerStoragePlugin::class.java)
        registerPlugin(LinerPoTokenPlugin::class.java)
        registerPlugin(LinerSystemPlugin::class.java)

        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                bridge.webView.setRendererPriorityPolicy(
                    WebView.RENDERER_PRIORITY_IMPORTANT,
                    false, // waivedWhenNotVisible = false agar tidak langsung di-kill saat background
                )
            } catch (_: Throwable) {
            }
        }
        handleDeeplinkIntent(intent, emitNow = false)

        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(bridge.webView, true)
        } catch (_: Throwable) {
        }

        try {
            bridge.webView.settings.mediaPlaybackRequiresUserGesture = false
        } catch (_: Throwable) {
        }

        try {
            bridge.webViewClient = object : BridgeWebViewClient(bridge) {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    return try {
                        val url = request?.url ?: return super.shouldInterceptRequest(view, request)
                        if (url.scheme == "liner-local") {
                            val bucket = url.host.orEmpty()
                            val id = url.path?.trimStart('/').orEmpty()
                            val located = LinerMediaStores.locateByUrl(this@MainActivity, bucket, id)
                            if (located != null && located.file.exists()) {
                                WebResourceResponse(
                                    located.mimeType,
                                    null,
                                    200,
                                    "OK",
                                    mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Accept-Ranges" to "bytes",
                                    ),
                                    FileInputStream(located.file),
                                )
                            } else {
                                WebResourceResponse(
                                    "text/plain",
                                    "UTF-8",
                                    404,
                                    "Not Found",
                                    mapOf("Access-Control-Allow-Origin" to "*"),
                                    null,
                                )
                            }
                        } else {
                            super.shouldInterceptRequest(view, request)
                        }
                    } catch (_: Throwable) {
                        super.shouldInterceptRequest(view, request)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.didCrash() ?: true
                    } else {
                        true
                    }
                    val prio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.rendererPriorityAtExit() ?: -1
                    } else {
                        -1
                    }
                    recordRendererCrash("didCrash=$didCrash rendererPriorityAtExit=$prio")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            recreate()
                        }
                    }
                    return true
                }
            }
        } catch (t: Throwable) {
            Log.e("LinerCrash", "Failed setting WebViewClient", t)
        }

        showLastCrashIfAny()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        1001,
                    )
                }
            } catch (_: Throwable) {
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val sys = LinerSystemPlugin.instance
                    if (sys != null) {
                        sys.emitBackButton()
                    } else {
                        moveTaskToBack(true)
                    }
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeeplinkIntent(intent, emitNow = true)
    }

    private fun handleDeeplinkIntent(intent: Intent?, emitNow: Boolean) {
        val data: Uri = intent?.data ?: return
        if (data.scheme != "liner") return
        val type = data.host ?: return
        val id = data.pathSegments?.firstOrNull() ?: return
        if (type !in setOf("artist", "album", "playlist", "track", "profile")) return
        val json = JSONObject().put("type", type).put("id", id).toString()
        if (emitNow && LinerSystemPlugin.instance != null) {
            LinerSystemPlugin.instance?.emitDeeplink(json)
        } else {
            pendingDeeplinkJson = json
        }
    }

    fun takePendingDeeplinkJson(): String {
        val out = pendingDeeplinkJson
        pendingDeeplinkJson = ""
        return out
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}