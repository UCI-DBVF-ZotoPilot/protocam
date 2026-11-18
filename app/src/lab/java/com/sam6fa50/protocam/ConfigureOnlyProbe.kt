package com.sam6fa50.protocam

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executor

/**
 * Objective P1, lab only: asks the camera service and HAL directly whether
 * they accept a stream set, skipping the app-side surface checks in
 * `createCaptureSession` (which reject RAW in high-speed sessions before the
 * service is asked). Calls the framework's own `configureStreamsChecked`, so
 * the service and HAL validate exactly as for a real session. [configure]
 * alone streams nothing; the RAW probe's forced high-speed mode uses it to
 * add RAW to an open high-speed session, then [addTarget] to put RAW in the
 * framework-generated burst.
 */
internal object ConfigureOnlyProbe : LabCameraHooks {
    private fun findMethod(type: Class<*>): Method? {
        var current: Class<*>? = type
        while (current != null) {
            HiddenApiBypass.getDeclaredMethods(current)
                .filterIsInstance<Method>()
                .firstOrNull { it.name == "configureStreamsChecked" }
                ?.let { return it }
            current = current.superclass
        }
        return null
    }

    override fun configure(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        operatingMode: Int,
        sessionParameters: CaptureRequest
    ): String {
        val method = findMethod(device.javaClass)
            ?: return "configureStreamsChecked not found on ${device.javaClass.name}"
        method.isAccessible = true
        val signature = method.parameterTypes.joinToString(",") { it.simpleName }
        val args: Array<Any?> = when (method.parameterTypes.size) {
            5 -> arrayOf(null, outputs, operatingMode, sessionParameters, SystemClock.uptimeMillis())
            4 -> arrayOf(null, outputs, operatingMode, sessionParameters)
            else -> return "unexpected signature ($signature)"
        }
        return try {
            "returned=${method.invoke(device, *args)} signature=($signature)"
        } catch (error: InvocationTargetException) {
            val cause = error.targetException
            "threw=${cause.javaClass.simpleName}: ${cause.message} signature=($signature)"
        } catch (error: ReflectiveOperationException) {
            "reflection failed: ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    /**
     * Adds a target to framework-built requests (their surface set is read
     * when the burst is submitted). Lab only, like the AE-range rewrite.
     */
    override fun addTarget(requests: List<CaptureRequest>, surface: Surface) {
        val field = HiddenApiBypass.getInstanceFields(CaptureRequest::class.java)
            .first { it.name == "mSurfaceSet" }
            .apply { isAccessible = true }
        requests.distinct().forEach { request ->
            @Suppress("UNCHECKED_CAST")
            (field.get(request) as MutableSet<Surface>).add(surface)
        }
    }

    private fun field(owner: Any, name: String): java.lang.reflect.Field? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            HiddenApiBypass.getInstanceFields(type).firstOrNull { it.name == name }?.let {
                it.isAccessible = true
                return it
            }
            type = type.superclass
        }
        return null
    }

    // Lab-only by design: the DEX audit keeps this class out of the Play artifact.
    @SuppressLint("PrivateApi")
    override fun createHighSpeedSession(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        sessionParameters: CaptureRequest,
        executor: Executor,
        callback: CameraCaptureSession.StateCallback
    ): String? {
        val configured = configure(device, outputs, SessionConfiguration.SESSION_HIGH_SPEED, sessionParameters)
        if (!configured.startsWith("returned=true")) return "configure: $configured"
        return try {
            val sessionClass = Class.forName(
                "android.hardware.camera2.impl.CameraConstrainedHighSpeedCaptureSessionImpl"
            )
            val constructor = HiddenApiBypass.getDeclaredMethods(sessionClass)
                .filterIsInstance<Constructor<*>>()
                .maxByOrNull { it.parameterTypes.size }
                ?: return "no constructor on ${sessionClass.name}"
            val deviceExecutor = field(device, "mDeviceExecutor")?.get(device)
                ?: return "mDeviceExecutor not found"
            val characteristics = field(device, "mCharacteristics")?.get(device)
            var executors = 0
            val args = constructor.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> SESSION_ID
                    type == Boolean::class.javaPrimitiveType -> true
                    CameraCaptureSession.StateCallback::class.java.isAssignableFrom(type) -> callback
                    Executor::class.java.isAssignableFrom(type) ->
                        if (executors++ == 0) executor else deviceExecutor
                    type.isInstance(device) -> device
                    type == CameraCharacteristics::class.java -> characteristics
                    else -> null
                }
            }
            constructor.isAccessible = true
            val session = constructor.newInstance(*args.toTypedArray())
            // The device tracks the inner session (the high-speed class wraps one);
            // it closes or replaces that on the next configure.
            // Best effort: on this build the field rejects both session objects.
            // It only routes idle/close callbacks, so capture can proceed without it.
            runCatching {
                val inner = field(session, "mSessionImpl")?.get(session) ?: session
                field(device, "mCurrentSession")?.set(device, inner)
            }.onFailure { error ->
                Log.w(TAG, "> RAW mCurrentSession not set: ${error.message}")
            }
            null
        } catch (error: Throwable) {
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            "session construction failed: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }

    private const val SESSION_ID = 0x5A5A
    private const val TAG = "ProtoCam"
}
