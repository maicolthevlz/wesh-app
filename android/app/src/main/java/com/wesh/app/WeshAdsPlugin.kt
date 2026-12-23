package com.wesh.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.startapp.sdk.ads.banner.Banner
import com.startapp.sdk.ads.banner.BannerListener
import com.startapp.sdk.ads.banner.Mrec
import com.startapp.sdk.ads.nativead.NativeAdPreferences
import com.startapp.sdk.ads.nativead.StartAppNativeAd
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import kotlin.concurrent.thread
import kotlin.math.roundToInt

@CapacitorPlugin(name = "WeshAds")
class WeshAdsPlugin : Plugin() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { context.getSharedPreferences("wesh.ads", Context.MODE_PRIVATE) }
    private val remote by lazy { WeshAdsRemoteConfig(context.applicationContext) }
    private val startIoAppId by lazy { context.getString(R.string.wesh_startio_app_id).trim() }
    private val testMode by lazy {
        val metadata = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        metadata?.get("com.wesh.ads.TEST_MODE")?.toString()?.equals("true", ignoreCase = true) == true
    }
    private val environment by lazy {
        val metadata = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        when (metadata?.getString("com.wesh.ads.ENVIRONMENT")) {
            "development" -> WeshAdsPolicy.Environment.DEVELOPMENT
            "staging" -> WeshAdsPolicy.Environment.STAGING
            else -> WeshAdsPolicy.Environment.PRODUCTION
        }
    }
    private val allowWithoutCloud get() = environment == WeshAdsPolicy.Environment.DEVELOPMENT

    private var screen = ""
    private var busy = true
    private var foreground = false
    private var initialized = false
    private var generation = 0L
    private var pending = false
    private var activePlacement: String? = null
    private var overlay: View? = null
    private var fullscreen: StartAppAd? = null
    private var fullscreenPresenting = false
    private var consentPersistenceFailed = false
    private var fullscreenSessionRequests = 0

    private val safety = object : Runnable {
        override fun run() {
            val id = activePlacement ?: return
            if (fullscreenPresenting) return
            if (localReason(id, true) != null || !remote.permitCached(id, startIoAppId, allowWithoutCloud)) {
                hideInternal("blocked")
            } else {
                main.postDelayed(this, 500)
            }
        }
    }

    private fun consent() = WeshAdsPolicy.Consent(
        !consentPersistenceFailed && prefs.getBoolean("granted", false),
        prefs.getBoolean("adult", false),
        prefs.getString("region", "") ?: "",
        prefs.getLong("consentAt", 0L)
    )

    private fun internetValidated(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun localReason(id: String, explicit: Boolean) = WeshAdsPolicy.reason(
        consent(), startIoAppId, testMode, internetValidated(), foreground,
        screen, busy || WifiDirectLink.state != null || WeshBleTransport.state != null, id, explicit,
        Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED,
        environment
    )

    private fun status(): JSObject {
        val consent = consent()
        val reason = localReason("settings_banner", false)
        return JSObject()
            .put("allowed", reason == null)
            .put("reason", reason ?: "")
            .put("configured", WeshAdsPolicy.isConfigured(startIoAppId))
            .put("testMode", testMode)
            .put("environment", environment.name.lowercase())
            .put("online", internetValidated())
            .put("placement", activePlacement ?: "")
            .put("consent", JSObject().put("granted", consent.granted).put("adult", consent.adult)
                .put("region", consent.region))
    }

    @PluginMethod
    fun getStatus(call: PluginCall) = onMain { call.resolve(status()) }

    @PluginMethod
    fun setConsent(call: PluginCall) = onMain {
        val granted = call.getBoolean("granted") == true
        val adult = call.getBoolean("adult") == true
        val region = call.getString("region").orEmpty().takeIf {
            it == "outside_eea_uk" || it == "eea_uk"
        }.orEmpty()
        hideInternal("consent_changed")
        consentPersistenceFailed = !prefs.edit().putBoolean("granted", granted).putBoolean("adult", adult)
            .putString("region", region).putLong("consentAt", System.currentTimeMillis()).commit()
        if (consentPersistenceFailed) {
            call.reject("No se pudo guardar la elección de privacidad.")
            return@onMain
        }
        // No official CMP signal in this build: never request personalization.
        if (initialized) runCatching {
            StartAppSDK.setUserConsent(activity, "pas", consent().at, false)
        }
        call.resolve(status())
    }

    @PluginMethod
    fun setContext(call: PluginCall) = onMain {
        val nextScreen = call.getString("screen").orEmpty()
        val nextBusy = call.getBoolean("busy") ?: true
        if (nextScreen != screen || nextBusy != busy) hideInternal("context_changed")
        screen = nextScreen
        busy = nextBusy
        call.resolve(status())
    }

    @PluginMethod
    fun show(call: PluginCall) = onMain {
        val id = call.getString("placement").orEmpty()
        val explicit = call.getBoolean("explicit") == true
        val policy = WeshAdsPolicy.placements[id]
        val reason = localReason(id, explicit)
        if (reason != null || policy == null) {
            hideInternal("blocked")
            call.resolve(rejected(reason ?: "PLACEMENT_DISABLED"))
            return@onMain
        }
        val rect = call.getObject("rect")
        val box = if (policy.format in setOf(WeshAdsPolicy.Format.BANNER,
                WeshAdsPolicy.Format.MREC, WeshAdsPolicy.Format.NATIVE)) viewBox(rect, policy.format) else null
        if (policy.format in setOf(WeshAdsPolicy.Format.BANNER, WeshAdsPolicy.Format.MREC, WeshAdsPolicy.Format.NATIVE) &&
            box == null) {
            hideInternal("invalid_slot")
            call.resolve(rejected("INVALID_SLOT"))
            return@onMain
        }
        if (activePlacement == id && overlay != null && remote.permitCached(id, startIoAppId, allowWithoutCloud) && box != null) {
            overlay?.layoutParams = box
            call.resolve(JSObject().put("accepted", true))
            return@onMain
        }
        if (pending || activePlacement != null) {
            call.resolve(rejected("BUSY"))
            return@onMain
        }
        val requestedAt = System.currentTimeMillis()
        if (!WeshAdsPolicy.cooldownPassed(requestedAt, prefs.getLong("last_$id", 0), policy)) {
            call.resolve(rejected("FREQUENCY_LIMIT"))
            return@onMain
        }
        if (WeshAdsPolicy.isFullscreen(policy.format) && !fullscreenBudget(requestedAt)) {
            call.resolve(rejected("FREQUENCY_LIMIT"))
            return@onMain
        }
        pending = true
        val token = ++generation
        thread(isDaemon = true, name = "WESH-ads-config") {
            val permitted = internetValidated() && remote.permit(id, startIoAppId, allowWithoutCloud) && internetValidated()
            main.post {
                if (generation != token) {
                    call.resolve(rejected("CANCELLED"))
                    return@post
                }
                pending = false
                val latest = localReason(id, explicit)
                if (!permitted || latest != null) {
                    call.resolve(rejected(latest ?: "REMOTE_CONFIG_DISABLED"))
                    return@post
                }
                val latestBox = if (box != null) viewBox(rect, policy.format) else null
                if (box != null && latestBox == null) {
                    call.resolve(rejected("INVALID_SLOT"))
                    return@post
                }
                if (!initialize()) {
                    call.resolve(rejected("SDK_INIT_FAILED"))
                    return@post
                }
                if (!commitRequest(id, policy)) {
                    call.resolve(rejected("PERSISTENCE_FAILED"))
                    return@post
                }
                activePlacement = id
                event(id, "loading")
                try {
                    when (policy.format) {
                        WeshAdsPolicy.Format.BANNER, WeshAdsPolicy.Format.MREC -> banner(id, policy.format, latestBox!!)
                        WeshAdsPolicy.Format.NATIVE -> nativeAd(id, latestBox!!)
                        WeshAdsPolicy.Format.INTERSTITIAL, WeshAdsPolicy.Format.REWARDED -> fullscreenAd(id, policy.format)
                    }
                    main.removeCallbacks(safety)
                    main.postDelayed(safety, 500)
                    call.resolve(JSObject().put("accepted", true))
                } catch (_: RuntimeException) {
                    hideInternal("failed")
                    call.resolve(rejected("SDK_ERROR"))
                }
            }
        }
    }

    @PluginMethod
    fun hide(call: PluginCall) = onMain {
        hideInternal("hidden")
        call.resolve()
    }

    private fun initialize(): Boolean {
        if (initialized) return true
        return try {
            // This is reachable only with explicitly configured test mode and local consent.
            StartAppSDK.setTestAdsEnabled(true)
            StartAppSDK.init(activity, startIoAppId)
            StartAppSDK.setUserConsent(activity, "pas", consent().at, false)
            initialized = true
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun fullscreenBudget(now: Long) = WeshAdsPolicy.fullscreenBudget(
        now, prefs.getLong("last_fullscreen", 0), fullscreenSessionRequests,
        prefs.getLong("fullscreen_day", 0), prefs.getInt("fullscreen_day_count", 0)
    )

    private fun commitRequest(id: String, policy: WeshAdsPolicy.Placement): Boolean {
        val now = System.currentTimeMillis()
        val edit = prefs.edit().putLong("last_$id", now)
        val full = WeshAdsPolicy.isFullscreen(policy.format)
        if (full) {
            if (!fullscreenBudget(now)) return false
            val today = WeshAdsPolicy.day(now)
            val count = if (prefs.getLong("fullscreen_day", 0) == today) prefs.getInt("fullscreen_day_count", 0) else 0
            edit.putLong("last_fullscreen", now).putLong("fullscreen_day", today).putInt("fullscreen_day_count", count + 1)
        }
        return edit.commit().also { if (it && full) fullscreenSessionRequests++ }
    }

    private fun viewBox(rect: JSObject?, format: WeshAdsPolicy.Format): FrameLayout.LayoutParams? {
        if (rect == null) return null
        val x = rect.optDouble("x", Double.NaN)
        val y = rect.optDouble("y", Double.NaN)
        val width = rect.optDouble("width", Double.NaN)
        val height = rect.optDouble("height", Double.NaN)
        if (listOf(x, y, width, height).any { !it.isFinite() || it < 0 }) return null
        val minHeight = if (format == WeshAdsPolicy.Format.BANNER) 50 else 250
        val minWidth = if (format == WeshAdsPolicy.Format.BANNER) 320 else 300
        if (width < minWidth || height < minHeight) return null
        val web = bridge.webView
        val container = activity.findViewById<FrameLayout>(android.R.id.content) ?: return null
        if (web.width <= 0 || web.height <= 0 || container.width <= 0 || container.height <= 0) return null
        val scale = context.resources.displayMetrics.density
        val left = (x * scale).roundToInt()
        val top = (y * scale).roundToInt()
        val w = (width * scale).roundToInt()
        val h = (height * scale).roundToInt()
        if (left < 0 || top < 0 || w <= 0 || h <= 0 || left > web.width - w || top > web.height - h) return null
        val webPosition = IntArray(2).also(web::getLocationOnScreen)
        val containerPosition = IntArray(2).also(container::getLocationOnScreen)
        return FrameLayout.LayoutParams(w, h).apply {
            leftMargin = webPosition[0] - containerPosition[0] + left
            topMargin = webPosition[1] - containerPosition[1] + top
        }
    }

    private fun attach(view: View, box: FrameLayout.LayoutParams) {
        val container = activity.findViewById<FrameLayout>(android.R.id.content)
        container.addView(view, box)
        overlay = view
    }

    private fun banner(id: String, format: WeshAdsPolicy.Format, box: FrameLayout.LayoutParams) {
        val token = generation
        val listener = object : BannerListener {
            override fun onReceiveAd(view: View) = onMain {
                if (generation == token && activePlacement == id) event(id, "ready")
            }
            override fun onFailedToReceiveAd(view: View) = onMain {
                if (generation == token && activePlacement == id) hideInternal("no_fill")
            }
            override fun onImpression(view: View) = onMain {
                if (generation == token && activePlacement == id) event(id, "impression")
            }
            override fun onClick(view: View) = Unit
        }
        val view: View = if (format == WeshAdsPolicy.Format.BANNER) Banner(activity, listener)
            else Mrec(activity).apply { setBannerListener(listener) }
        if (generation == token && activePlacement == id) attach(view, box)
    }

    private fun nativeAd(id: String, box: FrameLayout.LayoutParams) {
        val token = generation
        val sdkAd = StartAppNativeAd(activity)
        val options = NativeAdPreferences().setAdsNumber(1).setAutoBitmapDownload(true)
        sdkAd.loadAd(options, object : AdEventListener {
            override fun onReceiveAd(ad: Ad) = onMain {
                if (generation != token || activePlacement != id || localReason(id, false) != null) return@onMain
                val details = sdkAd.nativeAds?.firstOrNull()
                if (details == null) {
                    hideInternal("no_fill")
                    return@onMain
                }
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.WHITE)
                    addView(TextView(activity).apply { text = "Publicidad"; setTextColor(Color.DKGRAY) })
                    details.imageBitmap?.let { image ->
                        addView(ImageView(activity).apply { setImageBitmap(image); adjustViewBounds = true },
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                    }
                    addView(TextView(activity).apply { text = details.title; setTextColor(Color.BLACK) })
                    addView(TextView(activity).apply { text = details.description; setTextColor(Color.DKGRAY); maxLines = 2 })
                }
                attach(card, box)
                details.registerViewForInteraction(card)
                event(id, "ready")
            }

            override fun onFailedToReceiveAd(ad: Ad?) = onMain {
                if (generation == token && activePlacement == id) hideInternal("no_fill")
            }
        })
    }

    private fun fullscreenAd(id: String, format: WeshAdsPolicy.Format) {
        val token = generation
        val ad = StartAppAd(activity)
        fullscreen = ad
        val rewarded = format == WeshAdsPolicy.Format.REWARDED
        var completed = false
        if (rewarded) ad.setVideoListener {
            onMain {
                if (generation == token && activePlacement == id && !completed) {
                    completed = true
                    event(id, "reward_completed")
                }
            }
        }
        ad.loadAd(if (rewarded) StartAppAd.AdMode.REWARDED_VIDEO else StartAppAd.AdMode.AUTOMATIC,
            object : AdEventListener {
                override fun onReceiveAd(received: Ad) = onMain {
                    if (generation != token || activePlacement != id ||
                        localReason(id, true) != null || !remote.permitCached(id, startIoAppId, allowWithoutCloud)) return@onMain
                    fullscreenPresenting = true
                    val showing = ad.showAd(object : AdDisplayListener {
                        override fun adHidden(ad: Ad) = onMain { if (generation == token) hideInternal("hidden") }
                        override fun adDisplayed(ad: Ad) = onMain { if (generation == token) event(id, "impression") }
                        override fun adClicked(ad: Ad) = Unit
                        override fun adNotDisplayed(ad: Ad) = onMain { if (generation == token) hideInternal("no_fill") }
                    })
                    if (!showing) hideInternal("no_fill")
                }
                override fun onFailedToReceiveAd(ad: Ad?) = onMain {
                    if (generation == token && activePlacement == id) hideInternal("no_fill")
                }
            })
    }

    private fun hideInternal(state: String) {
        generation++
        pending = false
        main.removeCallbacks(safety)
        val prior = activePlacement
        activePlacement = null
        val view = overlay
        overlay = null
        if (view is Banner) runCatching { view.hideBanner() }
        if (view is Mrec) runCatching { view.hideBanner() }
        if (view != null) (view.parent as? ViewGroup)?.removeView(view)
        val ad = fullscreen
        fullscreen = null
        fullscreenPresenting = false
        if (ad != null) runCatching { ad.close() }
        if (prior != null) event(prior, state)
    }

    private fun event(placement: String, state: String) {
        notifyListeners("adStateChanged", JSObject().put("placement", placement).put("state", state)
            .put("testMode", testMode))
    }

    private fun rejected(reason: String) = JSObject().put("accepted", false).put("reason", reason)

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
    }

    override fun handleOnResume() = onMain { foreground = true }
    override fun handleOnPause() = onMain {
        foreground = false
        if (!fullscreenPresenting) hideInternal("background")
    }
    override fun handleOnDestroy() = onMain {
        foreground = false
        hideInternal("destroyed")
    }
}
