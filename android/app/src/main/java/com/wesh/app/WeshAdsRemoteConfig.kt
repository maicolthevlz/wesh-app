package com.wesh.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** Anonymous public configuration, never uploads local WESH data. */
internal class WeshAdsRemoteConfig(private val context: Context) {
    private data class Cloud(val url: String)
    private data class Cache(val placement: String, val appId: String, val permitted: Boolean, val expiry: Long)
    @Volatile private var cache: Cache? = null

    /** Absent cloud config allows strictly local developer test mode. Malformed config denies. */
    fun permit(placement: String, appId: String, allowWithoutCloud: Boolean): Boolean {
        val cloud = runCatching { configuration() }.getOrElse { return false } ?: return allowWithoutCloud
        val now = SystemClock.elapsedRealtime()
        cache?.takeIf { it.placement == placement && it.appId == appId && it.expiry > now }?.let { return it.permitted }
        val allowed = runCatching {
            val cfg = fetchConfig(cloud) ?: return@runCatching false
            val global = row(cfg,"global_config","cloud") ?: return@runCatching false
            val gv=global.getJSONObject("value")
            if (!global.optBoolean("enabled",false) || gv.optBoolean("emergencyAdsDisabled",true) ||
                gv.optInt("minimumVersion",100)>100 || gv.optInt("maximumVersion",Int.MAX_VALUE)<100) return@runCatching false
            val ad = row(cfg, "ad_config", "ads") ?: return@runCatching false
            val slot = row(cfg, "ad_placements", placement) ?: return@runCatching false
            val value = ad.getJSONObject("value")
            ad.optBoolean("enabled", false) &&
                value.optString("sdk") == "startio" &&
                value.optString("appId") == appId &&
                value.optBoolean("testMode", false) &&
                value.has("productionEnabled") && !value.optBoolean("productionEnabled", true) &&
                slot.optBoolean("enabled", false) &&
                slot.getJSONObject("value").optBoolean("enabled", false)
        }.getOrDefault(false)
        cache = Cache(placement, appId, allowed, now + if (allowed) 120_000 else 20_000)
        return allowed
    }

    fun permitCached(placement: String, appId: String, allowWithoutCloud: Boolean): Boolean {
        val configured = runCatching { configuration() }.getOrElse { return false } ?: return allowWithoutCloud
        if (configured.url.isBlank()) return false
        return cache?.let {
            it.permitted && it.placement == placement && it.appId == appId &&
                it.expiry > SystemClock.elapsedRealtime()
        } == true
    }

    private fun configuration(): Cloud? {
        val bytes = try {
            context.assets.open("public/cloud-config.json").use { limited(it) }
        } catch (_: java.io.FileNotFoundException) {
            return null
        }
        val config = JSONObject(String(bytes, Charsets.UTF_8))
        val url = config.optString("url", "").trim().trimEnd('/')
        if (url.isEmpty()) return null
        require(Regex("https://[a-z0-9-]+\\.compute\\.[a-z0-9-]+\\.[a-z0-9-]+\\.aws\\.neon\\.tech").matches(url))
        return Cloud(url)
    }

    private fun row(config: JSONObject,table: String,id: String): JSONObject? {
        val rows=config.optJSONArray(table) ?: return null
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.firstOrNull { it.optString("key") == id }
    }
    private fun fetchConfig(cloud: Cloud): JSONObject? {
        val endpoint = "${cloud.url}/config"
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) return null
        val connection = network.openConnection(URL(endpoint)) as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode != 200) return null
            val data = connection.inputStream.use { limited(it) }
            return JSONObject(String(data, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    private fun limited(input: java.io.InputStream): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 65_536)
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
