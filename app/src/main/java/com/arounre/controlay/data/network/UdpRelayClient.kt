package com.arounre.controlay.data.network

import android.util.Log
import com.arounre.controlay.data.model.BatteryState
import com.arounre.controlay.data.model.ControllerState
import com.arounre.controlay.data.serialization.RelaySerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

data class RumbleCommand(val slotId: Int, val largeMotor: Int, val smallMotor: Int)

class UdpRelayClient(private val coroutineScope: CoroutineScope) {

    private val TAG = "UdpRelayClient"

    sealed class RelayStatus {
        object Stopped : RelayStatus()
        data class Relaying(val ip: String, val port: Int) : RelayStatus()
        data class Error(val message: String) : RelayStatus()
    }

    private val _status = MutableSharedFlow<RelayStatus>()
    val status = _status.asSharedFlow()

    private val _rumbleEvents = MutableSharedFlow<RumbleCommand>()
    val rumbleEvents = _rumbleEvents.asSharedFlow()

    private val slotStateChannels = ConcurrentHashMap<Int, Channel<ControllerState>>()
    private val slotBatteryChannels = ConcurrentHashMap<Int, Channel<BatteryState>>()
    private val slotStateJobs = ConcurrentHashMap<Int, Job>()
    private val slotBatteryJobs = ConcurrentHashMap<Int, Job>()

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var targetAddress: InetAddress? = null

    @Volatile
    private var targetPort: Int = 0

    @Volatile
    private var listenerJob: Job? = null

    @Synchronized
    fun start(ipAddress: String, port: Int) {
        if (listenerJob?.isActive == true) return

        val address: InetAddress
        try {
            address = InetAddress.getByName(ipAddress)
        } catch (e: Exception) {
            coroutineScope.launch { _status.emit(RelayStatus.Error("Invalid IP: ${e.message}")) }
            return
        }

        val newSocket: DatagramSocket
        try {
            newSocket = DatagramSocket()
        } catch (e: Exception) {
            coroutineScope.launch { _status.emit(RelayStatus.Error("Socket Error: ${e.message}")) }
            return
        }

        udpSocket?.close()
        udpSocket = newSocket
        targetAddress = address
        targetPort = port

        coroutineScope.launch { _status.emit(RelayStatus.Relaying(ipAddress, port)) }
        Log.i(TAG, "Relay started to $ipAddress:$port")

        startReceiver()
    }

    private fun startReceiver() {
        val socket = udpSocket ?: return

        listenerJob = coroutineScope.launch(Dispatchers.IO) {
            val buffer = ByteArray(3)
            val packet = DatagramPacket(buffer, buffer.size)

            try {
                while (isActive) {
                    socket.receive(packet)

                    if (packet.address == targetAddress && packet.length >= 3) {
                        val slotId = buffer[0].toUByte().toInt()
                        val largeMotor = buffer[1].toUByte().toInt()
                        val smallMotor = buffer[2].toUByte().toInt()
                        _rumbleEvents.emit(RumbleCommand(slotId, largeMotor, smallMotor))
                    }
                }
            } catch (_: Exception) {
                if (isActive) handleSocketClosure()
            }
        }
    }

    @Synchronized
    fun sendState(state: ControllerState) {
        val address = targetAddress ?: return
        val port = targetPort

        val ch = slotStateChannels[state.slotId] ?: run {
            val newChannel = Channel<ControllerState>(Channel.CONFLATED)
            slotStateChannels[state.slotId] = newChannel

            slotStateJobs[state.slotId] = coroutineScope.launch(Dispatchers.IO) {
                // Unique zero-alloc serializer per slot coroutine guarantees lock-free safety
                val serializer = RelaySerializer()
                val packet = DatagramPacket(ByteArray(0), 0, address, port)
                for (s in newChannel) {
                    try {
                        val socket = udpSocket ?: break
                        packet.setData(serializer.serializeState(s))
                        socket.send(packet)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to send state packet: ${e.message}")
                    }
                }
            }
            newChannel
        }
        ch.trySend(state)
    }

    @Synchronized
    fun sendBattery(state: BatteryState) {
        val address = targetAddress ?: return
        val port = targetPort

        val ch = slotBatteryChannels[state.slotId] ?: run {
            val newChannel = Channel<BatteryState>(Channel.CONFLATED)
            slotBatteryChannels[state.slotId] = newChannel

            slotBatteryJobs[state.slotId] = coroutineScope.launch(Dispatchers.IO) {
                val serializer = RelaySerializer()
                val packet = DatagramPacket(ByteArray(0), 0, address, port)
                for (s in newChannel) {
                    try {
                        val socket = udpSocket ?: break
                        packet.setData(serializer.serializeBattery(s))
                        socket.send(packet)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to send battery packet: ${e.message}")
                    }
                }
            }
            newChannel
        }
        ch.trySend(state)
    }

    @Synchronized
    fun removeSlot(slotId: Int) {
        slotStateJobs.remove(slotId)?.cancel()
        slotBatteryJobs.remove(slotId)?.cancel()
        slotStateChannels.remove(slotId)?.close()
        slotBatteryChannels.remove(slotId)?.close()
    }

    @Synchronized
    fun stop(finalState: ControllerState? = null) {
        if (finalState != null) sendStateDirect(finalState)
        stopNow()
    }

    @Synchronized
    private fun stopNow() {
        stopInternal()
        coroutineScope.launch { _status.emit(RelayStatus.Stopped) }
    }

    private fun sendStateDirect(state: ControllerState) {
        val socket = udpSocket ?: return
        val address = targetAddress ?: return
        val port = targetPort

        try {
            val data = RelaySerializer().serializeState(state)
            socket.send(DatagramPacket(data, data.size, address, port))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send final state packet: ${e.message}")
        }
    }

    @Synchronized
    private fun stopInternal() {
        slotStateJobs.values.forEach { it.cancel() }
        slotBatteryJobs.values.forEach { it.cancel() }
        slotStateChannels.values.forEach { it.close() }
        slotBatteryChannels.values.forEach { it.close() }
        slotStateJobs.clear()
        slotBatteryJobs.clear()
        slotStateChannels.clear()
        slotBatteryChannels.clear()

        listenerJob?.cancel()
        listenerJob = null

        udpSocket?.close()
        udpSocket = null
        targetAddress = null
        targetPort = 0
    }

    private fun handleSocketClosure() {
        stopInternal()
        coroutineScope.launch {
            _status.emit(RelayStatus.Error("Connection lost"))
            _status.emit(RelayStatus.Stopped)
        }
    }
}