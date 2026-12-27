package dev.ldah.harness.capture

/**
 * D91/D95 (Slice 19): H.264 Annex-B (what Android's MediaCodec encoder writes) to AVCC
 * (4-byte big-endian NAL lengths, which WebCodecs `VideoDecoder` takes with an `avcC`
 * description) plus the `avcC` record and the `avc1.PPCCLL` codec string from the SPS.
 */
object VideoBitstream {
    data class AvcConfig(val codecString: String, val avcc: ByteArray, val profile: Int, val compat: Int, val level: Int)

    /** Splits Annex-B data into NAL units (start codes 00 00 01 or 00 00 00 01 removed). */
    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val codeStarts = ArrayList<Int>()
        val nalStarts = ArrayList<Int>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    codeStarts.add(i)
                    nalStarts.add(i + 3)
                    i += 3
                    continue
                }
                if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    codeStarts.add(i)
                    nalStarts.add(i + 4)
                    i += 4
                    continue
                }
            }
            i += 1
        }
        if (nalStarts.isEmpty()) return emptyList()
        val nals = ArrayList<ByteArray>()
        for (idx in nalStarts.indices) {
            val start = nalStarts[idx]
            val end = if (idx + 1 < nalStarts.size) codeStarts[idx + 1] else data.size
            if (end > start) nals.add(data.copyOfRange(start, end))
        }
        return nals
    }

    /**
     * Converts one Annex-B access unit (or config packet) to AVCC: every NAL unit is
     * prefixed with its 4-byte big-endian length. Data that contains no start code is
     * returned as is (already AVCC).
     */
    fun annexBToAvcc(data: ByteArray): ByteArray {
        val nals = splitAnnexB(data)
        if (nals.isEmpty()) return data
        var total = 0
        for (nal in nals) total += 4 + nal.size
        val out = ByteArray(total)
        var o = 0
        for (nal in nals) {
            out[o] = ((nal.size ushr 24) and 0xFF).toByte()
            out[o + 1] = ((nal.size ushr 16) and 0xFF).toByte()
            out[o + 2] = ((nal.size ushr 8) and 0xFF).toByte()
            out[o + 3] = (nal.size and 0xFF).toByte()
            System.arraycopy(nal, 0, out, o + 4, nal.size)
            o += 4 + nal.size
        }
        return out
    }

    /** Builds the AVCDecoderConfigurationRecord (avcC) for an SPS/PPS pair. */
    fun buildAvcConfig(sps: ByteArray, pps: ByteArray): AvcConfig? {
        if (sps.size < 4 || pps.isEmpty()) return null
        val profile = sps[1].toInt() and 0xFF
        val compat = sps[2].toInt() and 0xFF
        val level = sps[3].toInt() and 0xFF
        val out = java.io.ByteArrayOutputStream()
        out.write(1) // configurationVersion
        out.write(profile)
        out.write(compat)
        out.write(level)
        out.write(0xFF) // lengthSizeMinusOne = 3 (4-byte NAL lengths)
        out.write(0xE1) // numOfSequenceParameterSets = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(1) // numOfPictureParameterSets = 1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        val codecString = "avc1." + hex2(profile) + hex2(compat) + hex2(level)
        return AvcConfig(codecString, out.toByteArray(), profile, compat, level)
    }

    /** Extracts SPS (NAL type 7) and PPS (NAL type 8) from an Annex-B config packet. */
    fun avcConfigFromAnnexB(configPacket: ByteArray): AvcConfig? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in splitAnnexB(configPacket)) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                7 -> if (sps == null) sps = nal
                8 -> if (pps == null) pps = nal
            }
        }
        val s = sps ?: return null
        val p = pps ?: return null
        return buildAvcConfig(s, p)
    }

    private fun hex2(v: Int): String = "%02X".format(v)
}
