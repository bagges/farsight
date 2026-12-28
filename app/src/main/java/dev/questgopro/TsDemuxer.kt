// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

/**
 * Minimal MPEG-TS demuxer that extracts the H.264 stream (stream type 0x1B).
 * The GoPro sends one video frame per PES packet with PES length 0, so a frame is
 * complete when the next PES packet on the video PID starts.
 */
class TsDemuxer(
    private val onFrame: (frame: ByteArray, ptsUs: Long, isKey: Boolean) -> Unit,
    private val onLoss: () -> Unit = {},
) {
    var lostFrames = 0
        private set

    private var pmtPid = -1
    private var videoPid = -1
    private var lastCc = -1

    private var pes = ByteArray(512 * 1024)
    private var pesSize = 0
    private var pesPtsUs = -1L
    private var pesValid = false

    /** Feeds one UDP datagram. Datagrams carry whole 188-byte TS packets. */
    fun feed(buf: ByteArray, off: Int, len: Int) {
        var i = off
        val end = off + len
        while (i + PACKET <= end) {
            if (buf[i] != SYNC) {
                i++ // resync
                continue
            }
            packet(buf, i)
            i += PACKET
        }
    }

    private fun packet(b: ByteArray, i: Int) {
        val pid = ((b[i + 1].u() and 0x1f) shl 8) or b[i + 2].u()
        val pusi = b[i + 1].u() and 0x40 != 0
        val afc = (b[i + 3].u() shr 4) and 3
        val cc = b[i + 3].u() and 0x0f
        if (afc and 1 == 0) return // no payload
        var p = i + 4
        if (afc and 2 != 0) p += 1 + b[p].u()
        val end = i + PACKET
        if (p >= end) return

        when (pid) {
            0 -> if (pusi) parsePat(b, p + 1 + b[p].u(), end)
            pmtPid -> if (pusi) parsePmt(b, p + 1 + b[p].u(), end)
            videoPid -> {
                // A gap in the continuity counter means lost UDP packets: discard the damaged frame.
                if (lastCc >= 0 && cc != (lastCc + 1) and 0x0f && pesValid) {
                    pesValid = false
                    lostFrames++
                    onLoss()
                }
                lastCc = cc
                if (pusi) {
                    flushFrame()
                    startPes(b, p, end)
                } else if (pesValid) {
                    append(b, p, end - p)
                }
            }
        }
    }

    private fun parsePat(b: ByteArray, p: Int, end: Int) {
        if (p + 8 > end) return
        val sectionLen = ((b[p + 1].u() and 0x0f) shl 8) or b[p + 2].u()
        var q = p + 8
        val last = minOf(p + 3 + sectionLen - 4, end)
        while (q + 4 <= last) {
            val program = (b[q].u() shl 8) or b[q + 1].u()
            if (program != 0) {
                pmtPid = ((b[q + 2].u() and 0x1f) shl 8) or b[q + 3].u()
                return
            }
            q += 4
        }
    }

    private fun parsePmt(b: ByteArray, p: Int, end: Int) {
        if (p + 12 > end) return
        val sectionLen = ((b[p + 1].u() and 0x0f) shl 8) or b[p + 2].u()
        val programInfoLen = ((b[p + 10].u() and 0x0f) shl 8) or b[p + 11].u()
        var q = p + 12 + programInfoLen
        val last = minOf(p + 3 + sectionLen - 4, end)
        while (q + 5 <= last) {
            val type = b[q].u()
            val pid = ((b[q + 1].u() and 0x1f) shl 8) or b[q + 2].u()
            val esInfoLen = ((b[q + 3].u() and 0x0f) shl 8) or b[q + 4].u()
            if (type == STREAM_TYPE_H264) {
                if (videoPid != pid) lastCc = -1
                videoPid = pid
                return
            }
            q += 5 + esInfoLen
        }
    }

    private fun startPes(b: ByteArray, p: Int, end: Int) {
        pesSize = 0
        pesPtsUs = -1
        pesValid = false
        if (p + 9 > end || b[p].u() != 0 || b[p + 1].u() != 0 || b[p + 2].u() != 1) return
        val flags = b[p + 7].u()
        val headerLen = b[p + 8].u()
        if (flags and 0x80 != 0 && p + 14 <= end) {
            val pts = ((b[p + 9].u().toLong() shr 1) and 0x07 shl 30) or
                (b[p + 10].u().toLong() shl 22) or
                ((b[p + 11].u().toLong() shr 1) shl 15) or
                (b[p + 12].u().toLong() shl 7) or
                (b[p + 13].u().toLong() shr 1)
            pesPtsUs = pts * 100 / 9 // 90 kHz -> microseconds
        }
        val payload = p + 9 + headerLen
        if (payload > end) return
        pesValid = true
        append(b, payload, end - payload)
    }

    private fun append(b: ByteArray, p: Int, n: Int) {
        if (pesSize + n > pes.size) pes = pes.copyOf(maxOf(pes.size * 2, pesSize + n))
        System.arraycopy(b, p, pes, pesSize, n)
        pesSize += n
    }

    private fun flushFrame() {
        if (pesValid && pesSize > 0) {
            val frame = pes.copyOf(pesSize)
            onFrame(frame, pesPtsUs, isKeyFrame(frame))
        }
        pesValid = false
        pesSize = 0
    }

    companion object {
        private const val PACKET = 188
        private const val SYNC = 0x47.toByte()
        private const val STREAM_TYPE_H264 = 0x1B

        private fun Byte.u() = toInt() and 0xff

        /** True if the Annex-B frame contains an IDR slice (NAL type 5) or an SPS (type 7). */
        fun isKeyFrame(f: ByteArray): Boolean {
            var i = 0
            while (i + 3 < f.size) {
                if (f[i].toInt() == 0 && f[i + 1].toInt() == 0 && f[i + 2].toInt() == 1) {
                    val type = f[i + 3].toInt() and 0x1f
                    if (type == 5 || type == 7) return true
                    i += 3
                } else {
                    i++
                }
            }
            return false
        }
    }
}
