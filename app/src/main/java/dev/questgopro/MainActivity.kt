// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.media3.ui.AspectRatioFrameLayout
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val gopro = GoProClient()
    private val session = AtomicInteger(0) // bumped to cancel the running session thread

    private lateinit var status: TextView
    private lateinit var videoFrame: AspectRatioFrameLayout
    @Volatile private var surface: Surface? = null
    @Volatile private var receiver: UdpTsReceiver? = null
    @Volatile private var decoder: VideoDecoder? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val cm get() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        videoFrame = findViewById(R.id.video_frame)
        videoFrame.setAspectRatio(16f / 9f)
        findViewById<SurfaceView>(R.id.video).holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // The decoder renders into this surface, so it must stop first.
                stopAll()
                surface = null
            }
        })
        findViewById<Button>(R.id.reconnect).setOnClickListener {
            setStatus("Neustart…")
            restart()
        }
    }

    override fun onStart() {
        super.onStart()
        restart()
    }

    override fun onStop() {
        super.onStop()
        stopAll()
        Thread { gopro.stopStream() }.start()
    }

    private fun setStatus(text: String) {
        Log.i(GoProClient.TAG, "status: $text")
        ui.post { status.text = text }
    }

    private fun restart() {
        stopAll()
        val id = session.incrementAndGet()
        bindToWifi(id)
        acquireWifiLock()
        Thread({
            try {
                runSession(id)
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.e(GoProClient.TAG, "session failed", e)
                setStatus("Fehler: ${e.javaClass.simpleName}: ${e.message}")
            }
        }, "gopro-session").start()
    }

    private fun stopAll() {
        session.incrementAndGet()
        receiver?.stop()
        receiver = null
        decoder?.stop()
        decoder = null
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCallback = null
        cm.bindProcessToNetwork(null)
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    /** Keeps Wi-Fi out of power-save mode, which otherwise delivers packets in delayed bursts. */
    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "gopro-stream").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    /**
     * Routes this app's traffic over Wi-Fi even though the GoPro network has no internet.
     * The request drops the INTERNET capability, otherwise Android may never offer the camera network.
     */
    private fun bindToWifi(id: Int) {
        findWifi()?.let { cm.bindProcessToNetwork(it) }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (session.get() == id) cm.bindProcessToNetwork(network)
            }
        }
        netCallback = cb
        cm.requestNetwork(request, cb)
    }

    @Suppress("DEPRECATION")
    private fun findWifi(): Network? = cm.allNetworks.firstOrNull {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** IPv4 address of the Quest on Wi-Fi, shown to help diagnose the wrong network. */
    private fun wifiIp(): String {
        val net = cm.boundNetworkForProcess ?: findWifi() ?: return "kein WLAN"
        return cm.getLinkProperties(net)?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: "keine IP"
    }

    private fun runSession(id: Int) {
        fun alive() = session.get() == id

        // Wait for the camera. The Quest must be joined to the GoPro's Wi-Fi network.
        var tries = 0
        while (alive()) {
            val v = gopro.version()
            if (v.ok) break
            tries++
            setStatus(
                "Suche GoPro unter 10.5.5.9 (Versuch $tries)\n" +
                    "Quest-IP: ${wifiIp()} (sollte mit 10.5.5. beginnen)\n" +
                    "Antwort: $v"
            )
            Thread.sleep(2000)
        }
        while (alive() && surface == null) Thread.sleep(50)
        val out = surface
        if (!alive() || out == null) return

        setStatus("GoPro gefunden. Starte Vorschau…")
        gopro.stopStream() // clears a stream left running by an earlier session

        val dec = VideoDecoder(
            out,
            onVideoSize = { w, h -> ui.post { videoFrame.setAspectRatio(w.toFloat() / h) } },
            onError = { msg ->
                setStatus("$msg\nVerbinde neu…")
                ui.postDelayed({ if (alive()) restart() }, 3000)
            },
        ).start()
        decoder = dec
        val demuxer = TsDemuxer(onFrame = dec::submit, onLoss = dec::resync)
        val rx = UdpTsReceiver(
            UDP_PORT,
            cm.boundNetworkForProcess ?: findWifi(),
            onData = { buf, len -> demuxer.feed(buf, 0, len) },
        ).start()
        receiver = rx

        val start = gopro.startStream(UDP_PORT)
        if (!start.ok) {
            setStatus("Kamera lehnt Stream ab: $start\nNeuer Versuch in 3 s…")
            Thread.sleep(3000)
            if (alive()) ui.post { if (alive()) restart() }
            return
        }
        setStatus("Warte auf Video…")

        // Keep the camera awake, show stats and detect loss of connection.
        var failures = 0
        var lastLost = 0
        while (alive()) {
            Thread.sleep(STATS_INTERVAL_MS)
            if (!alive()) return
            val s = dec.takeStats()
            val lost = demuxer.lostFrames - lastLost
            lastLost = demuxer.lostFrames
            if (s.rendered == 0) {
                setStatus("Warte auf Video…\n${rx.summary()}\nQuest-IP: ${wifiIp()}")
            } else {
                val fps = s.rendered * 1000 / STATS_INTERVAL_MS
                setStatus("Live $fps fps, Empfang→Bild ${s.avgLatencyMs} ms, verworfen ${s.dropped}, Paketverlust $lost")
            }
            if (gopro.keepAlive().ok) failures = 0 else failures++
            if (failures >= 3) {
                setStatus("Verbindung zur GoPro verloren. Verbinde neu…")
                ui.post { if (alive()) restart() }
                return
            }
        }
    }

    companion object {
        private const val UDP_PORT = 8554
        private const val STATS_INTERVAL_MS = 2000L
    }
}
