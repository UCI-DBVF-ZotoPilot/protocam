package com.sam6fa50.protocam

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * AVC encoder capability queries. The codec list is read once per process;
 * individual size/rate answers are memoized, so nothing here runs repeatedly
 * on a capture hot path.
 */
internal object EncoderCapabilities {
    private val videoCapabilities: List<Pair<String, MediaCodecInfo.VideoCapabilities>> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter(MediaCodecInfo::isEncoder)
            .filter { info -> MediaFormat.MIMETYPE_VIDEO_AVC in info.supportedTypes }
            .mapNotNull { info ->
                runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        .videoCapabilities
                        ?.let { capabilities -> info.name to capabilities }
                }.getOrNull()
            }
            .toList()
    }

    private val supportCache = HashMap<Triple<Int, Int, Int>, Boolean>()

    fun supports(resolution: CaptureResolution, fps: Int): Boolean = synchronized(supportCache) {
        supportCache.getOrPut(Triple(resolution.width, resolution.height, fps)) {
            videoCapabilities.any { (_, capabilities) ->
                runCatching {
                    capabilities.areSizeAndRateSupported(
                        resolution.width,
                        resolution.height,
                        fps.toDouble()
                    )
                }.getOrDefault(false)
            }
        }
    }

    /** Why an arbitrary output size is unusable, or null when it is encodable. */
    fun rejectionReason(resolution: CaptureResolution, fps: Int): String? {
        if (supports(resolution, fps)) return null
        val alignment = videoCapabilities.firstOrNull()?.second
            ?: return "no AVC encoder is available"
        return when {
            resolution.width % alignment.widthAlignment != 0 ||
                    resolution.height % alignment.heightAlignment != 0 ->
                "size must be a multiple of ${alignment.widthAlignment}x" +
                        "${alignment.heightAlignment}"
            !alignment.supportedWidths.contains(resolution.width) ||
                    !alignment.supportedHeights.contains(resolution.height) ->
                "size is outside ${alignment.supportedWidths} x ${alignment.supportedHeights}"
            else -> "the AVC encoder cannot sustain ${resolution.label} at $fps FPS"
        }
    }

    /** Rounds an arbitrary size down to the encoder's alignment. */
    fun align(resolution: CaptureResolution): CaptureResolution {
        val capabilities = videoCapabilities.firstOrNull()?.second ?: return resolution
        val width = resolution.width - resolution.width % capabilities.widthAlignment
        val height = resolution.height - resolution.height % capabilities.heightAlignment
        return if (width > 0 && height > 0) CaptureResolution(width, height) else resolution
    }

    fun describe(): String = videoCapabilities.joinToString("; ") { (name, capabilities) ->
        "$name widths=${capabilities.supportedWidths} heights=${capabilities.supportedHeights} " +
                "align=${capabilities.widthAlignment}x${capabilities.heightAlignment} " +
                "bitrate=${capabilities.bitrateRange}"
    }
}
