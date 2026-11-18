package com.sam6fa50.protocam

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri

/**
 * Independent post-finalization check of a recorded take: container
 * dimensions, rotation metadata, first-sample keyframe, zero-based PTS, and
 * sample cadence are read back from the file rather than trusted from the
 * encoder callbacks.
 */
internal object Mp4Verifier {
    data class Report(
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        val mime: String,
        val sampleCount: Long,
        val syncSampleCount: Long,
        val firstPtsUs: Long,
        val lastPtsUs: Long,
        val firstSampleIsSync: Boolean,
        val containerDurationUs: Long,
        val cadence: CadenceMeter.Summary
    ) {
        val startsAtKeyframeAtZero: Boolean
            get() = firstSampleIsSync && firstPtsUs == 0L

        fun compact(): String =
            "container=${width}x$height, rotation=$rotationDegrees, mime=$mime, " +
                    "samples=$sampleCount, syncSamples=$syncSampleCount, " +
                    "firstPtsUs=$firstPtsUs, firstIsSync=$firstSampleIsSync, " +
                    "lastPtsUs=$lastPtsUs, containerDurationUs=$containerDurationUs, " +
                    "ptsMissing=${cadence.missingSlots}, ptsGapEvents=${cadence.gapEvents}, " +
                    "ptsMeanFps=${"%.4f".format(cadence.meanFps)}, " +
                    "ptsDeltaUs=[${cadence.minDeltaNs / 1000},${cadence.maxDeltaNs / 1000}]"
    }

    fun verify(context: Context, uri: Uri, effectiveFps: Double): Report {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val trackIndex = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            }
            val format = extractor.getTrackFormat(trackIndex)
            extractor.selectTrack(trackIndex)
            val meter = CadenceMeter(
                expectedPeriodNs = 1e9 / effectiveFps,
                windowIntervals = Int.MAX_VALUE
            )
            var samples = 0L
            var syncSamples = 0L
            var firstPts = -1L
            var lastPts = -1L
            var firstIsSync = false
            while (true) {
                val pts = extractor.sampleTime
                if (pts < 0L) break
                val sync = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                if (samples == 0L) {
                    firstPts = pts
                    firstIsSync = sync
                }
                if (sync) syncSamples++
                lastPts = pts
                samples++
                meter.add(pts * 1_000L)
                if (!extractor.advance()) break
            }
            return Report(
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT),
                rotationDegrees = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    format.getInteger(MediaFormat.KEY_ROTATION)
                } else {
                    0
                },
                mime = format.getString(MediaFormat.KEY_MIME).orEmpty(),
                sampleCount = samples,
                syncSampleCount = syncSamples,
                firstPtsUs = firstPts,
                lastPtsUs = lastPts,
                firstSampleIsSync = firstIsSync,
                containerDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    -1L
                },
                cadence = meter.summary()
            )
        } finally {
            extractor.release()
        }
    }

    /**
     * Decodes one frame as a player would show it (rotation metadata applied)
     * and runs the test-pattern geometry probe on it. Returns null when the
     * frame holds no test pattern.
     */
    fun probePlaybackGeometry(context: Context, uri: Uri): Pair<String, GeometryProbe.Result?> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val bitmap = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return "no frame decoded" to null
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                return "${bitmap.width}x${bitmap.height}" to
                        GeometryProbe.analyze(pixels, bitmap.width, bitmap.height)
            } finally {
                bitmap.recycle()
            }
        } finally {
            retriever.release()
        }
    }
}
