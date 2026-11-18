package com.sam6fa50.protocam

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.provider.Settings

/**
 * Read-only power/thermal/radio/memory snapshot attached to qualification logs
 * so AC, battery, cool, warmed, and airplane-mode cohorts are separable after
 * the fact.
 */
internal object DeviceStateProbe {
    /** Public, permission-free setting; true when airplane mode is on. */
    fun airplaneModeOn(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
    }.getOrDefault(false)

    fun snapshot(context: Context): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temperatureTenthsC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val plugged = when (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
            0 -> "battery"
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "other"
        }
        val batteryManager = context.getSystemService(BatteryManager::class.java)
        val currentUa = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        }.getOrDefault(Int.MIN_VALUE)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val thermalStatus = runCatching { powerManager.currentThermalStatus }.getOrDefault(-1)
        val powerSave = runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        return "power=$plugged, batteryPct=${if (scale > 0) level * 100 / scale else level}, " +
                "batteryTempC=${"%.1f".format(temperatureTenthsC / 10.0)}, " +
                "currentUa=${if (currentUa == Int.MIN_VALUE) "n/a" else currentUa.toString()}, " +
                "thermalStatus=$thermalStatus, powerSave=$powerSave, " +
                "airplaneMode=${if (airplaneModeOn(context)) "on" else "off"}, " +
                "pssKb=${memory.totalPss}"
    }
}

/**
 * On the qualified lab device, cellular modem activity makes the HAL drop single
 * sensor frames on device-calibrated rates; with airplane mode on (Wi-Fi may
 * stay on) matched runs lost nothing (EXPERIMENTS.md, "Airplane-mode A/B").
 * Publicly advertised modes are not flagged: they were nearly immune, and no
 * claim is made for other devices.
 */
internal object RadioAdvisory {
    const val CELLULAR_HINT = "Cellular on: brief frame loss possible (airplane mode avoids it)"

    fun hint(guarantee: CadenceGuarantee, airplaneModeOn: Boolean): String? = when {
        airplaneModeOn -> null
        guarantee == CadenceGuarantee.QUALIFIED_SENSOR_EXACT ||
                guarantee == CadenceGuarantee.QUALIFIED_LINE_QUANTIZED -> CELLULAR_HINT
        else -> null
    }
}
