// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Runs the demuxer over a real Hero 12 capture. Set GOPRO_CAPTURE to the file path
 * (saved by UdpTsReceiver's capture option); the test is skipped otherwise.
 */
class TsDemuxerTest {

    @Test
    fun demuxesHero12Capture() {
        val path = System.getenv("GOPRO_CAPTURE")
        assumeTrue("GOPRO_CAPTURE not set", path != null && File(path).exists())
        val data = File(path!!).readBytes()

        val sizes = mutableListOf<Int>()
        val pts = mutableListOf<Long>()
        val keys = mutableListOf<Boolean>()
        val demuxer = TsDemuxer({ f, p, k -> sizes += f.size; pts += p; keys += k })

        // Feed in 1316-byte chunks like the camera's UDP datagrams.
        var i = 0
        while (i < data.size) {
            val n = minOf(1316, data.size - i)
            demuxer.feed(data, i, n)
            i += n
        }

        println("frames=${sizes.size} keys=${keys.count { it }} lost=${demuxer.lostFrames} first=${sizes.first()} B @ ${pts.first()} us")
        // ffprobe: 303 frames, 31 keyframes. The capture starts mid-stream and the first PAT/PMT
        // arrive after 3 frames, which are skipped. The last frame is only emitted when the next starts.
        assertEquals(299, sizes.size)
        assertEquals(30, keys.count { it })
        assertEquals(0, demuxer.lostFrames)
        assertEquals(7856, sizes.first()) // 4th frame per ffprobe
        assertEquals(433_766L, pts.first()) // ffprobe 0.433767 s, truncated
        assertTrue(pts.zipWithNext().all { (a, b) -> b > a })
        // Keyframes every 10 frames, matching ffprobe.
        val keyIdx = keys.indices.filter { keys[it] }
        assertTrue(keyIdx.zipWithNext().all { (a, b) -> b - a == 10 })
    }
}
