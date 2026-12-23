package com.wesh.app

import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.PowerPreference

/** WESH Power Engine and Station settings (WESH NEXT §22 and Block F). */
@CapacitorPlugin(name = "WeshPower")
class WeshPowerPlugin : Plugin() {
    @PluginMethod
    fun state(call: PluginCall) {
        val settings = WeshPower.settings(context)
        val reading = WeshPower.reading(context)
        val plan = WeshPower.plan(context)
        call.resolve(JSObject()
            .put("preference", settings.preference.code)
            .put("zero", settings.zero)
            .put("station", settings.station)
            .put("mode", plan.mode.code)
            .put("reason", plan.reason.code)
            .put("level", reading.level)
            .put("charging", reading.charging)
            .put("hot", reading.temperatureC?.let { it >= com.wesh.app.nexus.PowerEngine.HOT_C } == true)
            .put("systemSaver", reading.systemSaver)
            .put("alwaysOn", WeshContinuousService.alwaysOnSettings(context).enabled)
            .put("running", WeshContinuousService.alwaysOnRunning))
    }

    /**
     * preference: auto, saver or max. zero and station are the person's prior consent to WESH Zero
     * and to Station. Station only makes sense with Always On, which it never turns on by itself.
     */
    @PluginMethod
    fun save(call: PluginCall) {
        val current = WeshPower.settings(context)
        val code = call.getString("preference")
        if (code != null && PowerPreference.entries.none { it.code == code }) return call.reject("Preferencia no válida.", "POWER_INVALID")
        val station = call.getBoolean("station", current.station) == true
        if (station && !current.station && !WeshContinuousService.alwaysOnSettings(context).enabled)
            return call.reject("Activa Siempre conectado antes de usar este teléfono como estación.", "POWER_ALWAYS_ON")
        WeshPower.save(context, WeshPower.Settings(
            code?.let(PowerPreference::of) ?: current.preference,
            call.getBoolean("zero", current.zero) == true,
            station,
        ))
        call.resolve()
    }
}
