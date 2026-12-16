package com.arounre.controlay.ui.components

import android.view.MotionEvent
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner

/**
 * Hosts a [TouchpadCaptureView] that owns pointer capture while touchpad relay is active.
 * Capture is only requested while [enabled] and the activity is resumed; every change that
 * disables it also releases the physical click through [onCaptureChanged].
 */
@Composable
fun TouchpadCaptureHost(
    enabled: Boolean,
    onPointerEvent: (MotionEvent) -> Unit,
    onCaptureChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val view = LocalView.current
    val lifecycleOwner: LifecycleOwner? = (LocalActivity.current as? LifecycleOwner)
        ?: view.findViewTreeLifecycleOwner()
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(
            lifecycleOwner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        )
    }
    val pointerEventState = rememberUpdatedState(onPointerEvent)
    val captureChangedState = rememberUpdatedState(onCaptureChanged)

    DisposableEffect(lifecycleOwner) {
        val owner = lifecycleOwner ?: return@DisposableEffect onDispose { }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP -> isResumed = false
                else -> Unit
            }
        }

        owner.lifecycle.addObserver(observer)
        isResumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

        onDispose {
            owner.lifecycle.removeObserver(observer)
        }
    }

    // Read in composition scope so lifecycle changes recompose and re-run the update lambda;
    // a state read only inside update would not trigger recomposition.
    val shouldCapture = enabled && isResumed

    AndroidView(
        factory = { context ->
            TouchpadCaptureView(context).apply {
                this.onPointerEvent = { event -> pointerEventState.value(event) }
                this.onCaptureChanged = { active -> captureChangedState.value(active) }
            }
        },
        modifier = modifier,
        update = { captureView ->
            captureView.onPointerEvent = { event -> pointerEventState.value(event) }
            captureView.onCaptureChanged = { active -> captureChangedState.value(active) }
            captureView.setCaptureEnabled(shouldCapture)
        }
    )
}
