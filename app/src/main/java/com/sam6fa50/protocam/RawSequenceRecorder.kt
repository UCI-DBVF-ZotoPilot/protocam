package com.sam6fa50.protocam

import android.media.Image
import android.os.SharedMemory
import android.os.StatFs
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Records consecutive RAW frames, exactly as delivered (plane 0 bytes, row
 * stride included), to `<root>/seq_<millis>/`:
 * - `header.txt`: format, size, CFA, levels, optics and colour calibration,
 *   backend plan, and how the recorder ran;
 * - `frame_NNNNN.raw`: one file per kept frame, NNNNN = arrival index;
 * - `frames.csv`: per kept frame, timestamp, strides and the capture
 *   result's values ([RawFrameMetadata]);
 * - `drops.csv`: frames that arrived but could not be kept, with why;
 * - `summary.txt`: the recorder's summary and the sequence cadence.
 *
 * Every image is copied into a preallocated buffer and released at once,
 * so the camera never waits on storage. Two modes:
 * - stream: the first [requestedFrames] arrivals are written as they come;
 *   when the disk falls behind and no buffer is free, the frame is dropped
 *   and listed (the stream itself keeps its rate);
 * - ring: the newest frames stay in memory until [finish] writes them ("save
 *   the last N"), so the kept window is gap-free whatever the disk speed.
 *
 * Only the newest sequence is kept: frames are 16–25 MB each. Offline
 * conversion: `tools/raw-sequence-convert.py`, `tools/raw-emulate.py`.
 */
internal class RawSequenceRecorder(
    root: File,
    requestedFrames: Int,
    header: String,
    frameBytesBound: Long,
    requestedBuffers: Int,
    private val ring: Boolean,
    private val expectedFrameNs: Long?
) {
    private class Frame(
        val index: Int,
        val timestamp: Long,
        val rowStride: Int,
        val pixelStride: Int,
        val width: Int,
        val height: Int,
        val buffer: ByteBuffer
    ) {
        /** Fixed at copy time: a stream buffer is reused once written. */
        val size: Int = buffer.limit()
    }

    private class Drop(val index: Int, val timestamp: Long, val reason: String)

    val dir: File
    var acquireFailures = 0

    /** Arrivals kept in stream mode, or the ring's length. */
    val limit: Int
    val buffers: Int
    private val availableBytes: Long
    private var arrivals = 0
    private var evicted = 0
    private val drops = ArrayList<Drop>()
    private val free = ConcurrentLinkedQueue<ByteBuffer>()
    private val sharedMemory = ArrayList<SharedMemory>()
    private val mapped = ArrayList<ByteBuffer>()
    private val filled = ArrayDeque<Frame>()
    private val written = AtomicInteger()
    private val errors = AtomicInteger()
    private val bytes = AtomicLong()
    private val writeNs = AtomicLong()
    private val rows = ConcurrentLinkedQueue<Frame>()
    private val metadata = ConcurrentHashMap<Long, RawFrameMetadata>()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "ProtoCam-RawWriter") }
    private var firstOfferNs = 0L
    @Volatile private var lastWriteDoneNs = 0L
    private var closed = false

    init {
        root.mkdirs()
        root.listFiles { file -> file.isDirectory && file.name.startsWith("seq_") }
            ?.forEach { it.deleteRecursively() }
        // Deliberately conservative: clearable cache does not count as free.
        availableBytes = StatFs(root.path).availableBytes
        val wanted = if (ring) RawSequencePlan.poolSize(requestedFrames, frameBytesBound) else requestedFrames
        val storageLimit = RawSequencePlan.storageLimit(wanted, frameBytesBound, availableBytes)
        val poolWanted = if (ring) storageLimit else RawSequencePlan.poolSize(requestedBuffers, frameBytesBound)
        // Shared memory (ashmem) lives outside the Java heap: ART counts direct
        // ByteBuffers against the 256 MB heap limit, which stopped a ring at 16.
        var allocated = 0
        try {
            while (allocated < poolWanted) {
                val memory = SharedMemory.create("protocam-raw-$allocated", frameBytesBound.toInt())
                sharedMemory += memory
                val buffer = memory.mapReadWrite()
                mapped += buffer
                free.add(buffer)
                allocated++
            }
        } catch (error: Exception) {
            Log.w("ProtoCam", "> RAW record: pool stopped at $allocated of $poolWanted buffers (${error.message})")
        }
        buffers = allocated
        limit = if (ring) minOf(storageLimit, buffers) else storageLimit
        dir = File(root, "seq_${System.currentTimeMillis()}").apply { mkdirs() }
        File(dir, "header.txt").writeText(
            header +
                    "recordMode=${if (ring) "ring" else "stream"}\n" +
                    "requestedFrames=$requestedFrames\nlimit=$limit\nbuffers=$buffers\n" +
                    "frameBytesBound=$frameBytesBound\navailableBytes=$availableBytes\n" +
                    "expectedFrameNs=${expectedFrameNs ?: "unknown"}\n"
        )
    }

    /**
     * Copies [image] into a free buffer; the caller still closes [image].
     * False once a stream recording has all its frames.
     */
    fun offer(image: Image): Boolean {
        if (closed || (!ring && arrivals >= limit)) return false
        val index = arrivals++
        if (index == 0) firstOfferNs = System.nanoTime()
        val timestamp = image.timestamp
        val planes = image.planes
        if (planes.isEmpty()) {
            dropCount++
            drops += Drop(index, timestamp, "opaque-no-planes")
            return true
        }
        val plane = planes[0]
        val source = plane.buffer
        var buffer = free.poll()
        if (buffer == null && ring && limit > 0) {
            buffer = filled.pollFirst()?.buffer
            if (buffer != null) evicted++
        }
        if (buffer == null) {
            dropCount++
            drops += Drop(index, timestamp, if (limit == 0) "no-storage" else "no-free-buffer")
            return true
        }
        if (source.remaining() > buffer.capacity()) {
            free.add(buffer)
            dropCount++
            drops += Drop(index, timestamp, "oversize-${source.remaining()}")
            return true
        }
        buffer.clear()
        buffer.put(source.duplicate())
        buffer.flip()
        // RAW_PRIVATE planes expose their bytes but throw on the strides: 0 = unknown.
        val rowStride = try { plane.rowStride } catch (error: UnsupportedOperationException) { 0 }
        val pixelStride = try { plane.pixelStride } catch (error: UnsupportedOperationException) { 0 }
        val frame = Frame(index, timestamp, rowStride, pixelStride, image.width, image.height, buffer)
        if (ring) {
            filled.addLast(frame)
        } else {
            writer.execute {
                write(frame)
                free.add(frame.buffer)
            }
        }
        return true
    }

    fun onResult(timestampNs: Long, values: RawFrameMetadata) {
        if (metadata.size < METADATA_CAP) metadata[timestampNs] = values
    }

    private fun write(frame: Frame) {
        try {
            val buffer = frame.buffer.duplicate()
            val size = buffer.remaining()
            val start = System.nanoTime()
            FileOutputStream(File(dir, "frame_%05d.raw".format(frame.index))).channel.use { channel ->
                while (buffer.hasRemaining()) channel.write(buffer)
            }
            lastWriteDoneNs = System.nanoTime()
            writeNs.addAndGet(lastWriteDoneNs - start)
            bytes.addAndGet(size.toLong())
            rows += frame
            written.incrementAndGet()
        } catch (error: Exception) {
            errors.incrementAndGet()
        }
    }

    /**
     * Writes a ring's contents, waits for pending writes, writes the CSVs and
     * `summary.txt`, frees the buffers, and returns the summary. Call after
     * the camera has stopped delivering.
     */
    fun finish(): String {
        closed = true
        val ringFrames = filled.size
        if (ring) {
            filled.forEach { frame -> writer.execute { write(frame) } }
            filled.clear()
        }
        writer.shutdown()
        val drained = writer.awaitTermination(120, TimeUnit.SECONDS)
        if (!drained) {
            // The buffers stay mapped below: a stuck writer may still be reading them.
            Log.w(
                "ProtoCam",
                "> RAW record: writer still busy after 120 s (${written.get()} written of " +
                        "${if (ring) ringFrames else arrivals - drops.size}); buffers left mapped"
            )
        }
        val kept = rows.sortedBy { it.index }
        File(dir, "frames.csv").printWriter().use { out ->
            out.println("index,timestampNs,rowStride,pixelStride,width,height,bytes,${RawFrameMetadata.CSV_HEADER}")
            kept.forEach { frame ->
                out.println(
                    "${frame.index},${frame.timestamp},${frame.rowStride},${frame.pixelStride}," +
                            "${frame.width},${frame.height},${frame.size}," +
                            (metadata[frame.timestamp]?.csv() ?: RawFrameMetadata.EMPTY_CSV)
                )
            }
        }
        if (drops.isNotEmpty()) {
            File(dir, "drops.csv").printWriter().use { out ->
                out.println("index,timestampNs,reason")
                drops.forEach { out.println("${it.index},${it.timestamp},${it.reason}") }
            }
        }
        val cadence = RawSequenceCadence.of(kept.map { it.timestamp }, expectedFrameNs)
        val spanS = (lastWriteDoneNs - firstOfferNs) / 1e9
        val mb = bytes.get() / 1e6
        val summary = "dir=${dir.path} mode=${if (ring) "ring" else "stream"} limit=$limit buffers=$buffers " +
                "arrivals=$arrivals written=${written.get()} dropped=${drops.size} evicted=$evicted " +
                "ringFrames=${if (ring) ringFrames else 0} errors=${errors.get()} acquireFailures=$acquireFailures " +
                "drained=$drained bytes=${bytes.get()} " +
                "writeMBps=${"%.0f".format(if (writeNs.get() > 0) mb / (writeNs.get() / 1e9) else 0.0)} " +
                "wallMBps=${"%.0f".format(if (!ring && spanS > 0) mb / spanS else 0.0)} " +
                "withMetadata=${kept.count { metadata.containsKey(it.timestamp) }} " +
                "dropReasons=${drops.groupingBy { it.reason.substringBefore('-') }.eachCount()} " +
                "cadence{${cadence.compact()}}"
        File(dir, "summary.txt").writeText(summary + "\n")
        free.clear()
        rows.clear()
        if (drained) {
            mapped.forEach { runCatching { SharedMemory.unmap(it) } }
            sharedMemory.forEach { runCatching { it.close() } }
        }
        mapped.clear()
        sharedMemory.clear()
        return summary
    }

    /** Arrivals that could not be kept (none in a clean run). */
    @Volatile private var dropCount = 0

    /** Read from any thread (the UI's progress line). */
    val droppedFrames: Int get() = dropCount
    val writtenFrames: Int get() = written.get()

    private companion object {
        const val METADATA_CAP = 50_000
    }
}
