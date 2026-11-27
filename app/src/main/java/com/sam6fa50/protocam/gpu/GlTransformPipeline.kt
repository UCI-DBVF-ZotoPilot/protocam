package com.sam6fa50.protocam.gpu

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.graphics.createBitmap
import com.sam6fa50.protocam.Affine2
import com.sam6fa50.protocam.CadenceMeter
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.GeometryProbe
import com.sam6fa50.protocam.MinMaxMean
import com.sam6fa50.protocam.OutputSpec
import com.sam6fa50.protocam.FieldOfViewDegrees
import com.sam6fa50.protocam.SurfaceTextureMatrix
import com.sam6fa50.protocam.TextureOrientation
import com.sam6fa50.protocam.emulation.GeometryMesh
import com.sam6fa50.protocam.emulation.PhotometricSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Timestamp-preserving GPU transform between a legal Camera2 source and an
 * independently sized encoder surface.
 *
 * ```
 * camera -> SurfaceTexture (source size)
 *        -> geometry pass: crop/scale/rotate/mirror -> output-size texture
 *        -> photometric pass (emulation profile, effects)
 *             -> encoder EGL surface (eglPresentationTimeANDROID = sensor timestamp)
 *             -> preview EGL surface (throttled) and snapshots
 * ```
 *
 * The preview and snapshots draw from the same output-size texture as the
 * encoder, so they show exactly what is recorded. The photometric pass works
 * in output-pixel space, so anything it adds is identical in every target.
 * Only public EGL/GLES/SurfaceTexture APIs are used.
 *
 * The camera connects to a SurfaceTexture in asynchronous mode: if this
 * thread falls behind, the camera never blocks; frames are replaced in the
 * one-slot queue. Backlog therefore shows up as missing input timestamps,
 * which [stats] reports as dropped frames.
 */
internal class GlTransformPipeline(
    private val source: CaptureResolution,
    private val output: OutputSpec,
    encoderSurface: Surface,
    private val fps: Int,
    effectiveFps: Double,
    /** The source stream's field of view; enables camera-model geometry for profiles. */
    private val sourceFov: FieldOfViewDegrees?,
    private val listener: Listener,
    /** Deliberate GL-thread stalls, to test drop provenance; null in normal use. */
    private val stress: GpuStress? = null
) {
    interface Listener {
        fun onPipelineError(message: String, error: Throwable?)
    }

    data class Stats(
        val input: CadenceMeter.Summary,
        /** CPU timing per phase and slow-frame causes on the GL thread. */
        val frames: GpuFrameStats.Summary,
        /** GPU time per pass from GL timer queries, or null without the extension. */
        val gpuGeometryNs: MinMaxMean?,
        val gpuEncoderNs: MinMaxMean?,
        val gpuPreviewNs: MinMaxMean?
    ) {
        fun compact(): String =
            "gpuFrames=${frames.frames}, gpuInputMissing=${input.missingSlots}, " +
                    "gpuInputFps=${"%.3f".format(input.meanFps)}, ${frames.compact()}, " +
                    "gpuGeometryNs=${gpuGeometryNs?.compact() ?: "no-timer-query"}, " +
                    "gpuEncoderNs=${gpuEncoderNs?.compact() ?: "no-timer-query"}, " +
                    "gpuPreviewNs=${gpuPreviewNs?.compact() ?: "no-timer-query"}"
    }

    companion object {
        private const val TAG = "ProtoCam"
        private const val PREVIEW_MAX_FPS = 30
        private const val PREVIEW_PROBE_SETTLE_FRAMES = 40
    }

    private val thread = HandlerThread("ProtoCam-GL", Process.THREAD_PRIORITY_URGENT_DISPLAY)
    private val handler: Handler
    private val expectedPeriodNs = 1e9 / effectiveFps
    private val outputWidth = output.resolution.width
    private val outputHeight = output.resolution.height

    /** Camera-facing surface at the legal source size. Valid until [release]. */
    val inputSurface: Surface

    private val egl = EglCore()
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var geometryProgram = 0
    private var photometricProgram = 0
    private var textureId = 0
    private var geometryFbo = 0
    private var geometryTexture = 0
    private var inputTexture: SurfaceTexture? = null
    private var createdInputSurface: Surface? = null
    private lateinit var quad: FloatBuffer

    // Geometry program locations and mesh buffers.
    private var gPos = 0
    private var gImg = 0
    private var gCrop = 0
    private var gSrcSize = 0
    private var gPattern = 0
    private var gTex = 0

    // Photometric program locations.
    private var pPos = 0
    private var pOutFromTarget = 0
    private var pFlipY = 0
    private var pImage = 0
    private var pMono = 0
    private var pMonoWeights = 0
    private val photometric = PhotometricSettings.from(output.effect, output.profile)
    private val mesh = GeometryMesh.forOutput(source, output, sourceFov)
    private lateinit var meshPositions: FloatBuffer
    private lateinit var meshImage: FloatBuffer
    private lateinit var meshIndices: ShortBuffer

    private val stMatrix = FloatArray(16)
    private val lastStMatrix = FloatArray(16)
    private var textureOrientation = TextureOrientation.IDENTITY
    private val identityMat3 = Affine2.IDENTITY.toMat3()

    private var previewWidth = 0
    private var previewHeight = 0
    private var previewOutFromTarget = identityMat3
    private val previewInterval = maxOf(1, (fps + PREVIEW_MAX_FPS - 1) / PREVIEW_MAX_FPS)

    private val inputMeter = CadenceMeter(
        expectedPeriodNs = expectedPeriodNs,
        windowIntervals = fps,
        onGap = { gap ->
            Log.w(
                TAG,
                "> GPU input timestamp gap (a sensor skip, or a frame replaced before " +
                        "the GPU consumed it): frame=${gap.sampleIndex}, " +
                        "delta=${gap.deltaNs} ns, inferredMissing=${gap.missingSlots}"
            )
        }
    )
    private var geometryTimer: GpuTimer? = null
    private var encoderTimer: GpuTimer? = null
    private var previewTimer: GpuTimer? = null
    private val frameStats = GpuFrameStats(expectedPeriodNs)
    private val phaseNs = LongArray(GpuFrameStats.Phase.entries.size)
    private var frameCounter = 0L

    // Asynchronous snapshot (FBO + pixel-pack buffer + fence) so a photo does
    // not stall the encode path with a synchronous glReadPixels.
    private var snapshotCallback: ((Bitmap?) -> Unit)? = null
    private var snapshotFbo = 0
    private var snapshotTexture = 0
    private var snapshotPbo = 0
    private var snapshotSync = 0L
    private var snapshotFramesWaited = 0
    private var snapshotCopyInFlight = false
    private var glReleased = false

    private var previewProbeCountdown = 0
    private var previewProbeExpectedRotation = 0

    @Volatile
    private var released = false
    private var errorReported = false

    init {
        thread.start()
        handler = Handler(thread.looper)
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try {
                initializeGl(encoderSurface)
            } catch (error: Throwable) {
                failure = error
            } finally {
                ready.countDown()
            }
        }
        if (!ready.await(5, TimeUnit.SECONDS)) {
            thread.quitSafely()
            throw IllegalStateException("GPU pipeline initialization timed out")
        }
        failure?.let { error ->
            handler.post { releaseGl() }
            thread.quitSafely()
            throw IllegalStateException("GPU pipeline initialization failed", error)
        }
        inputSurface = requireNotNull(createdInputSurface)
        Log.d(
            TAG,
            "> GPU transform pipeline ready: source=${source.tag}, " +
                    "output=${output.resolution.tag}, rotation=${output.rotationDegrees}, " +
                    "mirror=${output.mirror}, scale=${output.scaleMode}, " +
                    "effect=${output.effect}, profile=${output.profile?.compact() ?: "none"}, " +
                    "monoWeights=${photometric.monoWeights ?: "colour"}, " +
                    "testPattern=${output.testPattern}, geometry=${mesh.description}"
        )
    }

    /**
     * Attaches (or with null, detaches) the on-screen preview target. Blocks
     * briefly so the EGL surface is gone before the caller lets the
     * SurfaceTexture be destroyed.
     *
     * [outFromTarget] maps normalized view positions to normalized output
     * image positions (rotation for the display plus a uniform fit).
     */
    fun setPreviewTarget(
        texture: SurfaceTexture?,
        width: Int,
        height: Int,
        outFromTarget: Affine2
    ) {
        if (released) return
        val done = CountDownLatch(1)
        handler.post {
            try {
                destroyPreviewSurface()
                if (texture != null && width > 0 && height > 0) {
                    previewEgl = egl.windowSurface(texture)
                    if (previewEgl == EGL14.EGL_NO_SURFACE) {
                        Log.w(TAG, "> GPU preview surface unavailable: ${egl.error()}")
                    } else {
                        egl.makeCurrent(previewEgl)
                        // Never let preview vsync throttle the encode path.
                        egl.setSwapInterval(0)
                        egl.makeCurrent(encoderEgl)
                    }
                    previewWidth = width
                    previewHeight = height
                    previewOutFromTarget = outFromTarget.toMat3()
                }
            } catch (error: Throwable) {
                Log.w(TAG, "> GPU preview target change failed", error)
            } finally {
                done.countDown()
            }
        }
        done.await(1, TimeUnit.SECONDS)
    }

    /**
     * Test-pattern runs only: after a short settle, renders the preview pass
     * off-screen and logs whether the on-screen geometry is upright and
     * round. This validates the preview mapping from numbers alone, so no
     * screen capture (which could expose notifications) is ever needed.
     */
    fun requestPreviewProbe(expectedRotation: Int) {
        if (released || !output.testPattern) return
        handler.post {
            previewProbeExpectedRotation = expectedRotation
            previewProbeCountdown = PREVIEW_PROBE_SETTLE_FRAMES
        }
    }

    /** Updates only the view-to-output mapping (display rotation or resize). */
    fun setPreviewTransform(outFromTarget: Affine2) {
        if (released) return
        handler.post { previewOutFromTarget = outFromTarget.toMat3() }
    }

    /**
     * Captures the next output frame without rotating or stalling the
     * encoder. The callback runs on a worker (or the GL thread on failure)
     * with a bitmap the receiver owns, or null on failure.
     */
    fun requestSnapshot(callback: (Bitmap?) -> Unit) {
        if (released) {
            callback(null)
            return
        }
        handler.post {
            if (snapshotCallback != null || snapshotCopyInFlight) {
                callback(null)
            } else {
                snapshotCallback = callback
                snapshotFramesWaited = -1
            }
        }
    }

    fun stats(): Stats = Stats(
        input = inputMeter.summary(),
        frames = frameStats.summary(),
        gpuGeometryNs = geometryTimer?.elapsedNs,
        gpuEncoderNs = encoderTimer?.elapsedNs,
        gpuPreviewNs = previewTimer?.elapsedNs
    )

    /** Stops rendering and frees all EGL state. Call after the camera has closed. */
    fun release() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        handler.post {
            try {
                releaseGl()
            } finally {
                done.countDown()
            }
        }
        done.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun initializeGl(encoderSurface: Surface) {
        egl.initialize()
        encoderEgl = egl.windowSurface(encoderSurface)
        check(encoderEgl != EGL14.EGL_NO_SURFACE) { "Encoder EGL surface failed: ${egl.error()}" }
        check(egl.makeCurrent(encoderEgl)) { "eglMakeCurrent failed: ${egl.error()}" }

        geometryProgram = Shaders.program(Shaders.GEOMETRY_VERTEX, Shaders.GEOMETRY_FRAGMENT)
        gPos = GLES20.glGetAttribLocation(geometryProgram, "aPos")
        gImg = GLES20.glGetAttribLocation(geometryProgram, "aImg")
        gCrop = GLES20.glGetUniformLocation(geometryProgram, "uCrop")
        gSrcSize = GLES20.glGetUniformLocation(geometryProgram, "uSrcSize")
        gPattern = GLES20.glGetUniformLocation(geometryProgram, "uPattern")
        gTex = GLES20.glGetUniformLocation(geometryProgram, "uTex")

        photometricProgram = Shaders.program(Shaders.PHOTOMETRIC_VERTEX, Shaders.PHOTOMETRIC_FRAGMENT)
        pPos = GLES20.glGetAttribLocation(photometricProgram, "aPos")
        pOutFromTarget = GLES20.glGetUniformLocation(photometricProgram, "uOutFromTarget")
        pFlipY = GLES20.glGetUniformLocation(photometricProgram, "uFlipY")
        pImage = GLES20.glGetUniformLocation(photometricProgram, "uImage")
        pMono = GLES20.glGetUniformLocation(photometricProgram, "uMono")
        pMonoWeights = GLES20.glGetUniformLocation(photometricProgram, "uMonoWeights")

        quad = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
                position(0)
            }
        meshPositions = floatBuffer(mesh.positions)
        meshImage = floatBuffer(mesh.imagePositions)
        meshIndices = ByteBuffer.allocateDirect(mesh.indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(mesh.indices)
                position(0)
            }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        val texture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(source.width, source.height)
            setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        }
        inputTexture = texture
        createdInputSurface = Surface(texture)

        createGeometryTarget()

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        // Constant uniforms. Only the crop (geometry) and the target mapping
        // (photometric) change after this.
        GLES20.glUseProgram(geometryProgram)
        GLES20.glUniform1i(gTex, 0)
        GLES20.glUniform2f(gSrcSize, source.width.toFloat(), source.height.toFloat())
        GLES20.glUniform1f(gPattern, if (output.testPattern) 1f else 0f)
        GLES20.glUniform4f(gCrop, 0f, 0f, 1f, 1f)
        GLES20.glUseProgram(photometricProgram)
        GLES20.glUniform1i(pImage, 1)
        val weights = photometric.monoWeights
        GLES20.glUniform1f(pMono, if (weights != null) 1f else 0f)
        if (weights != null) {
            GLES20.glUniform3f(pMonoWeights, weights.first, weights.second, weights.third)
        }

        if (GLES20.glGetString(GLES20.GL_EXTENSIONS)?.contains(GpuTimer.EXTENSION) == true) {
            geometryTimer = GpuTimer()
            encoderTimer = GpuTimer()
            previewTimer = GpuTimer()
        }
        Log.d(TAG, "> GPU timer queries: ${if (encoderTimer != null) "on" else "unavailable"}")
    }

    private fun onFrameAvailable() {
        if (released) return
        val texture = inputTexture ?: return
        val startNs = System.nanoTime()
        phaseNs.fill(0L)
        try {
            texture.updateTexImage()
            var markNs = System.nanoTime()
            phaseNs[GpuFrameStats.Phase.LATCH.ordinal] = markNs - startNs
            val timestampNs = texture.timestamp
            texture.getTransformMatrix(stMatrix)
            if (!stMatrix.contentEquals(lastStMatrix)) {
                stMatrix.copyInto(lastStMatrix)
                textureOrientation = SurfaceTextureMatrix.decode(stMatrix)
                GLES20.glUseProgram(geometryProgram)
                GLES20.glUniform4f(
                    gCrop,
                    textureOrientation.cropLeft.toFloat(),
                    textureOrientation.cropTop.toFloat(),
                    textureOrientation.cropWidth.toFloat(),
                    textureOrientation.cropHeight.toFloat()
                )
                Log.d(
                    TAG,
                    "> GPU input texture matrix: ${stMatrix.joinToString(",") { "%.4f".format(it) }}" +
                            " -> $textureOrientation"
                )
            }
            val window = inputMeter.add(timestampNs)
            val frameIndex = frameCounter++

            // Geometry into the output-size texture, then the photometric pass
            // onto the encoder surface, stamped with the sensor timestamp. No
            // glFinish: the timer queries measure GPU time without a stall.
            geometryTimer.timed { renderGeometry() }
            encoderTimer.timed { drawOutput(outputWidth, outputHeight, identityMat3, 1f) }
            egl.setPresentationTime(encoderEgl, timestampNs)
            markNs = phase(GpuFrameStats.Phase.RENDER, markNs)
            if (!egl.swap(encoderEgl)) {
                reportError("Encoder surface rejected a frame: ${egl.error()}", null)
                return
            }
            markNs = phase(GpuFrameStats.Phase.SWAP, markNs)

            if (snapshotCallback != null) {
                serviceSnapshot()
                markNs = phase(GpuFrameStats.Phase.SNAPSHOT, markNs)
            }

            val previewFrame = previewEgl != EGL14.EGL_NO_SURFACE && frameIndex % previewInterval == 0L
            if (previewFrame) {
                if (egl.makeCurrent(previewEgl)) {
                    previewTimer.timed {
                        drawOutput(previewWidth, previewHeight, previewOutFromTarget, 1f)
                    }
                    egl.swap(previewEgl)
                }
                egl.makeCurrent(encoderEgl)
                markNs = phase(GpuFrameStats.Phase.PREVIEW, markNs)
            }

            if (previewProbeCountdown > 0 && --previewProbeCountdown == 0) runPreviewProbe()

            stress?.let { load ->
                if (load.everyFrames > 0 && frameIndex > 0 && frameIndex % load.everyFrames == 0L) {
                    Thread.sleep(load.sleepMs.toLong())
                    markNs = phase(GpuFrameStats.Phase.STRESS, markNs)
                }
            }

            val frameNs = System.nanoTime() - startNs
            // Sensor timestamps use the elapsed-realtime clock on REALTIME
            // devices; elsewhere this latency is only a relative indicator.
            val latencyNs = SystemClock.elapsedRealtimeNanos() - timestampNs
            geometryTimer?.collect()
            encoderTimer?.collect()
            previewTimer?.collect()
            frameStats.record(timestampNs, frameNs, phaseNs, latencyNs, previewFrame)?.let { spike ->
                if (frameStats.shouldLog(spike)) Log.w(TAG, "> GPU slow frame: ${spike.describe()}")
            }
            if (window != null) {
                Log.d(
                    TAG,
                    ("> GPU input FPS=%.3f, timestamp delta=[%d,%d] ns, source=%s, output=%s")
                        .format(
                            window.fps,
                            window.minDeltaNs,
                            window.maxDeltaNs,
                            source.tag,
                            output.resolution.tag
                        )
                )
            }
        } catch (error: Throwable) {
            reportError("GPU transform failed", error)
        }
    }

    /** Adds the time since [sinceNs] to [phase]; returns now. */
    private fun phase(phase: GpuFrameStats.Phase, sinceNs: Long): Long {
        val now = System.nanoTime()
        phaseNs[phase.ordinal] += now - sinceNs
        return now
    }

    /** Camera texture -> output-size geometry texture (crop, scale, rotation, mirror). */
    private fun renderGeometry() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, geometryFbo)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        GLES20.glUseProgram(geometryProgram)
        GLES20.glEnableVertexAttribArray(gPos)
        GLES20.glVertexAttribPointer(gPos, 2, GLES20.GL_FLOAT, false, 0, meshPositions)
        GLES20.glEnableVertexAttribArray(gImg)
        GLES20.glVertexAttribPointer(gImg, 2, GLES20.GL_FLOAT, false, 0, meshImage)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, mesh.indices.size, GLES20.GL_UNSIGNED_SHORT, meshIndices)
        // The photometric program reuses attribute slots; leave only its own enabled.
        GLES20.glDisableVertexAttribArray(gImg)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }

    /**
     * Geometry texture -> the bound target through the photometric pass.
     * [outFromTarget] maps target positions to output positions: identity
     * for the encoder and snapshots, the display fit for the preview.
     */
    private fun drawOutput(width: Int, height: Int, outFromTarget: FloatArray, flipY: Float) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(photometricProgram)
        bindQuad(pPos)
        GLES20.glUniformMatrix3fv(pOutFromTarget, 1, false, outFromTarget, 0)
        GLES20.glUniform1f(pFlipY, flipY)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, geometryTexture)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun bindQuad(location: Int) {
        GLES20.glEnableVertexAttribArray(location)
        GLES20.glVertexAttribPointer(location, 2, GLES20.GL_FLOAT, false, 0, quad)
    }

    private fun createGeometryTarget() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        geometryTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, geometryTexture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outputWidth, outputHeight, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        // Linear: the preview scales this texture to the view.
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glGenFramebuffers(1, ids, 0)
        geometryFbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, geometryFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, geometryTexture, 0
        )
        check(
            GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        ) { "Geometry framebuffer incomplete" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun serviceSnapshot() {
        val callback = snapshotCallback ?: return
        try {
            if (snapshotFramesWaited < 0) {
                ensureSnapshotTargets()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFbo)
                // Flip so the first row read back is the top row of the image.
                drawOutput(outputWidth, outputHeight, identityMat3, -1f)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, snapshotPbo)
                GLES30.glReadPixels(
                    0,
                    0,
                    outputWidth,
                    outputHeight,
                    GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE,
                    0
                )
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                snapshotSync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
                GLES20.glFlush()
                snapshotFramesWaited = 0
                return
            }
            snapshotFramesWaited++
            val status = GLES30.glClientWaitSync(snapshotSync, 0, 0L)
            val ready = status == GLES30.GL_ALREADY_SIGNALED ||
                    status == GLES30.GL_CONDITION_SATISFIED
            if (!ready && snapshotFramesWaited < fps) return
            GLES30.glDeleteSync(snapshotSync)
            snapshotSync = 0L
            snapshotCallback = null

            val byteCount = outputWidth * outputHeight * 4
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, snapshotPbo)
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                byteCount,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            if (mapped == null) {
                callback(null)
                return
            }
            // Copying 10-33 MB on this thread costs a camera frame (measured:
            // a dropped slot ~40 ms after a photo at 2580x1080). The mapped
            // memory stays valid until unmapped, so a worker copies it while
            // rendering continues, then this thread unmaps.
            snapshotCopyInFlight = true
            Thread({
                val bitmap = try {
                    mapped.order(ByteOrder.nativeOrder())
                    createBitmap(outputWidth, outputHeight).apply { copyPixelsFromBuffer(mapped) }
                } catch (error: Throwable) {
                    Log.e(TAG, "> GPU snapshot copy failed", error)
                    null
                }
                handler.post {
                    snapshotCopyInFlight = false
                    if (!glReleased) {
                        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, snapshotPbo)
                        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                    }
                }
                callback(bitmap)
            }, "ProtoCam-Snapshot").start()
        } catch (error: Throwable) {
            Log.e(TAG, "> GPU snapshot failed", error)
            snapshotCallback = null
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            callback(null)
        }
    }

    /** Synchronous and test-only; cadence during the probe frame is irrelevant. */
    private fun runPreviewProbe() {
        if (previewWidth <= 0 || previewHeight <= 0) return
        val width = previewWidth / 2
        val height = previewHeight / 2
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST
        )
        GLES20.glGenFramebuffers(1, ids, 0)
        val framebuffer = ids[0]
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texture, 0
            )
            // Same mapping as the on-screen preview pass; flipped so row 0 is the top.
            drawOutput(width, height, previewOutFromTarget, -1f)
            val pixels = ByteBuffer.allocateDirect(width * height * 4)
                .order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(
                0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels
            )
            val argb = IntArray(width * height) { index ->
                val offset = index * 4
                val r = pixels.get(offset).toInt() and 0xFF
                val g = pixels.get(offset + 1).toInt() and 0xFF
                val b = pixels.get(offset + 2).toInt() and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            val result = GeometryProbe.analyze(argb, width, height)
            val ok = result != null && result.isRound() &&
                    result.rotationDegrees == previewProbeExpectedRotation &&
                    result.mirrored == output.mirror
            Log.i(
                TAG,
                "> GPU preview geometry: view=${previewWidth}x$previewHeight, " +
                        "probe=${width}x$height, ${result?.compact() ?: "no pattern found"}, " +
                        "expectedRotation=$previewProbeExpectedRotation, previewOk=$ok"
            )
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        }
    }

    private fun ensureSnapshotTargets() {
        if (snapshotFbo != 0) return
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        snapshotTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapshotTexture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            outputWidth,
            outputHeight,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_NEAREST
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_NEAREST
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        GLES20.glGenFramebuffers(1, ids, 0)
        snapshotFbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            snapshotTexture,
            0
        )
        check(
            GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) ==
                    GLES20.GL_FRAMEBUFFER_COMPLETE
        ) { "Snapshot framebuffer incomplete" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        GLES20.glGenBuffers(1, ids, 0)
        snapshotPbo = ids[0]
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, snapshotPbo)
        GLES30.glBufferData(
            GLES30.GL_PIXEL_PACK_BUFFER,
            outputWidth * outputHeight * 4,
            null,
            GLES30.GL_STREAM_READ
        )
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
    }

    private fun destroyPreviewSurface() {
        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            egl.makeCurrent(encoderEgl)
            egl.destroySurface(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseGl() {
        glReleased = true
        geometryTimer?.release()
        encoderTimer?.release()
        previewTimer?.release()
        snapshotCallback?.let { callback ->
            snapshotCallback = null
            callback(null)
        }
        inputTexture?.setOnFrameAvailableListener(null)
        if (egl.display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(egl.display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            egl.destroySurface(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
            egl.destroySurface(encoderEgl)
            encoderEgl = EGL14.EGL_NO_SURFACE
            egl.release()
        }
        createdInputSurface?.release()
        createdInputSurface = null
        inputTexture?.release()
        inputTexture = null
    }

    private fun reportError(message: String, error: Throwable?) {
        if (errorReported || released) return
        errorReported = true
        Log.e(TAG, "> $message", error)
        listener.onPipelineError(message, error)
    }

}

/** Sleep [sleepMs] on the GL thread every [everyFrames] frames (`gpu_stress_ms`, `gpu_stress_every`). */
internal data class GpuStress(val sleepMs: Int, val everyFrames: Int)
