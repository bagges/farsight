package dev.questgopro

import android.net.Network
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Receives the GoPro's MPEG-TS over UDP on its own thread, counts packets for diagnostics,
 * and hands the bytes to ExoPlayer through [dataSourceFactory].
 */
class UdpTsReceiver(
    private val port: Int,
    private val network: Network?,
    private val captureFile: java.io.File? = null,
) {
    private var capture: java.io.OutputStream? = null
    private var captured = 0L

    val packets = AtomicLong(0)
    val bytes = AtomicLong(0)
    @Volatile var lastSender: String = "-"
    @Volatile var firstByte: Int = -1
    @Volatile var error: String? = null

    private val queue = LinkedBlockingQueue<ByteArray>(4000)
    @Volatile private var running = true
    private var socket: DatagramSocket? = null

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
                val data = buf.copyOf(packet.length)
                if (packets.incrementAndGet() == 1L) {
                    firstByte = data.firstOrNull()?.toInt()?.and(0xff) ?: -1
                    lastSender = packet.socketAddress.toString()
                    Log.i(GoProClient.TAG, "first UDP packet from $lastSender, ${data.size} bytes")
                }
                bytes.addAndGet(data.size.toLong())
                captureFile?.let { f ->
                    // Saves the first few MB for offline analysis (adb pull).
                    if (captured < 4_000_000) {
                        val out = capture ?: f.outputStream().buffered().also { capture = it }
                        out.write(data)
                        captured += data.size
                        if (captured >= 4_000_000) out.close()
                    }
                }
                // Drop the oldest data instead of growing latency when the player falls behind.
                while (!queue.offer(data)) queue.poll()
            }
        } catch (e: Exception) {
            if (running) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                Log.e(GoProClient.TAG, "UDP receiver failed", e)
            }
        } finally {
            socket?.close()
        }
    }

    fun summary(): String {
        val e = error
        if (e != null) return "UDP-Fehler: $e"
        val n = packets.get()
        if (n == 0L) return "0 UDP-Pakete auf Port $port empfangen"
        val sync = if (firstByte == 0x47) "MPEG-TS erkannt" else "unbekanntes Format (0x%02x)".format(firstByte)
        return "$n Pakete / ${bytes.get() / 1024} KB von $lastSender, $sync"
    }

    val dataSourceFactory = DataSource.Factory { QueueDataSource() }

    private inner class QueueDataSource : BaseDataSource(true) {
        private var uri: Uri? = null
        private var current: ByteArray? = null
        private var pos = 0
        @Volatile private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            opened = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            var chunk = current
            while (chunk == null || pos >= chunk.size) {
                if (!opened || !running) return C.RESULT_END_OF_INPUT
                chunk = queue.poll(200, TimeUnit.MILLISECONDS)
                current = chunk
                pos = 0
            }
            val n = minOf(length, chunk.size - pos)
            System.arraycopy(chunk, pos, buffer, offset, n)
            pos += n
            bytesTransferred(n)
            return n
        }

        override fun getUri() = uri

        override fun close() {
            if (opened) {
                opened = false
                transferEnded()
            }
            uri = null
        }
    }
}
