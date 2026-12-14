package com.yazid882.netwatch

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * NetWatch (brand: Mhtidap) Android shell — FOREGROUND-ONLY monitoring.
 *
 * Single Activity hosting a WebView that loads the bundled web app from
 * assets, served by our own shouldInterceptRequest handler over the secure
 * https://appassets.androidplatform.net origin (NO androidx.webkit — see
 * Calcul-crypto v1.0.0 launch crash in the manually-built APK).
 *
 * There is deliberately NO foreground service, NO boot receiver and NO
 * background scheduling: the monitoring engine (ConnectivityManager
 * NetworkCallback + periodic HTTPS generate_204 probes) runs only while
 * this Activity is alive. Daily/weekly summaries are checked on app open
 * and on monitoring start, never in the background. The UI and reports
 * state this limitation honestly.
 *
 * Native bridge: window.NetWatchNative.call(action, paramsJson, callbackId)
 * replies via window.__nwCallback(callbackId, jsonString) with
 * {ok:true,data:...} | {ok:false,error:"code",message:"..."}; unsolicited
 * events via window.__nwEvent(jsonString) ({type:"status",...} and
 * {type:"speed",phase,progress,currentMbps}). All network/DB work runs
 * off the UI thread; every action is exception-guarded and replies with
 * an error JSON instead of crashing.
 *
 * Ads: AdMob adaptive banner below the WebView (collapses on no-fill)
 * plus a preloaded interstitial shown only on explicit bridge request,
 * capped to once per 3 minutes, never during a speed test, never for
 * premium users. IDs in this build are Google TEST IDs (see
 * app/build.gradle.kts / README). Ads setup is try/catch guarded.
 *
 * A crash safety net records any uncaught exception to filesDir/crash.log;
 * the next launch shows it with copy/dismiss instead of a silent exit.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var adView: AdView? = null
    private var adContainer: FrameLayout? = null
    private var adRetryCount = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    private var interstitialAd: InterstitialAd? = null
    @Volatile private var interstitialLoading = false
    @Volatile private var lastInterstitialShownAt = 0L

    @Volatile private var speedTestRunning = false
    @Volatile private var speedTestCancelled = false
    /** True while a speed test runs: interstitials are blocked meanwhile. */
    @Volatile private var adsBlocked = false

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val db by lazy { NetWatchDb(this) }
    @Volatile private var settings: NetWatchSettings = NetWatchSettings()
    private val isPremium: Boolean get() = settings.premium

    // ---- monitoring engine state (foreground-only) ----
    @Volatile private var monitoring = false
    @Volatile private var currentState = "unknown" // online|offline|wifi_no_internet|no_network|unknown
    @Volatile private var currentOnline: Boolean? = null
    @Volatile private var lastProbeAt = 0L
    private var consecutiveFailures = 0
    private var firstFailureAt = 0L
    private var currentOutageId = 0L
    private var longNotifiedOutageId = 0L
    private val probeLock = Any()
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "netwatch-probe").apply { isDaemon = true }
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!monitoring) return
            probeExecutor.execute { probeNow() }
            mainHandler.postDelayed(this, settings.intervalSec * 1000L)
        }
    }
    private val confirmRunnable = Runnable {
        if (monitoring) probeExecutor.execute { probeNow() }
    }
    private val callbackProbeRunnable = Runnable {
        if (monitoring) probeExecutor.execute { probeNow() }
    }

    private val pendingPermissionCallbacks = mutableMapOf<Int, MutableList<String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler()
        try {
            settings = NetWatchSettings.loadFrom(prefs)
            reconcileStaleOutage()
            setupWebView(savedInstanceState)
            showPreviousCrashIfAny()
            // Daily/weekly summaries: checked on app open only (no
            // background scheduling by design).
            background { checkSummaries() }
        } catch (t: Throwable) {
            writeCrashLog(t)
            showErrorScreen(t)
        }
    }

    /**
     * If the process died mid-outage, the row is still "ongoing". Close it
     * at the last recorded check so history never shows an eternal outage;
     * the real recovery time while the app was closed is unknown.
     */
    private fun reconcileStaleOutage() {
        try {
            val open = db.openOutage() ?: return
            val lastCheck = db.metaLong(NetWatchDb.META_LAST_CHECK) ?: open.startMs
            db.closeOutage(open.id, maxOf(open.startMs, lastCheck))
        } catch (ignored: Exception) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(savedInstanceState: Bundle?) {
        window.statusBarColor = Color.parseColor(BRAND_DARK)
        window.navigationBarColor = Color.parseColor(BRAND_DARK)

        webView = WebView(this)
        webView.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        webView.setBackgroundColor(Color.parseColor(BRAND_DARK))

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true // IndexedDB (web-side settings/history)
            allowContentAccess = true
            allowFileAccess = false // assets served over the appassets origin
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            mediaPlaybackRequiresUserGesture = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url
                if (url.host != APP_ASSETS_DOMAIN) return null
                return serveAsset(url.path)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url
                if (url.host == APP_ASSETS_DOMAIN) return false
                if (url.scheme == "http" || url.scheme == "https") {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                        true
                    } catch (e: Exception) {
                        true
                    }
                }
                return true
            }
        }
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(NetWatchBridge(), "NetWatchNative")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BRAND_DARK))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(webView)
        adContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
        }
        root.addView(adContainer)

        // Edge-to-edge is enforced for targetSdk 35+: pad the ROOT by the
        // system-bar insets so the WebView stays below the status bar and
        // the banner sits above the navigation bar.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                android.graphics.Insets.of(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
            }
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setContentView(root)
        root.requestApplyInsets()
        setupAds()

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl("https://$APP_ASSETS_DOMAIN/assets/index.html")
        }
    }

    // ---- Ads --------------------------------------------------------------

    private fun setupAds() {
        if (isPremium) {
            adContainer?.visibility = View.GONE
            return
        }
        try {
            MobileAds.initialize(this) {
                runOnUiThread { loadInterstitial() }
            }
            if (adView == null) setupBannerAd()
            else adContainer?.visibility = View.VISIBLE
        } catch (t: Throwable) {
            adContainer?.visibility = View.GONE
        }
    }

    private fun setupBannerAd() {
        try {
            val container = adContainer ?: return
            val ad = AdView(this)
            ad.adUnitId = BuildConfig.ADMOB_BANNER_ID
            val widthDp = (resources.displayMetrics.widthPixels /
                resources.displayMetrics.density).toInt()
            ad.setAdSize(
                AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, widthDp)
            )
            ad.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            ad.adListener = object : AdListener() {
                override fun onAdLoaded() {
                    adRetryCount = 0
                    if (!isPremium) container.visibility = View.VISIBLE
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    // No fill / offline: collapse (no blank gap), retry with
                    // backoff capped at 5 minutes.
                    container.visibility = View.GONE
                    adRetryCount++
                    val delayMs = minOf(30_000L * adRetryCount, 300_000L)
                    mainHandler.postDelayed({
                        try {
                            if (!isPremium) ad.loadAd(AdRequest.Builder().build())
                        } catch (ignored: Exception) {
                        }
                    }, delayMs)
                }
            }
            container.addView(ad)
            adView = ad
            ad.loadAd(AdRequest.Builder().build())
        } catch (t: Throwable) {
            adContainer?.visibility = View.GONE
        }
    }

    private fun loadInterstitial() {
        if (isPremium || interstitialAd != null || interstitialLoading) return
        interstitialLoading = true
        try {
            InterstitialAd.load(
                this,
                BuildConfig.ADMOB_INTERSTITIAL_ID,
                AdRequest.Builder().build(),
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) {
                        interstitialLoading = false
                        interstitialAd = ad
                        ad.fullScreenContentCallback =
                            object : FullScreenContentCallback() {
                                override fun onAdDismissedFullScreenContent() {
                                    interstitialAd = null
                                    loadInterstitial()
                                }

                                override fun onAdFailedToShowFullScreenContent(
                                    error: AdError
                                ) {
                                    interstitialAd = null
                                    loadInterstitial()
                                }
                            }
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        interstitialLoading = false
                        interstitialAd = null
                    }
                }
            )
        } catch (t: Throwable) {
            interstitialLoading = false
        }
    }

    /** Bridge showInterstitial: honours premium, speed-test block, 3-min cap. */
    private fun showInterstitialAction(callbackId: String) {
        runOnUiThread {
            var shown = false
            try {
                val now = System.currentTimeMillis()
                val ad = interstitialAd
                if (!isPremium && !adsBlocked && !speedTestRunning && ad != null &&
                    now - lastInterstitialShownAt >= INTERSTITIAL_CAP_MS
                ) {
                    lastInterstitialShownAt = now
                    interstitialAd = null
                    ad.show(this)
                    shown = true
                } else if (ad == null) {
                    loadInterstitial() // preload for next time
                }
            } catch (t: Throwable) {
                shown = false
            }
            replyData(callbackId, JSONObject().put("shown", shown))
        }
    }

    /** Premium toggled from settings: hide/show ads without a restart. */
    private fun applyPremiumToAds() {
        runOnUiThread {
            if (isPremium) {
                adContainer?.visibility = View.GONE
            } else if (adView == null) {
                setupAds()
            } else {
                adContainer?.visibility = View.VISIBLE
                loadInterstitial()
            }
        }
    }

    // ---- Asset serving ----------------------------------------------------

    private fun serveAsset(rawPath: String?): WebResourceResponse {
        val path = rawPath ?: return notFound()
        if (!path.startsWith("/assets/")) return notFound()
        var rel = path.removePrefix("/assets/")
        if (rel.isEmpty() || rel.endsWith("/")) rel += "index.html"
        val segments = rel.split("/")
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it.contains('\\') }) {
            return notFound()
        }
        val assetPath = segments.joinToString("/")
        val mime = mimeTypeFor(assetPath)
        val encoding = if (mime.startsWith("text/") ||
            mime == "application/javascript" ||
            mime == "application/json" ||
            mime == "application/manifest+json" ||
            mime == "image/svg+xml"
        ) "UTF-8" else null
        return try {
            WebResourceResponse(
                mime, encoding, 200, "OK",
                mapOf(
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "*"
                ),
                assets.open(assetPath)
            )
        } catch (e: Exception) {
            notFound()
        }
    }

    private fun notFound(): WebResourceResponse = WebResourceResponse(
        "text/plain", "UTF-8", 404, "Not Found",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream("Not found".toByteArray(Charsets.UTF_8))
    )

    private fun mimeTypeFor(path: String): String =
        when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json" -> "application/json"
            "webmanifest" -> "application/manifest+json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "txt", "md" -> "text/plain"
            else -> "application/octet-stream"
        }

    // ---- Bridge plumbing --------------------------------------------------
    // Envelope: {ok:true,data:...} | {ok:false,error:"code",message:"..."}

    private fun replyData(callbackId: String, data: JSONObject) {
        replyRaw(callbackId, JSONObject().put("ok", true).put("data", data))
    }

    private fun replyError(callbackId: String, code: String, message: String) {
        replyRaw(
            callbackId,
            JSONObject().put("ok", false).put("error", code).put("message", message)
        )
    }

    private fun replyRaw(callbackId: String, json: JSONObject) {
        val script = "window.__nwCallback && window.__nwCallback(" +
            JSONObject.quote(callbackId) + "," + JSONObject.quote(json.toString()) + ")"
        runOnUiThread {
            try {
                if (::webView.isInitialized) webView.evaluateJavascript(script, null)
            } catch (ignored: Exception) {
            }
        }
    }

    /** Emit an unsolicited event (status / speed progress) to the web UI. */
    private fun emitEvent(json: JSONObject) {
        val script = "window.__nwEvent && window.__nwEvent(" +
            JSONObject.quote(json.toString()) + ")"
        runOnUiThread {
            try {
                if (::webView.isInitialized) webView.evaluateJavascript(script, null)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun background(block: () -> Unit) {
        Thread {
            try {
                block()
            } catch (t: Throwable) {
                // Actions reply with their own error JSON where a
                // callbackId is known; this is only a last-resort guard.
            }
        }.apply { isDaemon = true }.start()
    }

    /** Run a bridge action on a background thread with error reply. */
    private fun bgAction(callbackId: String, block: () -> JSONObject) {
        background {
            try {
                replyData(callbackId, block())
            } catch (e: BridgeException) {
                replyError(callbackId, e.code, e.message ?: "Native error")
            } catch (t: Throwable) {
                replyError(callbackId, "native_error", t.message ?: "Native error")
            }
        }
    }

    private class BridgeException(val code: String, message: String) : Exception(message)

    inner class NetWatchBridge {
        @JavascriptInterface
        fun call(action: String, paramsJson: String, callbackId: String) {
            val params = try {
                if (paramsJson.isBlank()) JSONObject() else JSONObject(paramsJson)
            } catch (e: Exception) {
                JSONObject()
            }
            try {
                when (action) {
                    "getStatus" -> bgAction(callbackId) { statusAction() }
                    "startMonitoring" -> bgAction(callbackId) { startMonitoring() }
                    "stopMonitoring" -> bgAction(callbackId) { stopMonitoring() }
                    "getOutages" -> bgAction(callbackId) { outagesAction(params) }
                    "deleteOutage" -> bgAction(callbackId) {
                        val id = params.optLong("id", -1)
                        if (id >= 0) {
                            db.deleteOutage(id)
                            if (id == currentOutageId) {
                                currentOutageId = 0
                                longNotifiedOutageId = 0
                                consecutiveFailures = 0
                            }
                        }
                        JSONObject()
                    }
                    "clearHistory" -> bgAction(callbackId) {
                        db.clearOutages()
                        currentOutageId = 0
                        longNotifiedOutageId = 0
                        consecutiveFailures = 0
                        JSONObject()
                    }
                    "getSpeedHistory" -> bgAction(callbackId) {
                        val tests = JSONArray()
                        db.speedTests().forEach { tests.put(it.toJson()) }
                        JSONObject().put("tests", tests)
                    }
                    "deleteSpeedTest" -> bgAction(callbackId) {
                        val id = params.optLong("id", -1)
                        if (id >= 0) db.deleteSpeedTest(id)
                        JSONObject()
                    }
                    "clearSpeedHistory" -> bgAction(callbackId) {
                        db.clearSpeedTests()
                        JSONObject()
                    }
                    "speedTest" -> speedTestAction(callbackId)
                    "cancelSpeedTest" -> {
                        speedTestCancelled = true
                        replyData(callbackId, JSONObject())
                    }
                    "qualityCheck" -> bgAction(callbackId) { qualityCheck() }
                    "getProvider" -> bgAction(callbackId) {
                        JSONObject().put(
                            "provider", db.provider()?.toJson() ?: JSONObject.NULL
                        )
                    }
                    "saveProvider" -> bgAction(callbackId) {
                        val raw = params.optJSONObject("provider")
                            ?: throw BridgeException("invalid", "Missing provider")
                        val provider = ProviderInfo.fromJson(raw)
                            ?: throw BridgeException("invalid", "Invalid provider fields")
                        db.saveProvider(provider)
                        JSONObject().put("provider", provider.toJson())
                    }
                    "deleteProvider" -> bgAction(callbackId) {
                        db.deleteProvider()
                        JSONObject()
                    }
                    "exportData" -> bgAction(callbackId) { exportAction(params) }
                    "generatePdfReport" -> bgAction(callbackId) { pdfAction(params) }
                    "getSettings" -> replyData(
                        callbackId,
                        JSONObject().put("settings", settings.toJson())
                    )
                    "saveSettings" -> bgAction(callbackId) { saveSettingsAction(params) }
                    "requestPermissions" -> requestPermissionsAction(params, callbackId)
                    "showInterstitial" -> showInterstitialAction(callbackId)
                    "openWifiSettings" -> openSettingsAction(callbackId, wifi = true)
                    "openAppSettings" -> openSettingsAction(callbackId, wifi = false)
                    "appInfo" -> replyData(
                        callbackId,
                        JSONObject()
                            .put("versionName", BuildConfig.VERSION_NAME)
                            .put("versionCode", BuildConfig.VERSION_CODE)
                            .put("premium", isPremium)
                            .put("adsTest", BuildConfig.ADS_TEST)
                    )
                    else -> replyError(
                        callbackId, "unknown_action", "Unknown action: $action"
                    )
                }
            } catch (t: Throwable) {
                replyError(callbackId, "native_error", t.message ?: "Native error")
            }
        }
    }

    private fun saveSettingsAction(params: JSONObject): JSONObject {
        val raw = params.optJSONObject("settings") ?: params
        val oldInterval = settings.intervalSec
        val oldPremium = settings.premium
        settings.mergeFrom(raw)
        settings.saveTo(prefs)
        if (monitoring && settings.intervalSec != oldInterval) {
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.postDelayed(tickRunnable, settings.intervalSec * 1000L)
        }
        if (settings.premium != oldPremium) applyPremiumToAds()
        return JSONObject().put("settings", settings.toJson())
    }

    // ---- Permissions ------------------------------------------------------
    // Nothing is requested at startup. The web UI explains first, then
    // calls requestPermissions with kind=notifications|wifi.
    // notifications: POST_NOTIFICATIONS on API 33+, implicit below.
    // wifi: NEARBY_WIFI_DEVICES (neverForLocation) on API 33+ unlocks the
    // SSID; below 33 ACCESS_FINE_LOCATION (maxSdkVersion=32 in manifest).

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 || hasPermission(PERM_POST_NOTIFICATIONS)

    private fun requestPermissionsAction(params: JSONObject, callbackId: String) {
        val kind = params.optString("kind", "")
        val (permission, requestCode) = when (kind) {
            "notifications" -> Pair(
                if (Build.VERSION.SDK_INT >= 33) PERM_POST_NOTIFICATIONS else null,
                REQUEST_NOTIFICATIONS
            )
            "wifi" -> Pair(
                if (Build.VERSION.SDK_INT >= 33) PERM_NEARBY_WIFI else PERM_FINE_LOCATION,
                REQUEST_WIFI
            )
            else -> {
                replyError(callbackId, "invalid", "Unknown permission kind: $kind")
                return
            }
        }
        if (permission == null || hasPermission(permission)) {
            replyData(callbackId, JSONObject().put("granted", true))
            return
        }
        synchronized(pendingPermissionCallbacks) {
            pendingPermissionCallbacks.getOrPut(requestCode) { mutableListOf() }
                .add(callbackId)
        }
        runOnUiThread {
            try {
                requestPermissions(arrayOf(permission), requestCode)
            } catch (e: Exception) {
                drainPermissionCallbacks(requestCode).forEach {
                    replyData(it, JSONObject().put("granted", hasPermission(permission)))
                }
            }
        }
    }

    private fun drainPermissionCallbacks(requestCode: Int): List<String> =
        synchronized(pendingPermissionCallbacks) {
            pendingPermissionCallbacks.remove(requestCode)?.toList() ?: emptyList()
        }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_WIFI && requestCode != REQUEST_NOTIFICATIONS) return
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        drainPermissionCallbacks(requestCode).forEach {
            replyData(it, JSONObject().put("granted", granted))
        }
        if (requestCode == REQUEST_WIFI) emitStatusEvent()
    }

    // ---- Network info -----------------------------------------------------

    private data class NetInfo(
        val transport: String, // wifi|cellular|ethernet|none|unknown
        val ssid: String?,
        val band: String?,
        val rssiDbm: Int?,
        val hasInternetCap: Boolean,
        val validated: Boolean
    )

    private fun netInfo(): NetInfo {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "unknown"
        }
        var ssid: String? = null
        var band: String? = null
        var rssi: Int? = null
        if (transport == "wifi") {
            var wifiInfo: WifiInfo? = null
            if (Build.VERSION.SDK_INT >= 31) {
                wifiInfo = caps?.transportInfo as? WifiInfo
            }
            if (wifiInfo == null) {
                @Suppress("DEPRECATION")
                wifiInfo = (applicationContext.getSystemService(Context.WIFI_SERVICE)
                    as? WifiManager)?.connectionInfo
            }
            if (wifiInfo != null) {
                @Suppress("DEPRECATION")
                val rawSsid = wifiInfo.ssid?.trim()?.removeSurrounding("\"")
                ssid = if (rawSsid.isNullOrBlank() || rawSsid == "<unknown ssid>") {
                    null
                } else {
                    rawSsid
                }
                if (wifiInfo.rssi in -120..-1) rssi = wifiInfo.rssi
                band = when (wifiInfo.frequency) {
                    in 2400..2500 -> "2.4 GHz"
                    in 4900..5924 -> "5 GHz"
                    in 5925..7125 -> "6 GHz"
                    else -> null
                }
            }
        }
        return NetInfo(
            transport = transport,
            ssid = ssid,
            band = band,
            rssiDbm = rssi,
            hasInternetCap = caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET
            ) == true,
            validated = caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            ) == true
        )
    }

    // ---- Probes + monitoring engine (foreground-only) ---------------------

    /**
     * Real internet reachability: HTTPS generate_204 (Google first,
     * Cloudflare fallback). Redirects are not followed, so a captive
     * portal answering 200/302 counts as no internet.
     */
    private fun probeHttps(): Boolean {
        for (url in PROBE_URLS) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 3_000
                conn.readTimeout = 3_000
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "NetWatch/1.0")
                conn.setRequestProperty("Cache-Control", "no-cache")
                if (conn.responseCode == 204) return true
            } catch (e: Exception) {
                // Try the fallback endpoint.
            } finally {
                try {
                    conn?.disconnect()
                } catch (ignored: Exception) {
                }
            }
        }
        return false
    }

    private fun statusJson(info: NetInfo = netInfo()): JSONObject {
        val monitoringSince = db.metaLong(NetWatchDb.META_MONITORING_SINCE)
        val lastCheck = db.metaLong(NetWatchDb.META_LAST_CHECK)
        return JSONObject()
            .put("monitoring", monitoring)
            .put("monitoringSince", monitoringSince ?: JSONObject.NULL)
            .put("state", currentState)
            .put("online", currentOnline ?: JSONObject.NULL)
            .put("transport", info.transport)
            .put("ssid", info.ssid ?: JSONObject.NULL)
            .put("band", info.band ?: JSONObject.NULL)
            .put("lastCheckAt", lastCheck ?: JSONObject.NULL)
    }

    private fun emitStatusEvent() {
        val event = statusJson()
        event.put("type", "status")
        emitEvent(event)
    }

    /**
     * One probe cycle. Serialized by probeLock. When monitoring, drives
     * the outage state machine: an outage opens after 2 consecutive
     * failures (start = first failure, with a 3s confirm probe after the
     * first failure) and closes on the first success. Notifications fire
     * per settings. Always emits a status event.
     */
    private fun probeNow(): JSONObject {
        synchronized(probeLock) {
            val info = netInfo()
            val online = info.transport != "none" && probeHttps()
            val now = System.currentTimeMillis()
            lastProbeAt = now
            currentOnline = online
            currentState = when {
                online -> "online"
                info.transport == "wifi" -> "wifi_no_internet"
                info.transport == "none" -> "no_network"
                else -> "offline"
            }
            try {
                db.setMetaLong(NetWatchDb.META_LAST_CHECK, now)
            } catch (ignored: Exception) {
            }

            if (monitoring) {
                if (online) {
                    consecutiveFailures = 0
                    firstFailureAt = 0
                    if (currentOutageId != 0L) {
                        val open = db.openOutage()
                        db.closeOutage(currentOutageId, now)
                        val startedAt = open?.startMs ?: now
                        currentOutageId = 0
                        longNotifiedOutageId = 0
                        if (settings.alertRecovery) {
                            val lang = settings.language
                            val strings = Strings.notif(lang)
                            notifyUser(
                                NOTIF_RECOVERY, CHANNEL_RECOVERY,
                                strings.channelRecovery, strings.recoveryTitle,
                                strings.recoveryBody(lang, now - startedAt)
                            )
                        }
                    }
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures == 1) {
                        firstFailureAt = now
                        if (currentOutageId == 0L) {
                            // Confirm quickly instead of waiting a full interval.
                            mainHandler.removeCallbacks(confirmRunnable)
                            mainHandler.postDelayed(confirmRunnable, 3_000)
                        }
                    }
                    if (consecutiveFailures >= 2 && currentOutageId == 0L) {
                        val startMs = if (firstFailureAt > 0) firstFailureAt else now
                        currentOutageId = db.insertOutage(startMs, info.transport)
                        if (settings.alertDisconnect) {
                            val strings = Strings.notif(settings.language)
                            notifyUser(
                                NOTIF_DISCONNECT, CHANNEL_DISCONNECT,
                                strings.channelDisconnect, strings.disconnectTitle,
                                strings.disconnectBody
                            )
                        }
                    }
                    // Long-outage alert, once per outage.
                    if (currentOutageId != 0L && settings.alertLong &&
                        longNotifiedOutageId != currentOutageId
                    ) {
                        val open = db.openOutage()
                        val startedAt = open?.startMs ?: firstFailureAt
                        val thresholdMs = settings.longThresholdMin * 60_000L
                        if (startedAt > 0 && now - startedAt >= thresholdMs) {
                            longNotifiedOutageId = currentOutageId
                            val lang = settings.language
                            val strings = Strings.notif(lang)
                            notifyUser(
                                NOTIF_LONG, CHANNEL_LONG,
                                strings.channelLong, strings.longTitle,
                                strings.longBody(lang, now - startedAt)
                            )
                        }
                    }
                }
            }
            val status = statusJson(info)
            val event = JSONObject(status.toString()).put("type", "status")
            emitEvent(event)
            return status
        }
    }

    private fun statusAction(): JSONObject {
        // While monitoring the engine keeps state fresh; otherwise run a
        // real probe (cached 10s) so the dashboard shows the truth.
        if (!monitoring && System.currentTimeMillis() - lastProbeAt > 10_000) {
            return probeNow()
        }
        return statusJson()
    }

    private fun startMonitoring(): JSONObject {
        if (monitoring) return statusJson()
        monitoring = true
        consecutiveFailures = 0
        firstFailureAt = 0
        val now = System.currentTimeMillis()
        try {
            db.setMetaLong(NetWatchDb.META_MONITORING_SINCE, now)
            // Adopt an open outage if one somehow exists.
            currentOutageId = db.openOutage()?.id ?: 0L
        } catch (ignored: Exception) {
        }
        registerNetworkCallback()
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, settings.intervalSec * 1000L)
        // First probe synchronously so the reply carries a real state.
        val status = probeNow()
        background { checkSummaries() }
        return status
    }

    private fun stopMonitoring(): JSONObject {
        if (!monitoring) return statusJson()
        monitoring = false
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(confirmRunnable)
        mainHandler.removeCallbacks(callbackProbeRunnable)
        unregisterNetworkCallback()
        synchronized(probeLock) {
            // Monitoring ended: close any open outage at stop time. The
            // real recovery moment is unknown (no background watching),
            // and no recovery notification is sent for a manual stop.
            if (currentOutageId != 0L) {
                db.closeOutage(currentOutageId, System.currentTimeMillis())
                currentOutageId = 0
            }
            consecutiveFailures = 0
            firstFailureAt = 0
            longNotifiedOutageId = 0
        }
        val status = statusJson()
        emitStatusEvent()
        return status
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleCallbackProbe()
                override fun onLost(network: Network) = scheduleCallbackProbe()
                override fun onCapabilitiesChanged(
                    network: Network, caps: NetworkCapabilities
                ) = scheduleCallbackProbe()
            }
            cm.registerDefaultNetworkCallback(callback, mainHandler)
            networkCallback = callback
        } catch (ignored: Exception) {
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(callback)
        } catch (ignored: Exception) {
        }
    }

    private fun scheduleCallbackProbe() {
        if (!monitoring) return
        mainHandler.removeCallbacks(callbackProbeRunnable)
        mainHandler.postDelayed(callbackProbeRunnable, 800)
    }

    private fun outagesAction(params: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val fromMs = if (params.has("fromMs")) params.optLong("fromMs", 0) else 0L
        val toMs = if (params.has("toMs")) params.optLong("toMs", now) else now
        val search = params.optString("search", "").trim().lowercase(Locale.US)
        var outages = db.outagesInRange(fromMs, toMs)
        if (search.isNotEmpty()) {
            // Mirror web logic.js filterOutages search semantics.
            outages = outages.filter { o ->
                val hay = listOf(
                    o.id.toString(),
                    o.transport,
                    Reports.isoUtc(o.startMs),
                    o.endMs?.let { Reports.isoUtc(it) } ?: "ongoing",
                    if (o.ongoing) "ongoing" else "recovered"
                ).joinToString(" ").lowercase(Locale.US)
                hay.contains(search)
            }
        }
        val array = JSONArray()
        outages.forEach { array.put(it.toJson()) }
        return JSONObject().put("outages", array)
    }

    // ---- Notifications ----------------------------------------------------

    private fun notifyUser(
        notificationId: Int,
        channelId: String,
        channelName: String,
        title: String,
        body: String
    ) {
        if (!notificationsGranted()) return
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val importance = when (channelId) {
                CHANNEL_DISCONNECT, CHANNEL_LONG -> NotificationManager.IMPORTANCE_HIGH
                else -> NotificationManager.IMPORTANCE_DEFAULT
            }
            manager.createNotificationChannel(
                NotificationChannel(channelId, channelName, importance)
            )
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                this, notificationId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_stat_netwatch)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationId, notification)
        } catch (ignored: Exception) {
            // Notifications must never break monitoring.
        }
    }

    /**
     * Daily/weekly summaries, foreground-only: checked on app open and on
     * monitoring start. If due and enabled, a notification summarizes the
     * recorded outages (which only cover time the app was open).
     */
    private fun checkSummaries() {
        try {
            val now = System.currentTimeMillis()
            val lang = settings.language
            val strings = Strings.notif(lang)
            if (settings.dailySummary) {
                val last = db.metaLong(NetWatchDb.META_LAST_DAILY_SUMMARY)
                val startOfToday = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                if ((last == null || last < startOfToday) && notificationsGranted()) {
                    val (count, downtime) = outageStats(now - 24 * 3600_000L, now)
                    notifyUser(
                        NOTIF_DAILY, CHANNEL_SUMMARY, strings.channelSummary,
                        strings.dailyTitle,
                        strings.summaryBody(lang, count, downtime, weekly = false)
                    )
                    db.setMetaLong(NetWatchDb.META_LAST_DAILY_SUMMARY, now)
                }
            }
            if (settings.weeklySummary) {
                val last = db.metaLong(NetWatchDb.META_LAST_WEEKLY_SUMMARY)
                if ((last == null || now - last >= 7 * 24 * 3600_000L) &&
                    notificationsGranted()
                ) {
                    val (count, downtime) = outageStats(now - 7 * 24 * 3600_000L, now)
                    notifyUser(
                        NOTIF_WEEKLY, CHANNEL_SUMMARY, strings.channelSummary,
                        strings.weeklyTitle,
                        strings.summaryBody(lang, count, downtime, weekly = true)
                    )
                    db.setMetaLong(NetWatchDb.META_LAST_WEEKLY_SUMMARY, now)
                }
            }
        } catch (ignored: Exception) {
        }
    }

    /** (count, clipped downtime ms) for outages overlapping the range. */
    private fun outageStats(fromMs: Long, toMs: Long): Pair<Int, Long> {
        val outages = db.outagesInRange(fromMs, toMs)
        var downtime = 0L
        for (o in outages) {
            val start = maxOf(o.startMs, fromMs)
            val end = minOf(o.endMs ?: toMs, toMs)
            downtime += maxOf(0L, end - start)
        }
        return Pair(outages.size, downtime)
    }

    // ---- Speed test + quality ---------------------------------------------
    // Real measurements against Cloudflare's public speed endpoints
    // (proven WiFi Doctor engine): ping = timed TCP connects to 1.1.1.1:443,
    // download = streamed GET __down adaptive sizes, upload = POST __up.
    // Progress events: {type:"speed",phase,progress 0..1,currentMbps}.

    private data class PingResult(val samplesMs: List<Double>, val failures: Int)

    private fun tcpPing(count: Int, timeoutMs: Int, checkCancel: Boolean): PingResult {
        val samples = mutableListOf<Double>()
        var failures = 0
        repeat(count) {
            if (checkCancel && speedTestCancelled) {
                throw BridgeException("cancelled", "Speed test cancelled")
            }
            val start = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(PING_HOST, 443), timeoutMs)
                }
                samples.add((System.nanoTime() - start) / 1_000_000.0)
            } catch (e: Exception) {
                failures++
            }
        }
        return PingResult(samples, failures)
    }

    private fun jitterOf(samples: List<Double>): Double {
        if (samples.size < 2) return 0.0
        var sum = 0.0
        for (i in 1 until samples.size) sum += abs(samples[i] - samples[i - 1])
        return sum / (samples.size - 1)
    }

    private fun round2(value: Double): Double = Math.round(value * 100.0) / 100.0

    private fun emitSpeed(phase: String, progress: Double, currentMbps: Double? = null) {
        val event = JSONObject()
            .put("type", "speed")
            .put("phase", phase)
            .put("progress", progress.coerceIn(0.0, 1.0))
        if (currentMbps != null) event.put("currentMbps", round2(currentMbps))
        emitEvent(event)
    }

    private fun openSpeedConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", "NetWatch/1.0")
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.setRequestProperty("Cache-Control", "no-cache")
        return conn
    }

    /** Adaptive download; returns (bytes, elapsedMs). */
    private fun measureDownload(): Pair<Long, Long> {
        val sizes = longArrayOf(
            1_000_000, 5_000_000, 10_000_000, 25_000_000, 25_000_000, 25_000_000
        )
        var totalBytes = 0L
        val start = System.nanoTime()
        var lastEmit = 0L
        var index = 0
        while (true) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (speedTestCancelled) {
                throw BridgeException("cancelled", "Speed test cancelled")
            }
            if (index > 0 && elapsedMs >= 9_000) break
            if (index >= sizes.size && elapsedMs >= 4_000) break
            val size = sizes[minOf(index, sizes.size - 1)]
            index++
            val conn = openSpeedConnection(
                "https://speed.cloudflare.com/__down?bytes=$size"
            )
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw BridgeException("server", "Download server returned HTTP $code")
                }
                conn.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (speedTestCancelled) {
                            throw BridgeException("cancelled", "Speed test cancelled")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        totalBytes += read
                        val nowMs = (System.nanoTime() - start) / 1_000_000
                        if (nowMs - lastEmit >= 250 && nowMs > 0) {
                            lastEmit = nowMs
                            emitSpeed(
                                "download",
                                0.10 + 0.50 * minOf(1.0, nowMs / 9_000.0),
                                totalBytes * 8.0 / (nowMs / 1000.0) / 1e6
                            )
                        }
                        if (nowMs >= 14_000) break // hard cap ~12s + grace
                    }
                }
            } finally {
                conn.disconnect()
            }
            val doneMs = (System.nanoTime() - start) / 1_000_000
            if (doneMs >= 12_000) break
        }
        val elapsedMs = maxOf(1L, (System.nanoTime() - start) / 1_000_000)
        if (totalBytes == 0L) {
            throw BridgeException("server", "Download returned no data")
        }
        return Pair(totalBytes, elapsedMs)
    }

    /** Adaptive upload; returns (bytes, elapsedMs). */
    private fun measureUpload(): Pair<Long, Long> {
        val sizes = longArrayOf(
            500_000, 2_000_000, 5_000_000, 10_000_000, 10_000_000, 10_000_000
        )
        val chunk = ByteArray(64 * 1024) { (it * 31 % 251).toByte() }
        var totalBytes = 0L
        val start = System.nanoTime()
        var lastEmit = 0L
        var index = 0
        while (true) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (speedTestCancelled) {
                throw BridgeException("cancelled", "Speed test cancelled")
            }
            if (index > 0 && elapsedMs >= 7_000) break
            if (index >= sizes.size && elapsedMs >= 4_000) break
            val size = sizes[minOf(index, sizes.size - 1)]
            index++
            val conn = openSpeedConnection("https://speed.cloudflare.com/__up")
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setChunkedStreamingMode(64 * 1024)
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                var sent = 0L
                conn.outputStream.use { out ->
                    while (sent < size) {
                        if (speedTestCancelled) {
                            throw BridgeException("cancelled", "Speed test cancelled")
                        }
                        val n = minOf(chunk.size.toLong(), size - sent).toInt()
                        out.write(chunk, 0, n)
                        sent += n
                        totalBytes += n
                        val nowMs = (System.nanoTime() - start) / 1_000_000
                        if (nowMs - lastEmit >= 250 && nowMs > 0) {
                            lastEmit = nowMs
                            emitSpeed(
                                "upload",
                                0.60 + 0.35 * minOf(1.0, nowMs / 7_000.0),
                                totalBytes * 8.0 / (nowMs / 1000.0) / 1e6
                            )
                        }
                        if (nowMs >= 12_000) break // hard cap ~10s + grace
                    }
                    out.flush()
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw BridgeException("server", "Upload server returned HTTP $code")
                }
                try {
                    conn.inputStream.use { it.readBytes() }
                } catch (ignored: Exception) {
                }
            } finally {
                conn.disconnect()
            }
            val doneMs = (System.nanoTime() - start) / 1_000_000
            if (doneMs >= 10_000) break
        }
        val elapsedMs = maxOf(1L, (System.nanoTime() - start) / 1_000_000)
        if (totalBytes == 0L) {
            throw BridgeException("server", "Upload sent no data")
        }
        return Pair(totalBytes, elapsedMs)
    }

    private fun speedTestAction(callbackId: String) {
        if (speedTestRunning) {
            replyError(callbackId, "busy", "A speed test is already running")
            return
        }
        speedTestRunning = true
        speedTestCancelled = false
        adsBlocked = true
        background {
            try {
                if (netInfo().transport == "none") {
                    throw BridgeException("no_network", "No internet connection")
                }
                emitSpeed("ping", 0.02, 0.0)
                val ping = tcpPing(8, 3_000, checkCancel = true)
                if (ping.samplesMs.isEmpty()) {
                    throw BridgeException(
                        if (netInfo().transport == "none") "no_network" else "timeout",
                        "Ping failed (${ping.failures}/8 attempts)"
                    )
                }
                val pingMs = ping.samplesMs.min()
                val jitterMs = jitterOf(ping.samplesMs)
                emitSpeed("ping", 0.10, 0.0)

                emitSpeed("download", 0.10, 0.0)
                val (downBytes, downMs) = measureDownload()
                val downloadMbps = downBytes * 8.0 / (downMs / 1000.0) / 1e6
                emitSpeed("download", 0.60, downloadMbps)

                if (speedTestCancelled) {
                    throw BridgeException("cancelled", "Speed test cancelled")
                }
                emitSpeed("upload", 0.60, 0.0)
                val (upBytes, upMs) = measureUpload()
                val uploadMbps = upBytes * 8.0 / (upMs / 1000.0) / 1e6
                emitSpeed("upload", 0.95, uploadMbps)

                val atMs = System.currentTimeMillis()
                val record = SpeedTestRecord(
                    id = db.insertSpeedTest(
                        atMs, round2(downloadMbps), round2(uploadMbps),
                        round2(pingMs), round2(jitterMs)
                    ),
                    atMs = atMs,
                    downloadMbps = round2(downloadMbps),
                    uploadMbps = round2(uploadMbps),
                    pingMs = round2(pingMs),
                    jitterMs = round2(jitterMs)
                )
                emitSpeed("done", 1.0, downloadMbps)
                replyData(callbackId, record.toJson())
            } catch (e: BridgeException) {
                replyError(callbackId, e.code, e.message ?: "Speed test failed")
            } catch (e: SocketTimeoutException) {
                replyError(callbackId, "timeout", e.message ?: "Connection timed out")
            } catch (e: IOException) {
                replyError(
                    callbackId,
                    if (netInfo().transport == "none") "no_network" else "server",
                    e.message ?: "Network error"
                )
            } catch (t: Throwable) {
                replyError(callbackId, "server", t.message ?: "Speed test failed")
            } finally {
                speedTestRunning = false
                adsBlocked = false
            }
        }
    }

    private fun qualityCheck(): JSONObject {
        val info = netInfo()
        if (info.transport == "none") {
            return JSONObject()
                .put("online", false)
                .put("latencyMs", JSONObject.NULL)
                .put("jitterMs", JSONObject.NULL)
                .put("packetLossPct", 100.0)
                .put("rssiDbm", JSONObject.NULL)
                .put("transport", info.transport)
                .put("ssid", JSONObject.NULL)
                .put("band", JSONObject.NULL)
        }
        val ping = tcpPing(10, 2_000, checkCancel = false)
        val samples = ping.samplesMs
        // TCP ping can be blocked while HTTPS works: verify with a probe
        // before declaring the connection offline.
        val online = samples.isNotEmpty() || probeHttps()
        return JSONObject()
            .put("online", online)
            .put(
                "latencyMs",
                if (samples.isNotEmpty()) round2(samples.average()) else JSONObject.NULL
            )
            .put(
                "jitterMs",
                if (samples.isNotEmpty()) round2(jitterOf(samples)) else JSONObject.NULL
            )
            .put(
                "packetLossPct",
                when {
                    samples.isNotEmpty() -> round2(ping.failures * 10.0)
                    online -> JSONObject.NULL // ping blocked, internet works
                    else -> 100.0
                }
            )
            .put("rssiDbm", info.rssiDbm ?: JSONObject.NULL)
            .put("transport", info.transport)
            .put("ssid", info.ssid ?: JSONObject.NULL)
            .put("band", info.band ?: JSONObject.NULL)
    }

    // ---- Export / PDF (Downloads + share) ---------------------------------

    private fun timestampSuffix(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun exportAction(params: JSONObject): JSONObject {
        val format = params.optString("format", "json").lowercase(Locale.US)
        val (fileName, mime, bytes) = when (format) {
            "csv" -> Triple(
                "netwatch-export-${timestampSuffix()}.csv", "text/csv",
                Reports.exportCsv(db.allOutages(), db.speedTests(10_000))
                    .toByteArray(Charsets.UTF_8)
            )
            else -> Triple(
                "netwatch-export-${timestampSuffix()}.json", "application/json",
                Reports.exportJson(
                    db.allOutages(), db.speedTests(10_000), db.provider(), settings
                ).toByteArray(Charsets.UTF_8)
            )
        }
        saveAndShare(fileName, mime, bytes)
        return JSONObject().put("fileName", fileName)
    }

    private fun pdfAction(params: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val fromMs = if (params.has("fromMs")) params.optLong("fromMs", 0) else 0L
        val toMs = if (params.has("toMs")) params.optLong("toMs", now) else now
        val lang = params.optString("lang", settings.language)
            .takeIf { it in NetWatchSettings.SUPPORTED_LANGS } ?: settings.language
        val bytes = Reports.buildPdf(
            lang = lang,
            fromMs = fromMs,
            toMs = toMs,
            outages = db.outagesInRange(fromMs, toMs),
            speedTests = db.speedTests(10_000),
            provider = db.provider(),
            monitoringSinceMs = db.metaLong(NetWatchDb.META_MONITORING_SINCE)
        )
        val fileName = "netwatch-report-${timestampSuffix()}.pdf"
        saveAndShare(fileName, "application/pdf", bytes)
        return JSONObject().put("fileName", fileName)
    }

    /**
     * Save to Downloads (MediaStore on API 29+, app-specific Downloads dir
     * below — no storage permission needed) and open the share sheet with
     * a cache copy served by ShareProvider. Throws BridgeException only
     * when neither save nor share copy could be written.
     */
    private fun saveAndShare(fileName: String, mime: String, bytes: ByteArray) {
        var savedToDownloads = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                        savedToDownloads = true
                    }
                }
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
                savedToDownloads = true
            }
        } catch (ignored: Exception) {
        }

        var shareFile: File? = null
        try {
            val dir = File(cacheDir, ShareProvider.SHARED_DIR)
            if (!dir.exists()) dir.mkdirs()
            // Keep only the latest shared exports.
            dir.listFiles()?.forEach { old ->
                if (System.currentTimeMillis() - old.lastModified() > 24 * 3600_000L) {
                    old.delete()
                }
            }
            shareFile = File(dir, fileName)
            FileOutputStream(shareFile).use { it.write(bytes) }
        } catch (ignored: Exception) {
            shareFile = null
        }

        if (!savedToDownloads && shareFile == null) {
            throw BridgeException("export_failed", "Could not save $fileName")
        }
        if (savedToDownloads) toast("Saved to Downloads: $fileName")
        if (shareFile != null) {
            runOnUiThread {
                try {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, ShareProvider.uriFor(fileName))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, fileName))
                } catch (ignored: Exception) {
                    // File is still in Downloads; sharing is best-effort.
                }
            }
        }
    }

    private fun openSettingsAction(callbackId: String, wifi: Boolean) {
        runOnUiThread {
            var ok = false
            try {
                if (wifi) {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                } else {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
                ok = true
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                    ok = true
                } catch (ignored: Exception) {
                    ok = false
                }
            }
            if (ok) replyData(callbackId, JSONObject())
            else replyError(callbackId, "native_error", "Could not open settings")
        }
    }

    // ---- Crash safety net -------------------------------------------------

    private fun crashLogFile(): File = File(filesDir, "crash.log")

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashLog(throwable)
            } catch (ignored: Exception) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    private fun writeCrashLog(t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        crashLogFile().writeText(
            "NetWatch ${BuildConfig.VERSION_NAME} crash at $stamp\n" +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                "${Build.MANUFACTURER} ${Build.MODEL}\n\n$sw",
            Charsets.UTF_8
        )
    }

    private fun showPreviousCrashIfAny() {
        val file = crashLogFile()
        if (!file.exists()) return
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            file.delete()
            return
        }
        if (text.isBlank()) {
            file.delete()
            return
        }
        val message = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            setPadding(48, 32, 48, 32)
            textSize = 12f
        }
        val scroll = ScrollView(this).apply { addView(message) }
        AlertDialog.Builder(this)
            .setTitle("NetWatch — previous crash / خطأ سابق")
            .setView(scroll)
            .setPositiveButton("Copy / نسخ") { _, _ ->
                copyToClipboard(text)
                file.delete()
                toast("Copied")
            }
            .setNegativeButton("Dismiss / إغلاق") { _, _ -> file.delete() }
            .setOnCancelListener { file.delete() }
            .show()
    }

    private fun showErrorScreen(t: Throwable) {
        try {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val details = sw.toString()
            val title = TextView(this).apply {
                text = "NetWatch could not start / تعذّر تشغيل التطبيق"
                textSize = 18f
                setTextColor(Color.WHITE)
                setPadding(48, 64, 48, 16)
            }
            val body = TextView(this).apply {
                text = details
                textSize = 12f
                setTextColor(Color.parseColor("#B3E5FC"))
                setTextIsSelectable(true)
                setPadding(48, 16, 48, 16)
            }
            val copyButton = Button(this).apply {
                text = "Copy error / نسخ الخطأ"
                setOnClickListener {
                    copyToClipboard(details)
                    toast("Copied")
                }
            }
            val closeButton = Button(this).apply {
                text = "Close / إغلاق"
                setOnClickListener { finish() }
            }
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(BRAND_DARK))
                addView(title)
                addView(copyButton)
                addView(closeButton)
                addView(body)
            }
            setContentView(ScrollView(this).apply { addView(column) })
        } catch (ignored: Exception) {
            finish()
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("NetWatch", text))
    }

    // ---- Lifecycle --------------------------------------------------------
    // Monitoring is foreground-only: it keeps running while the Activity
    // is alive (including backgrounded, until Android kills the process)
    // and stops in onDestroy. No service keeps it alive beyond that.

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    override fun onPause() {
        try { adView?.pause() } catch (ignored: Exception) { }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        try { adView?.resume() } catch (ignored: Exception) { }
    }

    override fun onDestroy() {
        speedTestCancelled = true
        if (monitoring) {
            monitoring = false
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.removeCallbacks(confirmRunnable)
            mainHandler.removeCallbacks(callbackProbeRunnable)
            unregisterNetworkCallback()
            val outageId = currentOutageId
            if (outageId != 0L) {
                // Best effort off the UI thread; reconcileStaleOutage() on
                // next launch covers process death.
                background { db.closeOutage(outageId, System.currentTimeMillis()) }
                currentOutageId = 0
            }
        }
        mainHandler.removeCallbacksAndMessages(null)
        try { adView?.destroy() } catch (ignored: Exception) { }
        adView = null
        interstitialAd = null
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("NetWatchNative")
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun toast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val APP_ASSETS_DOMAIN = "appassets.androidplatform.net"
        private const val BRAND_DARK = "#0B2A4A"
        private const val PREFS_NAME = "netwatch"
        private const val REQUEST_WIFI = 2001
        private const val REQUEST_NOTIFICATIONS = 2002
        private const val INTERSTITIAL_CAP_MS = 3 * 60 * 1000L
        private const val PING_HOST = "1.1.1.1"
        private const val PERM_NEARBY_WIFI = "android.permission.NEARBY_WIFI_DEVICES"
        private const val PERM_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
        private const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        private val PROBE_URLS = listOf(
            "https://www.google.com/generate_204",
            "https://cp.cloudflare.com/generate_204"
        )
        private const val CHANNEL_DISCONNECT = "nw_disconnect"
        private const val CHANNEL_RECOVERY = "nw_recovery"
        private const val CHANNEL_LONG = "nw_long"
        private const val CHANNEL_SUMMARY = "nw_summary"
        private const val NOTIF_DISCONNECT = 1001
        private const val NOTIF_RECOVERY = 1002
        private const val NOTIF_LONG = 1003
        private const val NOTIF_DAILY = 1004
        private const val NOTIF_WEEKLY = 1005
    }
}
