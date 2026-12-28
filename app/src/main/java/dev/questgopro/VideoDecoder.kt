// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodes H.264 frames with MediaCodec and renders each frame as soon as it is decoded,
 * ignoring timestamps. This keeps latency at network + decode time.
 */
class VideoDecoder(
    private val surface: Surface,
    private val onVideoSize: (width: Int, height: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private class Frame(val data: ByteArray, val ptsUs: Long, val isKey: Boolean, val arrivedMs: Long)

    private val queue = ArrayBlockingQueue<Frame>(MAX_QUEUE)
    @Volatile private var running = true
    @Volatile private var waitingForKey = true
    private val thread = Thread({ loop() }, "gopro-decoder")

    // Stats, read from other threads for display. Reset by takeStats().
    private val statsLock = Any()
    private var rendered = 0
    private var dropped = 0
    private var latencySumMs = 0L

    private val arrivals = HashMap<Long, Long>() // ptsUs -> arrival time, decoder thread only

    fun start() = apply { thread.start() }

    fun stop() {
        running = false
        thread.interrupt()
    }

    /** Called by the network thread for every complete frame. */
    fun submit(data: ByteArray, ptsUs: Long, isKey: Boolean) {
        if (waitingForKey) {
            if (!isKey) {
                countDrop()
                return
            }
            waitingForKey = false
        }
        val frame = Frame(data, ptsUs, isKey, SystemClock.elapsedRealtime())
        if (!queue.offer(frame)) {
            // Decoder fell behind: throw away the backlog and resume at the next keyframe.
            synchronized(statsLock) { dropped += queue.size + 1 }
            queue.clear()
            waitingForKey = true
        }
    }

    /** Frames that could not be decoded (lost packets) also force a resync at the next keyframe. */
    fun resync() {
        waitingForKey = true
    }

    private fun countDrop() = synchronized(statsLock) { dropped++ }

    data class Stats(val rendered: Int, val dropped: Int, val avgLatencyMs: Long)

    fun takeStats(): Stats = synchronized(statsLock) {
        val s = Stats(rendered, dropped, if (rendered > 0) latencySumMs / rendered else 0)
        rendered = 0
        dropped = 0
        latencySumMs = 0
        s
    }

    private fun loop() {
        var codec: MediaCodec? = null
        try {
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = c
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1) // Qualcomm decoder on Quest
            }
            c.configure(format, surface, null, 0)
            c.start()
            Log.i(GoProClient.TAG, "decoder ${c.name} started")

            val info = MediaCodec.BufferInfo()
            while (running) {
                val frame = queue.poll(20, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    val idx = c.dequeueInputBuffer(50_000)
                    if (idx >= 0) {
                        val buf = c.getInputBuffer(idx)!!
                        buf.clear()
                        buf.put(frame.data)
                        arrivals[frame.ptsUs] = frame.arrivedMs
                        if (arrivals.size > 120) arrivals.clear()
                        c.queueInputBuffer(idx, 0, frame.data.size, frame.ptsUs, 0)
                    } else {
                        countDrop()
                    }
                }
                drain(c, info)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(GoProClient.TAG, "decoder failed", e)
            if (running) onError("Decoder-Fehler: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /** Renders every decoded frame immediately. */
    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val out = c.dequeueOutputBuffer(info, 2_000)
            when {
                out >= 0 -> {
                    c.releaseOutputBuffer(out, true)
                    val arrived = arrivals.remove(info.presentationTimeUs)
                    synchronized(statsLock) {
                        rendered++
                        if (arrived != null) latencySumMs += SystemClock.elapsedRealtime() - arrived
                    }
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    val w = if (f.containsKey("crop-right")) f.getInteger("crop-right") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
                    val h = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
                    Log.i(GoProClient.TAG, "output format $f")
                    onVideoSize(w, h)
                }
                else -> return // INFO_TRY_AGAIN_LATER
            }
        }
    }

    private companion object {
        const val MAX_QUEUE = 6 // about 200 ms at 30 fps
    }
}
