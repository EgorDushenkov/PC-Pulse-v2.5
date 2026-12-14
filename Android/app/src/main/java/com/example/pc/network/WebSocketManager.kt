package com.example.pc.network

import com.example.pc.*
import com.example.pc.data.*
import com.example.pc.network.*
import com.example.pc.ui.*

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.*
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

private class NoDelaySocketFactory : SocketFactory() {
    private val defaultFactory = getDefault()

    private fun configure(socket: Socket): Socket {
        try {
            socket.tcpNoDelay = true
        } catch (_: Exception) {
        }
        return socket
    }

    override fun createSocket(): Socket = configure(defaultFactory.createSocket())

    override fun createSocket(host: String?, port: Int): Socket =
        configure(defaultFactory.createSocket(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        configure(defaultFactory.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        configure(defaultFactory.createSocket(host, port))

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        configure(defaultFactory.createSocket(address, port, localAddress, localPort))
}

class WebSocketManager(
    private val gson: Gson, 
    private val token: String? = null,
    private val onStatusChanged: ((Boolean) -> Unit)? = null,
    private val onAuthFailed: (() -> Unit)? = null,
    private val onServerUnreachable: (() -> Unit)? = null,
    private val onServiceMessage: ((type: String, rawJson: String) -> Unit)? = null,
    private val onPongImmediate: ((pong: PongMessage, receivedNanos: Long) -> Unit)? = null,
    private val onStatsReceived: (PCStats) -> Unit
) {

    private var client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .socketFactory(NoDelaySocketFactory())
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var isConnected = false
    private var currentUrl: String? = null
    
    private val handler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable {
        val url = currentUrl
        if (!url.isNullOrEmpty()) {
            connect(url)
        }
    }

    fun connect(url: String) {
        if (url.isBlank()) return
        currentUrl = url
        val authenticatedUrl = if (!token.isNullOrEmpty()) {
            val separator = if (url.contains("?")) "&" else "?"
            "$url${separator}token=$token"
        } else {
            url
        }

        val request = try {
            Request.Builder().url(authenticatedUrl).build()
        } catch (e: Exception) {
            Log.e("WebSocket", "Invalid URL: $url", e)
            return
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                Log.d("WebSocket", "Connected to $url")
                try {
                    onStatusChanged?.invoke(true)
                } catch (e: Exception) {
                    Log.e("WebSocket", "onStatusChanged error", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val receivedNanos = System.nanoTime()
                try {
                    val element = JsonParser.parseString(text)
                    if (element != null && element.isJsonObject) {
                        val obj = element.asJsonObject
                        val typeEl = obj.get("type")
                        if (typeEl != null && !typeEl.isJsonNull) {
                            val msgType = typeEl.asString
                            if (msgType == "pong" || msgType == "worker_pong" || msgType == "voice_result" || !obj.has("cpu")) {
                                if (msgType == "pong" || msgType == "worker_pong") {
                                    onPongImmediate?.let { cb ->
                                        try {
                                            val pong = gson.fromJson(obj, PongMessage::class.java)
                                            cb.invoke(pong, receivedNanos)
                                        } catch (e: Exception) {
                                            Log.e("WebSocket", "Error parsing pong", e)
                                        }
                                    }
                                }
                                handler.post {
                                    try {
                                        onServiceMessage?.invoke(msgType, text)
                                    } catch (e: Exception) {
                                        Log.e("WebSocket", "onServiceMessage error", e)
                                    }
                                }
                                return
                            }
                        }
                    }
                    val stats = gson.fromJson(text, PCStats::class.java)
                    if (stats != null && stats.cpu != null) {
                        handler.post {
                            try {
                                onStatsReceived(stats)
                            } catch (e: Exception) {
                                Log.e("WebSocket", "onStatsReceived error", e)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("WebSocket", "Error parsing message", e)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                Log.d("WebSocket", "Closing: $code / $reason")
                
                if (code == 4001 || reason.contains("4001") || reason.contains("Unauthorized", ignoreCase = true)) {
                    Log.w("WebSocket", "Auth failed ($code), not reconnecting")
                    handler.removeCallbacks(reconnectRunnable)
                    try { onStatusChanged?.invoke(false) } catch (_: Exception) {}
                    handler.post { try { onAuthFailed?.invoke() } catch (_: Exception) {} }
                    return
                }
                
                try { webSocket.close(1000, null) } catch (_: Exception) {}
                try { onStatusChanged?.invoke(false) } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val wasConnected = isConnected
                isConnected = false
                Log.e("WebSocket", "Failure: ${t.message}, code: ${response?.code()}")
                try { onStatusChanged?.invoke(false) } catch (_: Exception) {}
                
                if (response?.code() == 401 || response?.code() == 403 || response?.code() == 4001 ||
                    t.message?.contains("4001") == true || t.message?.contains("Unauthorized", ignoreCase = true) == true) {
                    Log.w("WebSocket", "Auth failed in onFailure (${response?.code()}), not reconnecting")
                    handler.removeCallbacks(reconnectRunnable)
                    handler.post { try { onAuthFailed?.invoke() } catch (_: Exception) {} }
                    return
                }

                if (!wasConnected) {
                    handler.post { try { onServerUnreachable?.invoke() } catch (_: Exception) {} }
                }
                
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                Log.d("WebSocket", "Closed: $code / $reason")
                
                if (code == 4001 || reason.contains("4001") || reason.contains("Unauthorized", ignoreCase = true)) {
                    Log.w("WebSocket", "Auth failed (4001), not reconnecting")
                    handler.removeCallbacks(reconnectRunnable)
                    handler.post { try { onAuthFailed?.invoke() } catch (_: Exception) {} }
                    return
                }
                
                try { onStatusChanged?.invoke(false) } catch (_: Exception) {}
            }
        })
    }

    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, 5000)
    }

    fun isConnected(): Boolean = isConnected

    fun sendRawJsonFast(json: String): Boolean {
        if (!isConnected) return false
        return try {
            webSocket?.send(json) == true
        } catch (e: Exception) {
            Log.e("WebSocket", "sendRawJsonFast error", e)
            false
        }
    }

    fun sendCommand(action: String, params: Map<String, Any?> = emptyMap()) {
        if (!isConnected) return
        try {
            val command = mutableMapOf<String, Any?>("action" to action)
            command.putAll(params)
            val json = gson.toJson(command)
            webSocket?.send(json)
        } catch (e: Exception) {
            Log.e("WebSocket", "sendCommand error", e)
        }
    }

    fun disconnect() {
        handler.removeCallbacks(reconnectRunnable)
        try {
            webSocket?.close(1000, "App closed")
        } catch (_: Exception) {
        }
        webSocket = null
        isConnected = false
    }
}
