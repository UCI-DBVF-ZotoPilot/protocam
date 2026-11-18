package com.sam6fa50.protocam.experimental.nativecapture

import android.view.Surface

/**
 * Opt-in diagnostic JNI bridge for a PRIVATE AImageReader hardware-buffer queue.
 *
 * This is an AHardwareBuffer/GPU-import prototype, not the production sink:
 * matched long runs found rare native-reader delivery misses that were absent
 * from both Camera2 sensor results and the Java PRIVATE-reader control.
 */
object NativeTimingReader {
    init {
        System.loadLibrary("protocam_native")
    }

    @JvmStatic
    external fun create(
        width: Int,
        height: Int,
        maxImages: Int,
        expectedFps: Int
    ): Surface?

    @JvmStatic
    external fun release()
}
