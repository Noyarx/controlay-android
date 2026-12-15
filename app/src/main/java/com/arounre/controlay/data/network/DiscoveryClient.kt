package com.arounre.controlay.data.network

import android.util.Log
import com.arounre.controlay.data.model.ReceiverInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Listens for UDP broadcasts and manages the lifecycle of discovered receivers.
 * Now acts as a Store: Maintains a list and prunes old entries.
 */
class DiscoveryClient(private val coroutineScope: CoroutineScope) {

    private val TAG = "DiscoveryClient"
    private val DISCOVERY_PORT = 8888
    private val PRUNE_INTERVAL_MS = 3000L
    private val RECEIVER_TIMEOUT_MS = 5000L

    private val knownReceivers = ConcurrentHashMap<String, ReceiverInfo>()

    private val _receivers = MutableStateFlow<List<ReceiverInfo>>(emptyList())
    val receivers = _receivers.asStateFlow()

    private val socketLock = Any()

    @Volatile
    private var discoveryGeneration = 0

    @Volatile
    private var discoveryJob: Job? = null

    @Volatile
    private var prunerJob: Job? = null

    @Volatile
    private var socket: DatagramSocket? = null

    fun startDiscovery() {
        synchronized(socketLock) {
            if (discoveryJob?.isActive == true) return

            val generation = ++discoveryGeneration
            discoveryJob = coroutineScope.launch(Dispatchers.IO) {
                runListenerLoop(generation)
            }

            prunerJob = coroutineScope.launch(Dispatchers.Default) {
                runPrunerLoop(generation)
            }
        }
    }

    private fun CoroutineScope.runListenerLoop(generation: Int) {
        var localSocket: DatagramSocket? = null
        try {
            val newSocket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            localSocket = newSocket

            val accepted = synchronized(socketLock) {
                if (generation == discoveryGeneration) {
                    socket = newSocket
                    true
                } else {
                    false
                }
            }
            if (!accepted) return

            Log.i(TAG, "Discovery listener started on port $DISCOVERY_PORT")

            val buffer = ByteArray(1024)

            while (isActive && generation == discoveryGeneration) {
                val packet = DatagramPacket(buffer, buffer.size)
                newSocket.receive(packet)

                if (generation != discoveryGeneration) break

                try {
                    val jsonStr = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = JSONObject(jsonStr)
                    val name = json.optString("name", "Unknown Receiver")
                    val targetPort = json.optInt("port", 0)
                    val ip = packet.address.hostAddress

                    if (targetPort in 1..65535 && ip != null) {
                        val info = ReceiverInfo(name, ip, targetPort, System.currentTimeMillis())

                        val uniqueKey = "$ip:$targetPort"

                        knownReceivers[uniqueKey] = info

                        publishState()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse discovery packet: ${e.message}")
                }
            }
        } catch (e: Exception) {
            if (isActive && generation == discoveryGeneration) {
                Log.e(TAG, "Discovery error: ${e.message}")
            } else {
                Log.d(TAG, "Discovery listener stopped: ${e.message}")
            }
        } finally {
            localSocket?.close()
            synchronized(socketLock) {
                if (socket === localSocket) socket = null
            }
        }
    }

    private suspend fun CoroutineScope.runPrunerLoop(generation: Int) {
        while (isActive && generation == discoveryGeneration) {
            delay(PRUNE_INTERVAL_MS)
            if (generation != discoveryGeneration) break
            val now = System.currentTimeMillis()
            var changed = false

            val iterator = knownReceivers.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value.lastSeen > RECEIVER_TIMEOUT_MS) {
                    iterator.remove()
                    changed = true
                    Log.d(TAG, "Pruned stale receiver: ${entry.value.name} (${entry.key})")
                }
            }

            if (changed) {
                publishState()
            }
        }
    }

    private fun publishState() {
        _receivers.update { knownReceivers.values.toList() }
    }

    fun stopDiscovery() {
        synchronized(socketLock) {
            discoveryGeneration++
            discoveryJob?.cancel()
            prunerJob?.cancel()
            socket?.close()
            socket = null
            discoveryJob = null
            prunerJob = null
        }

        knownReceivers.clear()
        _receivers.value = emptyList()
    }
}