package com.sam6fa50.protocam

import android.media.Image
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes consecutive RAW frames, exactly as delivered (plane 0 bytes, row
 * stride included), to `<root>/seq_<millis>/frame_NNNNN.raw` plus
 * `header.txt` (format, size, CFA, levels, plan) and `frames.csv`
 * (per-frame timestamp, strides, and the capture result's exposure, ISO and
 * frame duration where a result exists). Objective P3 consumes these
 * offline (`tools/raw-sequence-convert.py`).
 *
 * One writer thread; recorded images stay open until written, so a slow
 * disk shows up as camera buffer starvation, which the probe reports. The
 * previous sequence is deleted first: frames are 16–25 MB each.
 */
internal class RawSequenceRecorder(root: File, private val limit: Int, header: String) {
    val dir: File
    var acquireFailures = 0
    private var offered = 0
    private val written = AtomicInteger()
    private val errors = AtomicInteger()
    private val bytes = AtomicLong()
    private val writeNs = AtomicLong()
    private val rows = ConcurrentLinkedQueue<String>()
    private val metadata = ConcurrentHashMap<Long, String>()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "ProtoCam-RawWriter") }
    private var firstOfferNs = 0L
    private var lastWriteDoneNs = 0L

    init {
        root.mkdirs()
        root.listFiles { file -> file.isDirectory && file.name.startsWith("seq_") }
            ?.forEach { it.deleteRecursively() }
        dir = File(root, "seq_${System.currentTimeMillis()}").apply { mkdirs() }
        File(dir, "header.txt").writeText(header)
    }

    /** Takes ownership of [image] and returns true, or false once the limit is reached. */
    fun offer(image: Image): Boolean {
        if (offered >= limit) return false
        val index = offered++
        if (index == 0) firstOfferNs = System.nanoTime()
        writer.execute { write(index, image) }
        return true
    }

    fun onResult(timestampNs: Long, exposureNs: Long?, iso: Int?, frameDurationNs: Long?) {
        if (metadata.size < limit * 4) metadata[timestampNs] = "$exposureNs,$iso,$frameDurationNs"
    }

    private fun write(index: Int, image: Image) {
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val size = buffer.remaining()
            val start = System.nanoTime()
            FileOutputStream(File(dir, "frame_%05d.raw".format(index))).channel.use { channel ->
                while (buffer.hasRemaining()) channel.write(buffer)
            }
            lastWriteDoneNs = System.nanoTime()
            writeNs.addAndGet(lastWriteDoneNs - start)
            bytes.addAndGet(size.toLong())
            rows += "$index,${image.timestamp},${plane.rowStride},${plane.pixelStride}," +
                    "${image.width},${image.height},$size"
            written.incrementAndGet()
        } catch (error: Exception) {
            errors.incrementAndGet()
        } finally {
            image.close()
        }
    }

    /** Waits for pending writes, writes `frames.csv`, and returns a summary. */
    fun finish(): String {
        writer.shutdown()
        writer.awaitTermination(15, TimeUnit.SECONDS)
        val sorted = rows.sortedBy { it.substringBefore(',').toInt() }
        File(dir, "frames.csv").printWriter().use { out ->
            out.println("index,timestampNs,rowStride,pixelStride,width,height,bytes,exposureNs,iso,frameDurationNs")
            sorted.forEach { row ->
                val timestamp = row.split(',')[1].toLong()
                out.println("$row,${metadata[timestamp] ?: ",,"}")
            }
        }
        val timestamps = sorted.map { it.split(',')[1].toLong() }
        val deltas = timestamps.zipWithNext { a, b -> b - a }
        val spanS = (lastWriteDoneNs - firstOfferNs) / 1e9
        val mb = bytes.get() / 1e6
        return "dir=${dir.path} offered=$offered written=${written.get()} errors=${errors.get()} " +
                "acquireFailures=$acquireFailures bytes=${bytes.get()} " +
                "writeMBps=${"%.0f".format(if (writeNs.get() > 0) mb / (writeNs.get() / 1e9) else 0.0)} " +
                "wallMBps=${"%.0f".format(if (spanS > 0) mb / spanS else 0.0)} " +
                "recordedDeltaNs=[${deltas.minOrNull() ?: 0},${deltas.maxOrNull() ?: 0}] " +
                "withMetadata=${timestamps.count { metadata.containsKey(it) }}"
    }
}
