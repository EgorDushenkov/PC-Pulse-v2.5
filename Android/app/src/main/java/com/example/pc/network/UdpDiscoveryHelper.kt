package com.example.pc.network

import android.util.Log
import com.example.pc.data.DiscoveredServer
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

object UdpDiscoveryHelper {

    private const val TAG = "UdpDiscovery"
    private const val DISCOVERY_PORT = 50010
    private const val DISCOVERY_MESSAGE = "PCPULSE_DISCOVER"
    private val gson = Gson()

    suspend fun discoverServers(timeoutMs: Long = 2000L): List<DiscoveredServer> = withContext(Dispatchers.IO) {
        val discovered = LinkedHashMap<String, DiscoveredServer>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 250
            }

            val payload = DISCOVERY_MESSAGE.toByteArray(Charsets.UTF_8)
            val targets = collectBroadcastAddresses()

            // Send broadcast probe twice (initial + slight retry) for Wi-Fi reliability
            for (target in targets) {
                try {
                    val packet = DatagramPacket(payload, payload.size, target, DISCOVERY_PORT)
                    socket.send(packet)
                } catch (e: Exception) {
                    Log.w(TAG, "Broadcast send failed for ${target.hostAddress}: ${e.message}")
                }
            }

            val buffer = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            var resent = false

            while (System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                if (!resent && remaining < timeoutMs / 2 && discovered.isEmpty()) {
                    resent = true
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                        } catch (_: Exception) {
                        }
                    }
                }

                try {
                    val recvPacket = DatagramPacket(buffer, buffer.size)
                    socket.receive(recvPacket)
                    val jsonText = String(recvPacket.data, 0, recvPacket.length, Charsets.UTF_8).trim()
                    val parsed = gson.fromJson(jsonText, DiscoveredServer::class.java)
                    if (parsed != null && parsed.app.equals("PCPulse", ignoreCase = true)) {
                        val resolvedIp = parsed.ip.ifBlank { recvPacket.address?.hostAddress ?: "" }
                        if (resolvedIp.isNotBlank()) {
                            val server = parsed.copy(
                                ip = resolvedIp,
                                name = parsed.name.ifBlank { resolvedIp }
                            )
                            discovered[resolvedIp] = server
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal timeout slice; continue until deadline
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse discovery response: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "UDP discovery error: ${e.message}", e)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
        discovered.values.toList()
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val addresses = LinkedHashSet<InetAddress>()
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val addr = ifaceAddr.address
                    val bcast = ifaceAddr.broadcast
                    if (addr is Inet4Address && bcast != null) {
                        addresses.add(bcast)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error enumerating broadcast addresses: ${e.message}")
        }
        return addresses.toList()
    }
}
