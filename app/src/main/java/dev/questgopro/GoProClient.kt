// Copyright (C) 2026 Markus Backes
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.questgopro

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/** Minimal Open GoPro HTTP client for the camera's own Wi-Fi access point (10.5.5.9). */
class GoProClient(private val host: String = "10.5.5.9", private val port: Int = 8080) {

    /** Result of one HTTP call: [code] is -1 if the request failed before a response arrived. */
    data class Result(val code: Int, val detail: String) {
        val ok get() = code in 200..299
        override fun toString() = if (code < 0) detail else "HTTP $code $detail".trim()
    }

    private fun get(path: String, timeoutMs: Int = 2500): Result {
        val url = "http://$host:$port$path"
        val conn = URL(url).openConnection() as HttpURLConnection
        val result = try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            val code = conn.responseCode
            val body = (if (code < 400) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            Result(code, body.take(200))
        } catch (e: Exception) {
            Result(-1, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            conn.disconnect()
        }
        Log.i(TAG, "GET $url -> $result")
        return result
    }

    fun version() = get("/gopro/version")

    /** Starts the MPEG-TS preview stream, sent by the camera as UDP to this device on [udpPort]. */
    fun startStream(udpPort: Int) = get("/gopro/camera/stream/start?port=$udpPort", 5000)

    fun stopStream() = get("/gopro/camera/stream/stop")

    fun keepAlive() = get("/gopro/camera/keep_alive")

    companion object {
        const val TAG = "GoProStream"
    }
}
