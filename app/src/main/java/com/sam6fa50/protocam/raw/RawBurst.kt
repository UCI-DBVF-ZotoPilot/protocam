package com.sam6fa50.protocam.raw

import android.graphics.ImageFormat
import android.hardware.camera2.params.SessionConfiguration
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.RawFormats
import com.sam6fa50.protocam.RawProbeRequest

/**
 * A RAW10 burst from the UI: the recording recipe proven by adb (B1b,
 * 1,000 of 1,000 frames at exactly 100 FPS, 0 dropped), without launch
 * extras. RAW10 exists because compression erased most of a faint beacon:
 * 8 Mbps H.264 kept 7-33% of the detector's score and intra-only MJPEG lost
 * 60-70% on 1-3 px LEDs, so measurement takes need uncompressed sensor
 * data. Lab only: the 100 FPS RAW path needs the forced high-speed hook and
 * the lab registry's vendor plan (`CaptureBackendRegistry.rawBurstBackend`).
 */
internal data class RawBurstSettings(
    val seconds: Int = DEFAULT_SECONDS,
    /** Manual exposure (AE off); null lets AE run. */
    val exposureNs: Long? = null,
    val iso: Int? = null
) {
    /** Frames to record: one per slot at 100 FPS, at most [MAX_FRAMES]. */
    val frames: Int get() = (seconds.coerceIn(MIN_SECONDS, MAX_SECONDS) * FPS).coerceAtMost(MAX_FRAMES)

    /** Storage the burst needs, from the full-sensor RAW10 frame bound. */
    val estimatedBytes: Long get() = frames * FRAME_BYTES

    /** The probe request: the adb recipe `BASE --es raw_format raw10 --ei raw_record_frames N`. */
    fun request(cameraId: String) = RawProbeRequest(
        cameraId = cameraId,
        // One second more than the burst, so the recorder reaches its frame count first.
        seconds = seconds.coerceIn(MIN_SECONDS, MAX_SECONDS) + 1,
        format = ImageFormat.RAW10,
        sessionType = SessionConfiguration.SESSION_HIGH_SPEED,
        exposureNs = exposureNs,
        iso = if (exposureNs != null) iso ?: DEFAULT_ISO else iso,
        vendorSpec = null,
        saveDng = false,
        privateSize = PRIVATE_SIZE,
        forceHighSpeed = true,
        privateEncoder = true,
        fps = FPS,
        recordFrames = frames
    )

    companion object {
        const val MIN_SECONDS = 1
        const val MAX_SECONDS = 10
        const val DEFAULT_SECONDS = 5
        const val FPS = 100
        const val MAX_FRAMES = 1000
        const val DEFAULT_ISO = 400
        val PRIVATE_SIZE = CaptureResolution(1280, 720)

        /** Full-sensor RAW10 (4096x3072, row stride 5120) with the recorder's padding bound. */
        val FRAME_BYTES: Long = RawFormats.frameBytesBound(ImageFormat.RAW10, 4096, 3072)
    }
}

/** Live state of a running probe, for the UI. */
internal data class RawProgress(
    val frames: Int = 0,
    val written: Int = 0,
    val dropped: Int = 0,
    /** Largest sensor interval so far; 0 before two frames. */
    val maxDeltaNs: Long = 0L,
    val expectedFrameNs: Long? = null,
    val recordTarget: Int = 0
) {
    /** A sensor interval over 1.5 frame periods means a lost slot. */
    val gapSeen: Boolean
        get() = expectedFrameNs != null && frames > 1 && maxDeltaNs * 2 > expectedFrameNs * 3

    fun describe(freeBytes: Long?): String =
        "RAW10 $written/$recordTarget written, $dropped dropped, " +
                "max gap ${"%.1f".format(maxDeltaNs / 1e6)} ms" +
                (if (gapSeen) " (slot lost)" else "") +
                (freeBytes?.let { ", ${"%.1f".format(it / 1e9)} GB free" } ?: "")
}
