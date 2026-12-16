package com.arounre.controlay.ui.manager

import android.content.Context
import android.hardware.input.InputManager
import android.os.BatteryManager
import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.max
import kotlin.math.roundToInt

data class PointerDeviceInfo(
    val id: Int,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val sources: Int
) {
    val isTouchpad: Boolean
        get() = sources and InputDevice.SOURCE_TOUCHPAD == InputDevice.SOURCE_TOUCHPAD

    val isMouse: Boolean
        get() = !isTouchpad && (
            sources and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE ||
                sources and InputDevice.SOURCE_MOUSE_RELATIVE == InputDevice.SOURCE_MOUSE_RELATIVE
            )
}

class ControllerHardwareManager(context: Context) {

    private val TAG = "HardwareManager"
    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    /**
     * Emits a list of all active Gamepad/Joystick IDs.
     */
    val connectedDeviceIdsFlow: Flow<List<Int>> = callbackFlow {
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) {
                trySend(findAllControllerIds())
            }

            override fun onInputDeviceRemoved(deviceId: Int) {
                trySend(findAllControllerIds())
            }

            override fun onInputDeviceChanged(deviceId: Int) {
                trySend(findAllControllerIds())
            }
        }

        inputManager.registerInputDeviceListener(listener, null)
        trySend(findAllControllerIds())

        awaitClose {
            inputManager.unregisterInputDeviceListener(listener)
        }
    }

    /**
     * Emits active pointer devices that can be relevant for touchpad relay diagnostics.
     */
    val pointerDevicesFlow: Flow<List<PointerDeviceInfo>> = callbackFlow {
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) {
                trySend(findAllPointerDevices())
            }

            override fun onInputDeviceRemoved(deviceId: Int) {
                trySend(findAllPointerDevices())
            }

            override fun onInputDeviceChanged(deviceId: Int) {
                trySend(findAllPointerDevices())
            }
        }

        inputManager.registerInputDeviceListener(listener, null)
        trySend(findAllPointerDevices())

        awaitClose {
            inputManager.unregisterInputDeviceListener(listener)
        }
    }

    @Suppress("DEPRECATION")
    fun vibrate(deviceId: Int, largeMotor: Int, smallMotor: Int) {
        val device = inputManager.getInputDevice(deviceId) ?: return
        val shouldStop = largeMotor == 0 && smallMotor == 0
        val amplitude = max(largeMotor, smallMotor).coerceIn(1, 255)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = device.vibratorManager
            if (shouldStop) {
                vibratorManager.cancel()
            } else {
                val effect = VibrationEffect.createOneShot(5000, amplitude)
                vibratorManager.vibrate(CombinedVibration.createParallel(effect))
            }
            return
        }

        val vibrator = device.vibrator
        if (!vibrator.hasVibrator()) return

        if (shouldStop) vibrator.cancel()
        else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (vibrator.hasAmplitudeControl()) {
                    vibrator.vibrate(VibrationEffect.createOneShot(5000, amplitude))
                } else vibrator.vibrate(5000)
            } else vibrator.vibrate(5000)
        }
    }

    fun getControllerBatteryLevel(deviceId: Int): Int? {
        val device = inputManager.getInputDevice(deviceId) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val batteryState = device.batteryState
            if (batteryState.isPresent) {
                val capacity = batteryState.capacity
                if (capacity < 0f) return null
                return (capacity.coerceIn(0f, 1f) * 100).roundToInt()
            }
        }
        return null
    }

    fun getPhoneBatteryLevel(): Int {
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun findAllPointerDevices(): List<PointerDeviceInfo> {
        return inputManager.inputDeviceIds.asSequence()
            .mapNotNull { id -> inputManager.getInputDevice(id) }
            .mapNotNull { device ->
                val sources = device.sources
                val isTouchpad = sources and InputDevice.SOURCE_TOUCHPAD == InputDevice.SOURCE_TOUCHPAD
                val isMouse = sources and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE ||
                    sources and InputDevice.SOURCE_MOUSE_RELATIVE == InputDevice.SOURCE_MOUSE_RELATIVE

                if (!isTouchpad && !isMouse) return@mapNotNull null

                val info = PointerDeviceInfo(
                    id = device.id,
                    name = device.name,
                    vendorId = device.vendorId,
                    productId = device.productId,
                    sources = sources
                )
                Log.i(
                    TAG,
                    "Pointer device id=${info.id} name=${info.name} vendor=${info.vendorId} " +
                        "product=${info.productId} sources=0x${info.sources.toString(16)} " +
                        "touchpad=${info.isTouchpad} mouse=${info.isMouse}"
                )
                info
            }
            .toList()
    }

    private fun findAllControllerIds(): List<Int> {
        return inputManager.inputDeviceIds.asSequence()
            .mapNotNull { id -> inputManager.getInputDevice(id) }
            .filter { device ->
                val sources = device.sources
                (sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD) ||
                        (sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
            }
            .map { it.id }
            .toList()
    }
}