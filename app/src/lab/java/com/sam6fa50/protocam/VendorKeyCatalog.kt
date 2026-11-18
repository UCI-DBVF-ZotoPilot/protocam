package com.sam6fa50.protocam

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Read-only enumeration of every vendor characteristic tag the camera HAL's
 * tag descriptor declares. `CameraCharacteristics.getKeys()` lists a vendor
 * tag only if the HAL advertises it, which hides tables such as custom HFR
 * or sensor-mode lists (objectives P1/P5). This is a second hidden-API use
 * next to the AE-range mutation, but it only reads metadata.
 */
internal object VendorKeyCatalog {
    private const val TAG = "ProtoCam"

    // Lab-only by design: the audit keeps this class out of the Play artifact.
    @SuppressLint("PrivateApi")
    fun characteristicKeys(
        characteristics: CameraCharacteristics
    ): List<CameraCharacteristics.Key<*>> = runCatching {
        // Instance method: the vendor id lives in this camera's native metadata.
        val properties = HiddenApiBypass
            .getInstanceFields(CameraCharacteristics::class.java)
            .first { field -> field.name == "mProperties" }
            .apply { isAccessible = true }
            .get(characteristics)
        val keys = HiddenApiBypass.invoke(
            Class.forName("android.hardware.camera2.impl.CameraMetadataNative"),
            properties,
            "getAllVendorKeys",
            CameraCharacteristics.Key::class.java
        ) as? List<*>
        keys.orEmpty().filterIsInstance<CameraCharacteristics.Key<*>>()
    }.onFailure { error ->
        Log.w(TAG, "> Vendor key enumeration failed: ${error.javaClass.simpleName}: ${error.message}")
    }.getOrDefault(emptyList())

    /** The tag's Java value type (e.g. `int[]`), so experiments set correctly typed values. */
    fun typeName(key: CameraCharacteristics.Key<*>): String? = runCatching {
        val nativeKey = HiddenApiBypass.invoke(CameraCharacteristics.Key::class.java, key, "getNativeKey")
        val type = HiddenApiBypass.invoke(nativeKey.javaClass, nativeKey, "getType") as? Class<*>
        type?.simpleName
    }.getOrNull()
}
