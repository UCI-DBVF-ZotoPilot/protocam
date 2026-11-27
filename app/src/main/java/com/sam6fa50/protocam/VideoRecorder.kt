package com.sam6fa50.protocam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Warm video encoder plus take-oriented MP4 muxing.
 *
 * [outputResolution] is the encoded size. It equals the camera source size on
 * the direct path and is independently chosen on the GPU transform path.
 */
internal class VideoRecorder(
    private val context: Context,
    private val outputResolution: CaptureResolution,
    private val fps: Int,
    effectiveFps: Double,
    callbackHandler: Handler,
    private val listener: Listener,
    /** Experiment overrides (launch extras); defaults reproduce the shipped settings. */
    private val encoder: EncoderSettings = EncoderSettings()
) : AutoCloseable {
    interface Listener {
        fun onRecorderReady()
        fun onRecordingStarted()
        fun onRecordingFinished(uri: Uri?)
        fun onRecorderError(message: String, error: Throwable? = null)

        /** One-window encoder cadence measured from presentation timestamps. */
        fun onEncoderWindow(fps: Double) = Unit

        /**
         * A take ended, on the encoder thread, before [onRecordingFinished]:
         * its statistics, with the file name when the MP4 was saved, else
         * null. Called even while the session is closing.
         */
        fun onTakeEncoded(take: EncodedTakeStats.Summary?) = Unit
    }

    companion object {
        private const val TAG = "ProtoCam"

        fun recommendedBitRate(width: Int, height: Int, fps: Int): Int =
            (width.toLong() * height * fps / 12L)
                .coerceIn(8_000_000L, 100_000_000L)
                .toInt()
    }

    private val stateLock = Any()
    private val codec = MediaCodec.createEncoderByType(encoder.mime)
    val inputSurface: Surface

    private val encoderMeter = CadenceMeter(
        expectedPeriodNs = 1e9 / effectiveFps,
        windowIntervals = fps,
        onGap = { gap ->
            Log.w(
                TAG,
                "> Encoder PTS gap: frame=${gap.sampleIndex}, delta=${gap.deltaNs / 1000} us, " +
                        "inferredMissing=${gap.missingSlots}, " +
                        "sinceFirstMs=${gap.sinceFirstNs / 1_000_000}"
            )
        }
    )

    @Volatile
    var codecErrorCount = 0
        private set

    private var outputFormat: MediaFormat? = null
    private var recordingRequested = false
    private var pendingOrientationHint = 0
    private var pendingFileTag = ""
    private var muxer: MediaMuxer? = null
    private var outputDescriptor: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var trackIndex = -1
    private var firstPresentationTimeUs = -1L
    private var lastNormalizedPresentationTimeUs = -1L
    private var writtenSamples = 0L
    private var waitingForKeyFrame = true
    private val takeStats = EncodedTakeStats()
    private var currentFileName: String? = null
    /** The encoder's last codec-config buffer (SPS/PPS), a fallback for the track format. */
    private var codecConfig: ByteArray? = null
    @Volatile private var negotiatedBitRate: Int? = null

    /** Statistics of the most recently finished take; null before the first. */
    @Volatile var lastTake: EncodedTakeStats.Summary? = null
        private set

    /** Requested bitrate, clamped to the codec's advertised range. */
    private val requestedBitRate: Int = run {
        val wanted = encoder.bitRateFor(
            outputResolution.width,
            outputResolution.height,
            fps,
            recommendedBitRate(outputResolution.width, outputResolution.height, fps)
        )
        val range = runCatching {
            codec.codecInfo.getCapabilitiesForType(encoder.mime).videoCapabilities?.bitrateRange
        }.getOrNull()
        val clamped = range?.clamp(wanted) ?: wanted
        if (clamped != wanted) {
            Log.w(TAG, "> Encoder bitrate $wanted outside codec range $range; using $clamped")
        }
        clamped
    }

    init {
        val width = outputResolution.width
        val height = outputResolution.height
        val format = MediaFormat.createVideoFormat(
            encoder.mime,
            width,
            height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, requestedBitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, encoder.keyFrameIntervalSeconds(fps))
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(fps, 120))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            encoder.qpMax?.let { qp ->
                // Caps the quantizer so faint detail is not rounded away; the
                // codec may ignore these (the output format and take bitrate show it).
                setInteger(MediaFormat.KEY_VIDEO_QP_MAX, qp)
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, qp)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, qp)
            }
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                encoder.rateMode?.value ?: MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            setInteger(
                MediaFormat.KEY_PROFILE,
                if (encoder.codec == EncoderSettings.VideoCodec.HEVC) {
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                } else {
                    encoder.profile?.value ?: MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                }
            )
        }
        if (!encoder.isDefault) {
            Log.d(TAG, "> Encoder overrides: ${encoder.tag()} -> $format")
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.setCallback(EncoderCallback(), callbackHandler)
        codec.start()
    }

    fun encoderSummary(): CadenceMeter.Summary = encoderMeter.summary()

    /**
     * Starts a take. [orientationHintDegrees] is stored as MP4 rotation
     * metadata so players show the take upright; pixels are not rotated.
     */
    fun startRecording(orientationHintDegrees: Int, fileTag: String) {
        synchronized(stateLock) {
            if (recordingRequested) return
            recordingRequested = true
            pendingOrientationHint = ((orientationHintDegrees % 360) + 360) % 360
            pendingFileTag = fileTag
            waitingForKeyFrame = true
            firstPresentationTimeUs = -1L
            lastNormalizedPresentationTimeUs = -1L
            writtenSamples = 0L
            takeStats.reset()
            if (outputFormat != null) startMuxerLocked()
            requestSyncFrameLocked()
        }
    }

    fun stopRecording() {
        synchronized(stateLock) {
            if (!recordingRequested && muxer == null) return
            recordingRequested = false
            finishMuxerLocked()
        }
    }

    override fun close() {
        synchronized(stateLock) {
            recordingRequested = false
            finishMuxerLocked()
        }
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
            // A codec error may have already stopped the component.
        }
        codec.release()
        inputSurface.release()
    }

    private fun startMuxerLocked() {
        if (muxer != null) return
        val format = outputFormat ?: return
        val name = MediaNames.fileName(pendingFileTag, "mp4")
        currentFileName = name
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/ProtoCam"
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        try {
            val uri = requireNotNull(
                context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ) { "MediaStore rejected the video entry" }
            outputUri = uri
            val descriptor = requireNotNull(
                context.contentResolver.openFileDescriptor(uri, "rw")
            ) { "Unable to open the MediaStore video" }
            outputDescriptor = descriptor
            val newMuxer = MediaMuxer(
                descriptor.fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = newMuxer
            newMuxer.setOrientationHint(pendingOrientationHint)
            trackIndex = newMuxer.addTrack(trackFormat(format))
            newMuxer.start()
            listener.onRecordingStarted()
            Log.d(
                TAG,
                "> Recording started: $uri, name=$name, " +
                        "orientationHint=$pendingOrientationHint"
            )
        } catch (error: Exception) {
            recordingRequested = false
            discardOutputLocked()
            listener.onRecorderError("Unable to start recording", error)
            Log.e(TAG, "> Unable to start recording", error)
        }
    }

    /**
     * The track format for the muxer: the encoder's output format, with
     * `csd-0`/`csd-1` filled from the codec-config buffer when it has none.
     * Logs which, since a track without them cannot be finalized.
     */
    private fun trackFormat(format: MediaFormat): MediaFormat {
        val hasCsd = format.containsKey("csd-0")
        val config = codecConfig
        val result = if (!hasCsd && config != null) {
            MediaFormat(format).apply {
                if (encoder.codec == EncoderSettings.VideoCodec.HEVC) {
                    setByteBuffer("csd-0", ByteBuffer.wrap(config))
                } else {
                    CodecConfig.avcCsd(config)?.let { (sps, pps) ->
                        setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                        setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    }
                }
            }
        } else {
            format
        }
        fun size(key: String) = if (result.containsKey(key)) result.getByteBuffer(key)?.remaining() else null
        Log.d(
            TAG,
            "> Muxer track: csd-0=${size("csd-0")}B, csd-1=${size("csd-1")}B, " +
                    "source=${if (hasCsd) "format" else if (result !== format) "codec-config" else "missing"}, " +
                    "codecConfig=${config?.size}B"
        )
        return result
    }

    private fun writeSampleLocked(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val activeMuxer = muxer ?: return
        if (!recordingRequested || info.size <= 0) return
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        if (waitingForKeyFrame) {
            if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
            waitingForKeyFrame = false
            firstPresentationTimeUs = info.presentationTimeUs
        }

        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val normalizedPresentationTimeUs =
            (info.presentationTimeUs - firstPresentationTimeUs).coerceAtLeast(0L)
        val normalizedInfo = MediaCodec.BufferInfo().apply {
            set(
                info.offset,
                info.size,
                normalizedPresentationTimeUs,
                info.flags
            )
        }
        activeMuxer.writeSampleData(trackIndex, buffer, normalizedInfo)
        lastNormalizedPresentationTimeUs = normalizedPresentationTimeUs
        takeStats.add(
            info.size,
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
            sourcePtsUs = info.presentationTimeUs,
            containerPtsUs = normalizedPresentationTimeUs
        )
        writtenSamples++
    }

    private fun finishMuxerLocked() {
        val activeMuxer = muxer ?: return
        muxer = null
        val completedSamples = writtenSamples
        // The final sample PTS is approximately one frame short of the track
        // duration, so include one nominal frame period.
        val completedDurationUs = lastNormalizedPresentationTimeUs
            .takeIf { it >= 0L }
            ?.plus(1_000_000L / fps)
            ?: 0L
        var validOutput = completedSamples > 0
        try {
            activeMuxer.stop()
        } catch (error: RuntimeException) {
            validOutput = false
            Log.e(TAG, "> Unable to finalize recording", error)
        } finally {
            activeMuxer.release()
            outputDescriptor?.close()
            outputDescriptor = null
        }

        val uri = outputUri
        outputUri = null
        trackIndex = -1
        firstPresentationTimeUs = -1L
        lastNormalizedPresentationTimeUs = -1L
        waitingForKeyFrame = true
        writtenSamples = 0L
        val summary = takeStats.summary(
            completedDurationUs,
            requestedBitRate,
            negotiatedBitRate,
            fileName = currentFileName.takeIf { uri != null && validOutput }
        )
        lastTake = summary
        Log.d(TAG, "> Take encoded: ${summary.describe()}")
        runCatching { listener.onTakeEncoded(summary.takeIf { it.fileName != null }) }
            .onFailure { Log.e(TAG, "> Take listener failed", it) }
        if (uri != null && validOutput) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
            Log.d(
                TAG,
                "> Recording saved: $uri, samples=$completedSamples, " +
                        "nominalDurationUs=$completedDurationUs"
            )
            listener.onRecordingFinished(uri)
        } else {
            uri?.let { context.contentResolver.delete(it, null, null) }
            listener.onRecordingFinished(null)
        }
    }

    private fun discardOutputLocked() {
        try {
            muxer?.release()
        } catch (_: RuntimeException) {
            // Best effort after an incomplete muxer setup.
        }
        muxer = null
        outputDescriptor?.close()
        outputDescriptor = null
        outputUri?.let { context.contentResolver.delete(it, null, null) }
        outputUri = null
        trackIndex = -1
    }

    private fun requestSyncFrameLocked() {
        try {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (error: IllegalStateException) {
            Log.w(TAG, "> Encoder rejected sync-frame request", error)
        }
    }

    private inner class EncoderCallback : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo
        ) {
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    codec.getOutputBuffer(index)?.let { buffer ->
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size).also { buffer.get(it) }
                        synchronized(stateLock) { codecConfig = bytes }
                        Log.d(TAG, "> Encoder codec config: ${bytes.size} bytes")
                    }
                }
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val window = encoderMeter.add(info.presentationTimeUs * 1_000L)
                    if (window != null) {
                        Log.d(
                            TAG,
                            ("> Encoder delivery FPS=%.3f, PTS delta=[%d,%d] us, " +
                                    "output=%s").format(
                                window.fps,
                                window.minDeltaNs / 1_000L,
                                window.maxDeltaNs / 1_000L,
                                outputResolution.tag
                            )
                        )
                        listener.onEncoderWindow(window.fps)
                    }

                    codec.getOutputBuffer(index)?.let { buffer ->
                        synchronized(stateLock) {
                            writeSampleLocked(buffer, info)
                        }
                    }
                }
            } catch (error: Exception) {
                synchronized(stateLock) {
                    recordingRequested = false
                    finishMuxerLocked()
                }
                listener.onRecorderError("Video encoding failed", error)
                Log.e(TAG, "> Video encoding failed", error)
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false)
                } catch (_: IllegalStateException) {
                    // The codec was stopped while this callback was queued.
                }
            }
        }

        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            codecErrorCount++
            synchronized(stateLock) {
                recordingRequested = false
                finishMuxerLocked()
            }
            listener.onRecorderError("Video encoder failed", error)
            Log.e(TAG, "> Video encoder failed", error)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            synchronized(stateLock) {
                outputFormat = format
                if (recordingRequested) startMuxerLocked()
            }
            listener.onRecorderReady()
            Log.d(TAG, "> Video encoder output format: $format")
            negotiatedBitRate = format.integerOrNull(MediaFormat.KEY_BIT_RATE)
            val requestedBitrate = requestedBitRate
            Log.d(
                TAG,
                "> Encoder negotiated: output=${outputResolution.tag}, fps=$fps, " +
                        "mime=${format.getString(MediaFormat.KEY_MIME)}, " +
                        "bitrate=${format.integerOrNull(MediaFormat.KEY_BIT_RATE)}, " +
                        "profile=${format.integerOrNull(MediaFormat.KEY_PROFILE)}, " +
                        "level=${format.integerOrNull(MediaFormat.KEY_LEVEL)}, " +
                        "requestedBitrate=$requestedBitrate, bitsPerPixelFrame=${
                            "%.3f".format(requestedBitrate.toDouble() / (outputResolution.area * fps))
                        }, mbps=${(requestedBitrate / 1e6).roundToInt()}, " +
                        "keyFrameIntervalS=${encoder.keyFrameIntervalSeconds(fps)}, " +
                        "qpMax=${format.integerOrNull(MediaFormat.KEY_VIDEO_QP_MAX)}" +
                        (if (encoder.isDefault) "" else ", overrides=${encoder.tag()}")
            )
        }
    }

    private fun MediaFormat.integerOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
}
