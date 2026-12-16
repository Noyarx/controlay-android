package com.arounre.controlay.ui

import android.app.Application
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arounre.controlay.data.model.BatteryState
import com.arounre.controlay.data.model.ControllerState
import com.arounre.controlay.data.model.ReceiverInfo
import com.arounre.controlay.data.network.DiscoveryClient
import com.arounre.controlay.data.network.UdpRelayClient
import com.arounre.controlay.data.preferences.UserPreferences
import com.arounre.controlay.input.ControllerInputProcessor
import com.arounre.controlay.input.DeviceHalf
import com.arounre.controlay.input.TouchpadInputProcessor
import com.arounre.controlay.ui.manager.ControllerHardwareManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

private const val TOUCHPAD_MIN_PULSE_MS = 40L
private const val STATE_HEARTBEAT_MS = 1000L

data class PlayerSlotInfo(
    val full: Int? = null,
    val left: Int? = null,
    val right: Int? = null,
    val deviceNames: List<String> = emptyList()
) {
    fun getLowest(): Int? {
        val levels = listOfNotNull(full, left, right)
        return if (levels.isNotEmpty()) levels.minOrNull() else null
    }
    val isActive = deviceNames.isNotEmpty()
    val hasBatteryData = full != null || left != null || right != null
}

data class ConnectionUiState(
    val ipAddress: String = "192.168.1.100",
    val port: String = "12345",
    val slotMapping: Map<Int, Int> = emptyMap(),
    val isManualMode: Boolean = false,
    val isDimModeActive: Boolean = false,
    val selectedServer: ReceiverInfo? = null
) {
    val isIpValid: Boolean get() = ipAddress.matches(IP_REGEX.toRegex())
    val isPortValid: Boolean get() = port.toIntOrNull() in 1..65535
    val isReadyToConnect: Boolean
        get() = isIpValid && isPortValid && (isManualMode || selectedServer != null)

    companion object {
        private const val IP_REGEX = "^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$"
    }
}

/** Current touchpad click state, bound to the local slot that owns the touchpad. */
data class TouchpadClickState(
    val slotId: Int? = null,
    val held: Boolean = false
)

/** UI-facing touchpad status: supported, enabled, resolved to a slot, capturing. */
data class TouchpadUiState(
    val isSupported: Boolean = false,
    /** True only when every detected touchpad maps deterministically to a controller slot. */
    val isResolved: Boolean = false,
    /** Slot used when a captured event does not expose its own device (common single-touchpad case). */
    val slotId: Int? = null,
    val hasMouse: Boolean = false,
    val isEnabled: Boolean = false,
    val isCaptureActive: Boolean = false,
    val touchpadName: String? = null
)

class ControllerViewModel(application: Application) : AndroidViewModel(application) {

    private val TAG = "ControllerViewModel"
    private val hardwareManager = ControllerHardwareManager(application)
    private val inputProcessor = ControllerInputProcessor()
    private val touchpadInput = TouchpadInputProcessor()
    private val userPreferences = UserPreferences(application)

    private val relayClient = UdpRelayClient(viewModelScope)
    private val discoveryClient = DiscoveryClient(viewModelScope)

    private val slotJobs = ConcurrentHashMap<Int, Job>()

    private val _uiState = MutableStateFlow(
        ConnectionUiState(
            ipAddress = userPreferences.getIpAddress("192.168.1.100"),
            port = userPreferences.getPort("12345"),
            slotMapping = userPreferences.getSlotMapping()
        )
    )
    val uiState = _uiState.asStateFlow()

    val discoveredServers = discoveryClient.receivers
        .map { list -> list.sortedWith(compareBy<ReceiverInfo> { it.name }.thenBy { it.ip }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val relayStatus = relayClient.status
        .stateIn(viewModelScope, SharingStarted.Lazily, UdpRelayClient.RelayStatus.Stopped)

    val isRelaying = relayStatus.map { it is UdpRelayClient.RelayStatus.Relaying }
        .stateIn(viewModelScope, SharingStarted.Lazily, false)

    private val connectedControllers = hardwareManager.connectedDeviceIdsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isControllerDetected = inputProcessor.playerStates
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val touchpadEnabled = MutableStateFlow(userPreferences.isTouchpadRelayEnabled())
    private val touchpadCaptureActive = MutableStateFlow(false)

    private val _touchpadClick = MutableStateFlow(TouchpadClickState())
    private val touchpadClick = _touchpadClick.asStateFlow()

    private var touchpadPressJob: Job? = null
    private var touchpadPressAt = 0L

    private val pointerDevices = hardwareManager.pointerDevicesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val touchpadUiState = combine(
        pointerDevices,
        inputProcessor.playerStates,
        touchpadEnabled,
        touchpadCaptureActive,
        isRelaying
    ) { devices, _, enabled, captureActive, relaying ->
        val touchpads = devices.filter { it.isTouchpad }
        val resolvedSlots = touchpads.map { device ->
            inputProcessor.resolveSlotForPointerDevice(device.vendorId, device.productId)
        }
        TouchpadUiState(
            isSupported = touchpads.isNotEmpty(),
            isResolved = touchpads.isNotEmpty() && resolvedSlots.all { it != null },
            slotId = resolvedSlots.distinct().singleOrNull(),
            hasMouse = devices.any { it.isMouse },
            isEnabled = enabled,
            isCaptureActive = captureActive && relaying,
            touchpadName = touchpads.firstOrNull()?.name
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        TouchpadUiState(isEnabled = userPreferences.isTouchpadRelayEnabled())
    )

    val isTouchpadCaptureRequested = combine(touchpadUiState, isRelaying) { touchpad, relaying ->
        touchpad.isEnabled && touchpad.isSupported && touchpad.isResolved && relaying
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val batteryUpdateTrigger = flow {
        while (true) { emit(Unit); delay(2000) }
    }

    val playerSlotInfo = batteryUpdateTrigger.combine(inputProcessor.playerStates) { _, states ->
        states.keys.associateWith { slotId -> pollSlotInfo(slotId) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())


    init {
        discoveryClient.startDiscovery()

        observeHardwareChanges()
        observeActiveSlots()
        observeTouchpadAvailability()
        setupAutoDisconnect()
        setupRumbleReceiver()
    }

    private fun observeHardwareChanges() {
        connectedControllers
            .onEach { ids -> inputProcessor.retainDevices(ids) }
            .launchIn(viewModelScope)
    }

    private fun observeActiveSlots() {
        inputProcessor.playerStates
            .map { it.keys }
            .distinctUntilChanged()
            .onEach { activeSlots ->
                val removed = slotJobs.keys - activeSlots
                removed.forEach { localSlotId ->
                    slotJobs.remove(localSlotId)?.cancel()
                    val targetNetworkId = _uiState.value.slotMapping[localSlotId] ?: localSlotId
                    relayClient.removeSlot(targetNetworkId)
                }

                val added = activeSlots - slotJobs.keys
                added.forEach { localSlotId ->
                    slotJobs[localSlotId] = launchSlotPipeline(localSlotId)
                }
            }
            .launchIn(viewModelScope)
    }

    private fun observeTouchpadAvailability() {
        // Any path that makes the touchpad unusable must release the click, otherwise the
        // receiver could keep the virtual touchpad button pressed.
        isTouchpadCaptureRequested
            .onEach { requested -> if (!requested) releaseTouchpadClick() }
            .launchIn(viewModelScope)
    }

    private fun launchSlotPipeline(localSlotId: Int): Job = viewModelScope.launch {
        val slotStates = inputProcessor.playerStates
            .mapNotNull { it[localSlotId] }
            .distinctUntilChanged()

        val slotTouchpadClick = touchpadClick
            .map { it.slotId == localSlotId && it.held }
            .distinctUntilChanged()

        launch {
            combine(slotStates, slotTouchpadClick, isRelaying) { state, click, relaying ->
                if (relaying) state.copy(touchpadClick = click) else null
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { state ->
                    relayClient.sendState(state.copy(slotId = networkSlotId(localSlotId)))
                }
        }

        launch {
            // The state stream is change-driven, so a held touchpad click needs its own
            // heartbeat to stay under the receiver's 3 second timeout. `slotTouchpadClick`
            // also emits `false` on release, so `collectLatest` cancels the loop immediately
            // instead of leaving it running for the rest of the relay session.
            slotTouchpadClick.collectLatest { held ->
                while (held) {
                    delay(STATE_HEARTBEAT_MS)
                    if (!isRelaying.value) break
                    val state = inputProcessor.playerStates.value[localSlotId] ?: break
                    relayClient.sendState(
                        state.copy(
                            slotId = networkSlotId(localSlotId),
                            touchpadClick = true
                        )
                    )
                }
            }
        }

        launch {
            batteryUpdateTrigger
                .combine(isRelaying) { _, relaying -> relaying }
                .filter { it }
                .collect {
                    val ctrlLevel = pollSlotInfo(localSlotId).getLowest() ?: -1
                    val phoneLevel = hardwareManager.getPhoneBatteryLevel()
                    relayClient.sendBattery(
                        BatteryState(networkSlotId(localSlotId), ctrlLevel, phoneLevel)
                    )
                }
        }
    }

    private fun setupAutoDisconnect() {
        isControllerDetected
            .onEach { detected -> if (!detected && isRelaying.value) stopRelay() }
            .launchIn(viewModelScope)
    }

    private fun setupRumbleReceiver() {
        relayClient.rumbleEvents
            .onEach { command ->
                // Reverse map from network slot to local slot
                val mapping = _uiState.value.slotMapping
                val localSlotId = mapping.entries.firstOrNull { it.value == command.slotId }?.key
                    ?: (if (!mapping.containsValue(command.slotId)) command.slotId else null)

                if (localSlotId != null) {
                    val targetDevices = inputProcessor.getDevicesForSlot(localSlotId)
                    targetDevices.forEach { device ->
                        hardwareManager.vibrate(device.id, command.largeMotor, command.smallMotor)
                    }
                }
            }
            .launchIn(viewModelScope)
    }

    private fun pollSlotInfo(slotId: Int): PlayerSlotInfo {
        var full: Int? = null
        var left: Int? = null
        var right: Int? = null
        val names = mutableListOf<String>()

        inputProcessor.getDevicesForSlot(slotId).forEach { device ->
            names.add(device.name)

            val level = hardwareManager.getControllerBatteryLevel(device.id)
            if (level != null) {
                when (device.halfType) {
                    DeviceHalf.FULL -> full = level
                    DeviceHalf.LEFT -> left = level
                    DeviceHalf.RIGHT -> right = level
                }
            }
        }
        return PlayerSlotInfo(full, left, right, names)
    }

    fun setManualMode(isManual: Boolean) {
        _uiState.update { it.copy(isManualMode = isManual, selectedServer = if (isManual) null else it.selectedServer) }
    }

    fun onServerSelected(server: ReceiverInfo) {
        _uiState.update { it.copy(selectedServer = server, ipAddress = server.ip, port = server.port.toString()) }
    }

    fun updateSlotMapping(localSlotId: Int, newNetworkSlotId: Int) {
        if (newNetworkSlotId !in 0..3) return

        val currentMapping = _uiState.value.slotMapping.toMutableMap()
        val oldNetworkSlotId = currentMapping[localSlotId] ?: localSlotId

        // Find if another local slot is currently using the requested network slot
        val conflictingLocalSlot = currentMapping.entries.firstOrNull { it.value == newNetworkSlotId }?.key

        // Swap mapping to prevent overlaps
        if (conflictingLocalSlot != null && conflictingLocalSlot != localSlotId) {
            currentMapping[conflictingLocalSlot] = oldNetworkSlotId
        }
        currentMapping[localSlotId] = newNetworkSlotId

        userPreferences.saveSlotMapping(currentMapping)
        _uiState.update { it.copy(slotMapping = currentMapping) }
    }

    fun onIpAddressChange(newIp: String) { stopRelay(); _uiState.update { it.copy(ipAddress = newIp, selectedServer = null) } }
    fun onPortChange(newPort: String) { stopRelay(); _uiState.update { it.copy(port = newPort, selectedServer = null) } }
    fun setDimMode(isActive: Boolean) { _uiState.update { it.copy(isDimModeActive = isActive) } }

    fun startRelay() {
        val st = _uiState.value
        if (!st.isReadyToConnect) return
        userPreferences.saveConnectionDetails(st.ipAddress, st.port)
        discoveryClient.stopDiscovery()
        relayClient.start(st.ipAddress, st.port.toInt())
    }

    fun stopRelay() {
        val heldTouchpad = forceReleaseTouchpadClick()
        val finalState = heldTouchpad?.slotId?.let { localSlotId ->
            val current = inputProcessor.playerStates.value[localSlotId]
                ?: ControllerState(slotId = localSlotId)
            current.copy(slotId = networkSlotId(localSlotId), touchpadClick = false)
        }

        relayClient.stop(finalState)
        discoveryClient.startDiscovery()
        _uiState.update { it.copy(selectedServer = null) }
    }

    fun setTouchpadRelayEnabled(enabled: Boolean) {
        userPreferences.setTouchpadRelayEnabled(enabled)
        touchpadEnabled.value = enabled
        if (!enabled) {
            forceReleaseTouchpadClick()
        }
    }

    /**
     * Receives captured pointer events from [com.arounre.controlay.ui.components.TouchpadCaptureView].
     * Only DS4 touchpad clicks are relayed, never a real mouse.
     */
    fun handleTouchpadPointerEvent(event: MotionEvent) {
        if (!touchpadInput.processCapturedPointerEvent(event)) return

        if (!touchpadInput.isClickHeld.value) {
            releaseTouchpadClick()
            return
        }

        // Capture is released asynchronously; never latch a press outside an active relay.
        if (!isRelaying.value) {
            touchpadInput.release()
            return
        }

        val device = event.device
        val slotId = if (device != null) {
            inputProcessor.resolveSlotForPointerDevice(device.vendorId, device.productId)
        } else {
            touchpadUiState.value.slotId
        }

        if (slotId == null) {
            val descriptor = device?.let { "${it.vendorId}/${it.productId}" } ?: "unknown"
            Log.w(
                TAG,
                "Touchpad click ignored: no unambiguous slot for device=$descriptor"
            )
            touchpadInput.release()
            return
        }

        touchpadPressJob?.cancel()
        touchpadPressAt = SystemClock.uptimeMillis()
        _touchpadClick.value = TouchpadClickState(slotId, held = true)
    }

    fun onTouchpadCaptureChanged(active: Boolean) {
        touchpadCaptureActive.value = active
        if (!active) releaseTouchpadClick()
    }

    /**
     * Releases the click, keeping it pressed for [TOUCHPAD_MIN_PULSE_MS] so a fast tap still
     * produces at least one packet with the touchpad flag set.
     */
    private fun releaseTouchpadClick() {
        touchpadInput.release()

        val current = _touchpadClick.value
        if (!current.held) return

        val remaining = (touchpadPressAt + TOUCHPAD_MIN_PULSE_MS) - SystemClock.uptimeMillis()
        touchpadPressJob?.cancel()
        touchpadPressJob = viewModelScope.launch {
            if (remaining > 0) delay(remaining)
            val latest = _touchpadClick.value
            if (latest.held) _touchpadClick.value = latest.copy(held = false)
        }
    }

    /** Releases immediately and returns the snapshot that was held, if any. */
    private fun forceReleaseTouchpadClick(): TouchpadClickState? {
        touchpadInput.release()
        touchpadPressJob?.cancel()
        touchpadPressJob = null

        val current = _touchpadClick.value
        if (!current.held) return null

        _touchpadClick.value = current.copy(held = false)
        return current
    }

    private fun networkSlotId(localSlotId: Int): Int =
        _uiState.value.slotMapping[localSlotId] ?: localSlotId

    fun handleKeyEvent(event: KeyEvent) = inputProcessor.processKeyEvent(event)
    fun handleMotionEvent(event: MotionEvent) = inputProcessor.processMotionEvent(event)

    override fun onCleared() {
        val heldTouchpad = forceReleaseTouchpadClick()
        val finalState = heldTouchpad?.slotId?.let { localSlotId ->
            val current = inputProcessor.playerStates.value[localSlotId]
                ?: ControllerState(slotId = localSlotId)
            current.copy(slotId = networkSlotId(localSlotId), touchpadClick = false)
        }

        relayClient.stop(finalState)
        discoveryClient.stopDiscovery()
        super.onCleared()
    }
}
