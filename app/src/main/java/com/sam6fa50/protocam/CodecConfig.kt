package com.sam6fa50.protocam

/**
 * H.264/HEVC codec-specific data from the encoder's `BUFFER_FLAG_CODEC_CONFIG`
 * buffer (Annex B: NAL units after 00 00 01 or 00 00 00 01 start codes).
 * The muxer needs it as `csd-0`/`csd-1` on the track format; one 60 s CV take
 * (2026-11-19) failed to finalize with "Missing codec specific data", so the
 * recorder keeps the config buffer as a fallback for a format without it.
 */
internal object CodecConfig {
    private const val AVC_SPS = 7
    private const val AVC_PPS = 8

    /** NAL units, each with a 4-byte start code. */
    fun nalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (start code offset, payload offset)
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts += i to i + 3
                    i += 3
                    continue
                }
                if (i + 4 <= data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts += i to i + 4
                    i += 4
                    continue
                }
            }
            i++
        }
        return starts.mapIndexed { index, (_, payload) ->
            val end = if (index + 1 < starts.size) starts[index + 1].first else data.size
            byteArrayOf(0, 0, 0, 1) + data.copyOfRange(payload, end)
        }.filter { it.size > 4 }
    }

    /** AVC `csd-0` (SPS) and `csd-1` (PPS), or null if either is absent. */
    fun avcCsd(config: ByteArray): Pair<ByteArray, ByteArray>? {
        val units = nalUnits(config)
        fun type(unit: ByteArray) = unit[4].toInt() and 0x1F
        val sps = units.filter { type(it) == AVC_SPS }
        val pps = units.filter { type(it) == AVC_PPS }
        if (sps.isEmpty() || pps.isEmpty()) return null
        return sps.reduce(ByteArray::plus) to pps.reduce(ByteArray::plus)
    }
}
