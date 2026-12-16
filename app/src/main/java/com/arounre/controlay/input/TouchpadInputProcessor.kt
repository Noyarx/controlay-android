package com.arounre.controlay.input

import android.view.InputDevice
import android.view.MotionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks only the DS4 touchpad click. Coordinates and secondary buttons are intentionally ignored.
 */
class TouchpadInputProcessor {

    private val _isClickHeld = MutableStateFlow(false)
    val isClickHeld = _isClickHeld.asStateFlow()

    /**
     * Processes captured-pointer events. Returns true when the click state changed.
     */
    fun processCapturedPointerEvent(event: MotionEvent): Boolean {
        if (!isTouchpadEvent(event)) return false

        return when (event.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS ->
                if (event.actionButton == MotionEvent.BUTTON_PRIMARY) setClickHeld(true) else false

            MotionEvent.ACTION_BUTTON_RELEASE ->
                if (event.actionButton == MotionEvent.BUTTON_PRIMARY) setClickHeld(false) else false

            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE ->
                setClickHeld(event.isButtonPressed(MotionEvent.BUTTON_PRIMARY))

            MotionEvent.ACTION_CANCEL -> setClickHeld(false)

            else -> false
        }
    }

    fun release() {
        setClickHeld(false)
    }

    private fun isTouchpadEvent(event: MotionEvent): Boolean {
        val sources = event.device?.sources ?: event.source
        return sources and InputDevice.SOURCE_TOUCHPAD == InputDevice.SOURCE_TOUCHPAD
    }

    private fun setClickHeld(held: Boolean): Boolean {
        if (_isClickHeld.value == held) return false
        _isClickHeld.value = held
        return true
    }
}
