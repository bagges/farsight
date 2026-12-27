package dev.questgopro

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.PlayerView
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val gopro = GoProClient()
    private val session = AtomicInteger(0) // bumped to cancel the running session thread

    private lateinit var status: TextView
    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    @Volatile private var receiver: UdpTsReceiver? = null
    @Volatile private var live = false
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private val cm get() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        playerView = findViewById(R.id.player)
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
        live = false
        player?.release()
        player = null
        playerView.player = null
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCallback = null
        cm.bindProcessToNetwork(null)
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
        if (!alive()) return

        setStatus("GoPro gefunden. Starte Vorschau…")
        gopro.stopStream() // clears a stream left running by an earlier session
        val rx = UdpTsReceiver(UDP_PORT, cm.boundNetworkForProcess ?: findWifi()).start()
        receiver = rx
        val start = gopro.startStream(UDP_PORT)
        if (!start.ok) {
            setStatus("Kamera lehnt Stream ab: $start\nNeuer Versuch in 3 s…")
            Thread.sleep(3000)
            if (alive()) ui.post { if (alive()) restart() }
            return
        }
        ui.post { startPlayer(id) }

        // Keep the camera awake and detect loss of connection.
        var failures = 0
        while (alive()) {
            Thread.sleep(2000)
            if (!alive()) return
            // Until video shows up, report what the UDP receiver sees.
            if (!live) {
                setStatus("Warte auf Video…\n${rx.summary()}\nQuest-IP: ${wifiIp()}")
            }
            if (gopro.keepAlive().ok) failures = 0 else failures++
            if (failures >= 3) {
                setStatus("Verbindung zur GoPro verloren. Verbinde neu…")
                ui.post { if (alive()) restart() }
                return
            }
        }
    }

    private fun startPlayer(id: Int) {
        if (session.get() != id) return

        // Small buffers: trade smoothness for latency.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(200, 400, 40, 80)
            .build()
        val extractors = ExtractorsFactory {
            arrayOf(TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0), GoProTsReaderFactory()))
        }
        val rx = receiver ?: return
        val source = ProgressiveMediaSource.Factory(rx.dataSourceFactory, extractors)
            .createMediaSource(MediaItem.fromUri(Uri.parse("udp://0.0.0.0:$UDP_PORT")))

        val p = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                live = state == Player.STATE_READY
                if (live) setStatus("Live")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(GoProClient.TAG, "player error", error)
                setStatus("Stream-Fehler: ${error.errorCodeName}\n${error.cause?.message ?: ""}\nVerbinde neu…")
                ui.postDelayed({ if (session.get() == id) restart() }, 3000)
            }
        })
        playerView.player = p
        p.setMediaSource(source)
        p.playWhenReady = true
        p.prepare()
        player = p
        setStatus("Warte auf Video…")
    }

    companion object {
        private const val UDP_PORT = 8554
    }
}
