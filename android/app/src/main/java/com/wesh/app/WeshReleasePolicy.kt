package com.wesh.app
import android.content.Context
import org.json.JSONObject
/** Experimental lab paths are preserved but default to closed in consumer builds. */
internal object WeshReleasePolicy {
    @Volatile private var cached: Boolean? = null
    fun experimental(context: Context): Boolean = cached ?: synchronized(this) { cached ?: runCatching {
        JSONObject(context.assets.open("public/release-policy.json").bufferedReader().use { it.readText() }).optBoolean("experimental",false)
    }.getOrDefault(false).also { cached=it } }
}
