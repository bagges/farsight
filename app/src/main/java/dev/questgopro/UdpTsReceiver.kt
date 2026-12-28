// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

import android.net.Network
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * Receives the GoPro's MPEG-TS over UDP, counts packets for diagnostics and passes each
 * datagram to [onData] on the receive thread.
 */
class UdpTsReceiver(
    private val port: Int,
    private val network: Network?,
    private val onData: (buf: ByteArray, len: Int) -> Unit,
    private val captureFile: File? = null, // saves the first 4 MB for analysis with ffprobe
) {
    val packets = AtomicLong(0)
    val bytes = AtomicLong(0)
    @Volatile var lastSender: String = "-"
    @Volatile var firstByte: Int = -1
    @Volatile var error: String? = null

    @Volatile private var running = true
    private var socket: DatagramSocket? = null
    private var capture: OutputStream? = null
    private var captured = 0L

    private val thread = Thread({ loop() }, "gopro-udp")

    fun start() = apply { thread.start() }

    fun stop() {
        running = false
        socket?.close()
    }

    private fun loop() {
        try {
            val s = DatagramSocket(null)
            socket = s
            s.reuseAddress = true
            s.receiveBufferSize = 2 * 1024 * 1024
            s.soTimeout = 500
            network?.bindSocket(s)
            s.bind(InetSocketAddress(port))
            Log.i(GoProClient.TAG, "UDP listening on ${s.localSocketAddress}")
            val buf = ByteArray(65536)
            val packet = DatagramPacket(buf, buf.size)
            while (running) {
                try {
                    s.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val len = packet.length
                if (packets.incrementAndGet() == 1L) {
                    firstByte = if (len > 0) buf[0].toInt() and 0xff else -1
                    lastSender = packet.socketAddress.toString()
                    Log.i(GoProClient.TAG, "first UDP packet from $lastSender, $len bytes")
                }
                bytes.addAndGet(len.toLong())
                saveCapture(buf, len)
                onData(buf, len)
            }
        } catch (e: Exception) {
            if (running) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                Log.e(GoProClient.TAG, "UDP receiver failed", e)
            }
        } finally {
            socket?.close()
            runCatching { capture?.close() }
        }
    }

    private fun saveCapture(buf: ByteArray, len: Int) {
        val f = captureFile ?: return
        if (captured >= CAPTURE_LIMIT) return
        val out = capture ?: f.outputStream().buffered().also { capture = it }
        out.write(buf, 0, len)
        captured += len
        if (captured >= CAPTURE_LIMIT) out.close()
    }

    fun summary(): String {
        val e = error
        if (e != null) return "UDP-Fehler: $e"
        val n = packets.get()
        if (n == 0L) return "0 UDP-Pakete auf Port $port empfangen"
        val sync = if (firstByte == 0x47) "MPEG-TS erkannt" else "unbekanntes Format (0x%02x)".format(firstByte)
        return "$n Pakete / ${bytes.get() / 1024} KB von $lastSender, $sync"
    }

    private companion object {
        const val CAPTURE_LIMIT = 4_000_000L
    }
}
