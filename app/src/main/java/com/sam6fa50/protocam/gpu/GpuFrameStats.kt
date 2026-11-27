package com.sam6fa50.protocam.gpu

import com.sam6fa50.protocam.MinMaxMean

/**
 * Per-frame CPU timing of the GL thread, split by phase, with a record of
 * slow frames ("spikes"). The camera feeds the GPU through a SurfaceTexture
 * that drops frames when this thread falls a few frames behind (handoff
 * P0-2), so what matters is which phase a spike spent its time in, not
 * just the slowest frame. Written on the GL thread; read from any thread.
 */
internal class GpuFrameStats(
    private val periodNs: Double,
    /** A frame longer than this many periods is a spike. */
    private val spikeFactor: Double = 1.5,
    private val keptSpikes: Int = 32
) {
    enum class Phase(val label: String) {
        /** `updateTexImage`: acquiring the camera buffer. */
        LATCH("latch"),
        /** Geometry and photometric passes submitted to the driver. */
        RENDER("render"),
        /** Encoder `eglSwapBuffers` (blocks when the encoder holds every buffer). */
        SWAP("swap"),
        SNAPSHOT("snapshot"),
        /** Context switch, preview draw and preview swap. */
        PREVIEW("preview"),
        /** Deliberate stall from `gpu_stress_ms` (tests only). */
        STRESS("stress")
    }

    data class Spike(
        val frameIndex: Long,
        val sensorTimestampNs: Long,
        val totalNs: Long,
        val phaseNs: LongArray
    ) {
        /** The phase that took longest. */
        val dominant: Phase get() = Phase.entries[phaseNs.indices.maxBy { phaseNs[it] }]

        fun describe(): String =
            "frame=$frameIndex, sensorTs=$sensorTimestampNs, totalMs=${ms(totalNs)}, dominant=${dominant.label}, " +
                    Phase.entries.joinToString(", ") { "${it.label}Ms=${ms(phaseNs[it.ordinal])}" }

        override fun equals(other: Any?) = other is Spike && frameIndex == other.frameIndex
        override fun hashCode() = frameIndex.hashCode()
    }

    data class Summary(
        val frames: Long,
        val meanFrameMs: Double,
        val maxFrameMs: Double,
        /** Frames longer than one period. */
        val overruns: Long,
        val spikes: Long,
        /** Spike count by dominant phase. */
        val spikeCauses: Map<Phase, Long>,
        val phaseNs: Map<Phase, MinMaxMean>,
        val recentSpikes: List<Spike>,
        val previewFrames: Long,
        val meanLatencyMs: Double,
        val maxLatencyMs: Double
    ) {
        fun compact(): String =
            "frameMs(mean/max)=${"%.2f".format(meanFrameMs)}/${"%.2f".format(maxFrameMs)}, overruns=$overruns, " +
                    "spikes=$spikes${spikeCauses.entries.joinToString(",", "{", "}") { (p, n) -> "${p.label}:$n" }}, " +
                    "phaseMaxMs={" + phaseNs.entries.filter { it.value.count > 0 }
                .joinToString(",") { (p, v) -> "${p.label}:${ms(v.max)}" } + "}, " +
                    "sensorToGpuMs(mean/max)=${"%.2f".format(meanLatencyMs)}/${"%.2f".format(maxLatencyMs)}, " +
                    "previewFrames=$previewFrames"
    }

    private val lock = Any()
    private var frames = 0L
    private var frameNsSum = 0L
    private var frameNsMax = 0L
    private var overruns = 0L
    private var spikes = 0L
    private val causes = LinkedHashMap<Phase, Long>()
    private val phases = Phase.entries.associateWith { MinMaxMean() }
    private val recent = ArrayDeque<Spike>()
    private var previewFrames = 0L
    private var latencySamples = 0L
    private var latencyNsSum = 0L
    private var latencyNsMax = 0L

    /**
     * Records one rendered frame. [phaseNs] is indexed by [Phase.ordinal].
     * Returns the spike when this frame was one, so the caller can log it.
     */
    fun record(sensorTimestampNs: Long, totalNs: Long, phaseNs: LongArray, latencyNs: Long, preview: Boolean): Spike? =
        synchronized(lock) {
            val index = frames++
            frameNsSum += totalNs
            if (totalNs > frameNsMax) frameNsMax = totalNs
            if (totalNs > periodNs) overruns++
            if (preview) previewFrames++
            Phase.entries.forEach { phase ->
                val value = phaseNs[phase.ordinal]
                // Optional phases only count frames where they ran.
                if (value > 0L || phase == Phase.LATCH || phase == Phase.RENDER || phase == Phase.SWAP) {
                    phases.getValue(phase).add(value)
                }
            }
            if (latencyNs in 0L..1_000_000_000L) {
                latencySamples++
                latencyNsSum += latencyNs
                if (latencyNs > latencyNsMax) latencyNsMax = latencyNs
            }
            if (totalNs <= periodNs * spikeFactor) return@synchronized null
            spikes++
            val spike = Spike(index, sensorTimestampNs, totalNs, phaseNs.copyOf())
            causes[spike.dominant] = (causes[spike.dominant] ?: 0L) + 1L
            recent.addLast(spike)
            if (recent.size > keptSpikes) recent.removeFirst()
            spike
        }

    fun summary(): Summary = synchronized(lock) {
        Summary(
            frames = frames,
            meanFrameMs = if (frames > 0) frameNsSum / 1e6 / frames else 0.0,
            maxFrameMs = frameNsMax / 1e6,
            overruns = overruns,
            spikes = spikes,
            spikeCauses = LinkedHashMap(causes),
            phaseNs = phases,
            recentSpikes = recent.toList(),
            previewFrames = previewFrames,
            meanLatencyMs = if (latencySamples > 0) latencyNsSum / 1e6 / latencySamples else 0.0,
            maxLatencyMs = latencyNsMax / 1e6
        )
    }

    /** Log spikes sparingly: the first few, then one in [every]. */
    fun shouldLog(spike: Spike, first: Int = 20, every: Long = 50): Boolean = synchronized(lock) {
        spikes <= first || spikes % every == 0L
    }
}

private fun ms(ns: Long): String = "%.2f".format(ns / 1e6)
