package com.arounre.controlay.ui.components

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View

/**
 * A tiny focusable view that owns window-wide pointer capture while touchpad relay is active.
 * It only reports captured pointer events; the touchpad input processor filters them to the
 * touchpad and tracks the primary click.
 */
class TouchpadCaptureView(context: Context) : View(context) {

    var onPointerEvent: ((MotionEvent) -> Unit)? = null
    var onCaptureChanged: ((Boolean) -> Unit)? = null

    private var captureEnabled = false
    private var retryAttempts = 0
    private var lastCaptureState = false

    private val retryRunnable = Runnable { requestCaptureIfPossible() }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setCaptureEnabled(enabled: Boolean) {
        if (captureEnabled == enabled) return

        captureEnabled = enabled
        removeCallbacks(retryRunnable)
        retryAttempts = 0

        if (enabled) {
            post {
                requestFocus()
                requestCaptureIfPossible()
            }
        } else {
            releaseCapture()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (captureEnabled) {
            post {
                requestFocus()
                requestCaptureIfPossible()
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(retryRunnable)
        captureEnabled = false
        releaseCapture()
        onCaptureChanged?.invoke(false)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)

        if (hasWindowFocus) {
            if (captureEnabled) {
                retryAttempts = 0
                post {
                    requestFocus()
                    requestCaptureIfPossible()
                }
            }
        } else {
            releaseCapture()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)

        if (gainFocus) {
            if (captureEnabled) requestCaptureIfPossible()
        } else {
            // Losing focus (for example to a Compose control) drops pointer capture. Keep the
            // relay alive by releasing the click and retrying focus/capture shortly after.
            releaseCapture()
            if (captureEnabled) scheduleRetry()
        }
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)

        if (hasCapture) {
            retryAttempts = 0
            removeCallbacks(retryRunnable)
            notifyCaptureChanged(true)
        } else {
            notifyCaptureChanged(false)
            if (captureEnabled) scheduleRetry()
        }
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        onPointerEvent?.invoke(event)
        return true
    }

    private fun requestCaptureIfPossible() {
        if (!captureEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!isAttachedToWindow || !hasWindowFocus()) return

        if (!hasFocus()) {
            requestFocus()
            if (!hasFocus()) {
                scheduleRetry()
                return
            }
        }

        if (hasPointerCapture()) {
            retryAttempts = 0
            notifyCaptureChanged(true)
            return
        }

        if (retryAttempts >= MAX_CAPTURE_ATTEMPTS) {
            notifyCaptureChanged(false)
            return
        }

        retryAttempts++
        try {
            requestPointerCapture()
        } catch (e: IllegalStateException) {
            // Focus or window state changed between the checks and the call.
            scheduleRetry()
            return
        }
        scheduleRetry()
    }

    private fun scheduleRetry() {
        if (!captureEnabled) return
        if (retryAttempts >= MAX_CAPTURE_ATTEMPTS) {
            notifyCaptureChanged(false)
            return
        }

        removeCallbacks(retryRunnable)
        postDelayed(retryRunnable, CAPTURE_RETRY_DELAY_MS)
    }

    private fun releaseCapture() {
        removeCallbacks(retryRunnable)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasPointerCapture()) {
            releasePointerCapture()
        }
        notifyCaptureChanged(false)
    }

    private fun notifyCaptureChanged(hasCapture: Boolean) {
        if (lastCaptureState == hasCapture) return
        lastCaptureState = hasCapture
        onCaptureChanged?.invoke(hasCapture)
    }

    private companion object {
        private const val MAX_CAPTURE_ATTEMPTS = 3
        private const val CAPTURE_RETRY_DELAY_MS = 250L
    }
}
