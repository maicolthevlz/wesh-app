package com.wesh.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.wesh.app.nexus.PowerEngine
import com.wesh.app.nexus.PowerPlan
import com.wesh.app.nexus.PowerPreference
import com.wesh.app.nexus.PowerReading

/**
 * WESH Power Engine and Station on Android: the person's choices, the battery as the phone reports
 * it, and the plan the background service follows. See [PowerEngine] for the rules.
 */
object WeshPower {
    private const val PREFERENCE = "preference"
    private const val ZERO = "zero"
    private const val STATION = "station"
    private const val CACHE_MS = 10_000L

    data class Settings(val preference: PowerPreference, val zero: Boolean, val station: Boolean)

    @Volatile private var cached: Pair<Long, PowerPlan>? = null

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("wesh_power", Context.MODE_PRIVATE)

    fun settings(context: Context): Settings = preferences(context).let {
        Settings(PowerPreference.of(it.getString(PREFERENCE, null)), it.getBoolean(ZERO, false), it.getBoolean(STATION, false))
    }

    fun save(context: Context, settings: Settings) {
        preferences(context).edit()
            .putString(PREFERENCE, settings.preference.code)
            .putBoolean(ZERO, settings.zero)
            .putBoolean(STATION, settings.station)
            .commit()
        cached = null
        WeshPulse.refresh(context)
    }

    /** The battery as the phone reports it now. Nothing here is stored or sent anywhere. */
    fun reading(context: Context): PowerReading {
        val battery = context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val tenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val temperature = if (tenths == Int.MIN_VALUE) null else tenths / 10f
        val saver = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        return PowerReading(percent, plugged, temperature, saver)
    }

    /** The plan for the background radio, read again at most every few seconds. */
    fun plan(context: Context): PowerPlan {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - it.first < CACHE_MS }?.let { return it.second }
        val settings = settings(context)
        val plan = PowerEngine.plan(settings.preference, reading(context), settings.zero, settings.station)
        cached = now to plan
        return plan
    }
}
