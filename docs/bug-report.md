# Controlay Android — Bug Report and Fix Log

**Date:** 2026-12-15 (updated 2026-12-16 for the touchpad pass)  
**Scope:** Code review of the Android relay app, with focus on input handling, UDP relay lifecycle, discovery, and readiness for DS4 touchpad support.  
**Note:** No code was changed during the initial review. This document records each issue, the suggested solution, priority, and the implementation status.

## Verification

- `:app:compileDebugKotlin` — **passed**
- `:app:testDebugUnitTest` — **passed** (`RelaySerializerTest` 4 tests + existing template test)

**Files changed in this pass:**
- `app/src/main/java/com/arounre/controlay/data/network/DiscoveryClient.kt`
- `app/src/main/java/com/arounre/controlay/data/network/UdpRelayClient.kt`
- `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt`
- `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt`
- `app/src/main/java/com/arounre/controlay/ui/manager/ControllerHardwareManager.kt`
- `docs/bug-report.md`

**Touchpad pass additions (2026-12-16):**
- `app/src/main/java/com/arounre/controlay/input/TouchpadInputProcessor.kt`
- `app/src/main/java/com/arounre/controlay/ui/components/TouchpadCaptureView.kt`
- `app/src/main/java/com/arounre/controlay/ui/components/TouchpadCaptureHost.kt`
- `app/src/main/java/com/arounre/controlay/ui/components/TouchpadSettingsCard.kt`
- `app/src/main/java/com/arounre/controlay/data/model/RelayPayload.kt`, `PacketConfig.kt`, `RelaySerializer.kt`
- `app/src/main/java/com/arounre/controlay/data/preferences/UserPreferences.kt`
- `app/src/main/java/com/arounre/controlay/ui/components/ControllerRelayScreen.kt`
- `app/src/test/java/com/arounre/controlay/data/serialization/RelaySerializerTest.kt`
- `docs/touchpad-mapping-plan.md`

## Priority and status legend

| Priority | Meaning |
|---|---|
| **Critical** | Data loss, crash, or a core feature completely broken in common use. |
| **High** | Likely to break a supported controller or relay session, or a race that can silently disable discovery/relay. |
| **Medium** | Incorrect behavior in edge cases, compatibility risk, or degraded UX. |
| **Low** | Cleanup, minor robustness, or maintainability issue. |

| Status | Meaning |
|---|---|
| **Fixed** | Implemented in this pass. |
| **Deferred** | Confirmed issue, but requires hardware/protocol/design work or device testing before changing. |
| **Design note** | Intentional behavior or future-feature constraint, not a defect to fix now. |

## Summary

| ID | Issue | Priority | Status |
|---|---|---|---|
| BUG-01 | Discovery listener cleanup can close a newly started socket | High | Fixed |
| BUG-02 | `UdpRelayClient` shared state is unsynchronized and can NPE during stop/start | High | Fixed |
| BUG-03 | State is only sent on change; a lost UDP packet leaves stale state | Medium | Deferred (touchpad hold now heartbeats) |
| BUG-04 | DS4 touchpad pointer events never reach the relay pipeline | High (feature) | Fixed (click only) |
| BUG-05 | Analog triggers on `AXIS_BRAKE`/`AXIS_GAS` can be overridden by digital L2/R2 fallback | High | Fixed |
| BUG-06 | Analog deadzone is applied to trigger axes | Medium | Fixed |
| BUG-07 | Ghost-D-pad heuristic can suppress real D-pad presses | Medium | Deferred |
| BUG-08 | Half-controller detection/right-stick remap is name- and axis-heuristic based | Medium | Deferred |
| BUG-09 | `AXIS_RX`/`AXIS_RY` are ignored and some controller keys are swallowed unmapped | Medium | Deferred |
| BUG-10 | Vibration is always a 5-second one-shot with merged motor strengths | Medium | Deferred |
| BUG-11 | Unknown/negative controller battery capacity can produce invalid percentages | Low | Fixed |
| BUG-12 | Redundant battery polling and redundant discovery restart during `onCleared` | Low | Partially fixed |
| BUG-13 | Scan-mode readiness does not validate the selected server's IP/port | Medium | Fixed |
| BUG-14 | Touchpad input may conflict with Compose touch handling | Medium (feature) | Fixed (pointer capture, no touch dispatch) |
| BUG-15 | Discovery JSON is decoded with the platform default charset | Low | Fixed |
| BUG-16 | Persisted slot mapping is not validated when loaded | Low | Deferred |
| BUG-17 | Gson dependency is declared but unused | Low | Deferred |
| BUG-18 | Only template tests exist; no tests cover serialization or input logic | Low | Partially fixed |
| BUG-19 | Touchpad heartbeat keeps re-asserting a released click | High (feature) | Fixed |

---

## BUG-01 — Discovery listener cleanup can close a newly started socket

**Location:** `app/src/main/java/com/arounre/controlay/data/network/DiscoveryClient.kt`

**Problem:** `runListenerLoop()` used the shared `socket` field both for receiving and in its `finally` block:

```kotlin
finally {
    socket?.close()
    socket = null
}
```

If discovery was stopped and restarted quickly, the old listener's `finally` could execute after the new listener assigned a new socket. The old cleanup then closed and nulled the new socket, silently disabling discovery.

**Suggested solution:** Give each listener loop its own local socket, use a generation token to reject stale loops, and only clear the shared socket reference if it still points at the loop's own socket. Perform start/stop transitions under a lock.

**Priority:** High — discovery can silently stop working after a fast relay stop/start.

**Implementation:** Fixed. The listener now owns a local `DatagramSocket`, checks a discovery generation before publishing/receiving, assigns the shared reference under a lock only if the generation is still current, and clears it only when it is the same instance. Start/stop and generation changes are synchronized. The pruner loop also checks the generation.

---

## BUG-02 — `UdpRelayClient` shared state is unsynchronized and can NPE during stop/start

**Location:** `app/src/main/java/com/arounre/controlay/data/network/UdpRelayClient.kt`

**Problem:** `udpSocket`, `targetAddress`, `targetPort`, and `listenerJob` are written on the caller thread and read from IO coroutines without visibility guarantees. `sendState()` / `sendBattery()` also checked `targetAddress != null` and then read the nullable field again while constructing a `DatagramPacket`. A concurrent `stop()` could null it between those operations and cause an NPE. Per-slot channel creation used a non-atomic `ConcurrentHashMap.getOrPut` plus job launch, so `removeSlot()` or `stop()` could race with channel creation.

**Suggested solution:** Mark cross-thread fields `@Volatile`, synchronize lifecycle and channel-creation operations, capture the target address/port in locals before building packets, capture the socket in the receive loop, and close channels during `stopInternal()`.

**Priority:** High — a stop/start or socket failure during input can throw, drop packets, or leak a channel/job.

**Implementation:** Fixed. Added `@Volatile` to connection fields, `@Synchronized` to `start`/`stop`/`stopInternal`/`sendState`/`sendBattery`/`removeSlot`, local address/port capture, a local socket in the receiver loop, synchronized channel/job creation, and channel closure in `stopInternal()`.

---

## BUG-03 — State is only sent on change; a lost UDP packet leaves stale state

**Location:** `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt` (`launchSlotPipeline`)

**Problem:** The per-slot state flow uses `distinctUntilChanged()` and sends only when the controller state changes. There is no heartbeat or retransmission. If one UDP packet is lost, or the PC receiver restarts, the receiver can keep the previous button/stick state until the user moves a control again.

**Suggested solution:** Add a low-frequency state heartbeat (for example every 500–1000 ms while relaying), or add an acknowledgement/handshake to the receiver protocol. Consider sending the current state immediately on relay start (already partially covered by the `isRelaying` combine) and periodically afterwards.

**Priority:** Medium — behavior depends on UDP reliability and receiver lifecycle.

**Implementation:** Deferred for general input. This changes network traffic and may need a matching receiver-side decision. The touchpad hold path does send a 1 Hz heartbeat while the click is held (see BUG-04), but ordinary button/stick state still relies on change-driven sends and the receiver timeout.

---

## BUG-04 — DS4 touchpad pointer events never reach the relay pipeline

**Location:** `MainActivity.kt`, `ControllerHardwareManager.kt`, `ControllerInputProcessor.kt`, `RelayPayload.kt`, `PacketConfig.kt`

**Problem:** The current input path only handles:

- `dispatchGenericMotionEvent` (not `dispatchTouchEvent`)
- devices whose sources include `SOURCE_GAMEPAD` or `SOURCE_JOYSTICK`
- motion events with `ACTION_MOVE`
- sources accepted by `ControllerInputProcessor.isControllerSource()`

DS4 touchpad pointer input normally arrives as touch/pointer events and may be exposed as a separate input device/pointer source. It is therefore filtered out before it can be processed. Additionally, `ControllerState` and the 14-byte state packet have no touchpad fields, so even if coordinates reached the processor there is no wire format for them.

**Suggested solution:** Implement a dedicated touchpad input path:

1. Discover the DS4 touchpad device/source (separate input device or pointer source, depending on Android version/vendor).
2. Intercept touch/pointer events before Compose consumes them, without breaking normal UI gestures.
3. Normalize touchpad X/Y and click state into a `ControllerState` extension.
4. Extend the packet protocol with a new packet type or a versioned state packet containing touchpad coordinates/click bits.
5. Update the PC receiver in lockstep.

**Priority:** High for the fork's feature goal.

**Implementation:** Fixed for the MVP1 scope (click/hold only). Pointer events are captured with `View.requestPointerCapture` from a dedicated focusable view, filtered to `SOURCE_TOUCHPAD`, mapped to `BUTTON_PRIMARY`, and appended to the state packet as a 15th byte (flag `0x01`). See `docs/touchpad-mapping-plan.md` §6.9 and §13. Absolute coordinates, swipes, and secondary buttons remain out of scope.

---

## BUG-05 — Analog triggers on `AXIS_BRAKE`/`AXIS_GAS` can be overridden by digital L2/R2 fallback

**Location:** `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt`

**Problem:** `hasAnalogL2` / `hasAnalogR2` were only set from `AXIS_LTRIGGER` / `AXIS_RTRIGGER`. Controllers that expose analog triggers on `AXIS_BRAKE` / `AXIS_GAS` (and also send `KEYCODE_BUTTON_L2/R2`) kept the analog flags false. The digital fallback then wrote `1.0f` into `axisLTrigger` / `axisRTrigger`. During merge, `finalL2` prefers `axisLTrigger` when non-zero over `axisBrake`, so the analog pedal/trigger was replaced by a digital 0/1 value. There was also a stale-value case: if the digital fallback wrote `1.0f` before the analog axis was detected, the value could remain stuck after analog detection because the fallback was then disabled.

**Suggested solution:** Treat `AXIS_BRAKE` as an analog L2 source and `AXIS_GAS` as an analog R2 source when they engage. Clear any digital fallback value when the corresponding analog axis first engages, and mark the state as changed.

**Priority:** High — breaks analog trigger behavior for a class of controllers.

**Implementation:** Fixed. Trigger detection now includes `AXIS_BRAKE`/`AXIS_GAS`, and the digital fallback value is cleared when the analog brake/gas axis engages. The `hasAnalog*` flags remain sticky, matching the existing design.

---

## BUG-06 — Analog deadzone is applied to trigger axes

**Location:** `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt` (`updateAxisField`)

**Problem:** `ANALOG_DEADZONE = 0.05f` was applied to every axis, including triggers. That clips small trigger values that are meaningful.

**Suggested solution:** Apply the deadzone only to stick axes (`AXIS_X`, `AXIS_Y`, `AXIS_Z`, `AXIS_RZ`) and leave trigger/brake/gas values untouched.

**Priority:** Medium — small but incorrect trigger response.

**Implementation:** Fixed. `updateAxisField` now applies the deadzone only to stick axes.

---

## BUG-07 — Ghost-D-pad heuristic can suppress real D-pad presses

**Location:** `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt` (`isGhostDpadEvent`)

**Problem:** A `DPAD_*` key event is dropped when the current raw stick value exceeds `0.4f` in that direction. Holding the stick and pressing the physical D-pad in the same direction causes the real D-pad press to be ignored. The raw stick values are only updated by motion events, so the heuristic can also use stale values.

**Suggested solution:** Only apply the ghost filter to devices known to emit synthetic D-pad events from the stick, or correlate the key event with a recent motion event / device-specific quirk. A safer short-term option is to require the stick value to be recent and above a higher threshold, or expose a per-device toggle.

**Priority:** Medium — depends on controller firmware and user input pattern.

**Implementation:** Deferred. This needs device-specific testing; changing the heuristic without hardware coverage risks regressing the controllers it was added for.

---

## BUG-08 — Half-controller detection/right-stick remap is name- and axis-heuristic based

**Location:** `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt` (`registerNewDevice`)

**Problem:** `DeviceHalf` is inferred from English substrings (`left`, `right`, `(l)`, `(r)`) in the Bluetooth device name. Localized or generic names fall back to `FULL`. The right-stick remap is based only on whether `AXIS_Z` has a motion range, which is an indirect proxy and can misclassify controllers.

**Suggested solution:** Prefer vendor/product IDs or `InputDevice.getVendorId()` / `getProductId()` mappings where possible, and verify axis ranges for both `Z` and `RZ`. Keep the name heuristic as a fallback.

**Priority:** Medium — Joy-Con pairing/right-stick behavior can be wrong on some devices.

**Implementation:** Deferred. Needs a device database or additional hardware testing.

---

## BUG-09 — `AXIS_RX`/`AXIS_RY` are ignored and some controller keys are swallowed unmapped

**Location:** `app/src/main/java/com/arounre/controlay/input/ControllerInputProcessor.kt`

**Problem:** `AXIS_RX` and `AXIS_RY` are not read. Some controllers expose the right stick on those axes instead of `Z`/`RZ`. `processKeyEvent()` also returns `true` for every event from a recognized controller even when the key code maps to no bit in `getButtonMaskBit()`, so extra/unknown buttons are silently swallowed.

**Suggested solution:** Add `AXIS_RX`/`AXIS_RY` to the axis set with explicit mapping, or detect the controller's axis layout. Decide whether unknown controller keys should be ignored (returned as handled) or passed through to the UI.

**Priority:** Medium — compatibility risk for less common controllers.

**Implementation:** Deferred. Adding axes without hardware validation could duplicate right-stick values on devices that report both `Z/RZ` and `RX/RY`.

---

## BUG-10 — Vibration is always a 5-second one-shot with merged motor strengths

**Location:** `app/src/main/java/com/arounre/controlay/ui/manager/ControllerHardwareManager.kt`

**Problem:** `vibrate()` uses `max(largeMotor, smallMotor)` for amplitude and always creates a 5-second one-shot. The rumble protocol only carries intensities, so a single command keeps vibrating for 5 seconds unless a later `(0, 0)` command cancels it. The API 31+ path also uses `device.vibratorManager` without a null/has-vibrator guard.

**Suggested solution:** Define a rumble duration/stop protocol with the receiver, or use a short one-shot refreshed by repeated commands. Preserve large/small motor separation where the device supports it, and guard missing vibrators.

**Priority:** Medium — functional but potentially unpleasant behavior.

**Implementation:** Deferred. Requires a receiver protocol decision and device testing.

---

## BUG-11 — Unknown/negative controller battery capacity can produce invalid percentages

**Location:** `app/src/main/java/com/arounre/controlay/ui/manager/ControllerHardwareManager.kt`

**Problem:** `batteryState.capacity` was multiplied by 100 without validation. If a device reports an unknown/negative capacity, the UI can receive a negative percentage.

**Suggested solution:** Treat negative capacity as unknown (`null`) and clamp valid values to `0f..1f` before converting.

**Priority:** Low — display-only edge case.

**Implementation:** Fixed. Negative capacity returns `null`; valid capacity is clamped to `0f..1f`.

---

## BUG-12 — Redundant battery polling and redundant discovery restart during `onCleared`

**Location:** `ControllerViewModel.kt`

**Problem:** Battery is polled every 2 seconds by both `playerSlotInfo` (UI) and each slot's battery pipeline. `onCleared()` also calls `stopRelay()`, which starts discovery just before `stopDiscovery()` is called.

**Suggested solution:** Share one battery sampling flow or accept the duplicate polling as intentional. In `onCleared()`, stop the relay and discovery directly instead of restarting discovery.

**Priority:** Low — inefficiency and confusing shutdown behavior.

**Implementation:** Partially fixed. `onCleared()` now stops the relay client and discovery directly. Duplicate battery polling is deferred as a small refactor.

---

## BUG-13 — Scan-mode readiness does not validate the selected server's IP/port

**Location:** `ControllerViewModel.kt` (`ConnectionUiState.isReadyToConnect`), `DiscoveryClient.kt`

**Problem:** In scan mode, `isReadyToConnect` only checked `selectedServer != null`; it did not validate the selected server's IP/port. Discovery accepted any `port > 0`, including values above 65535, and a stale selected server was not cleared when pruned. This could leave the Start button enabled while `startRelay()` silently returned due to the port check.

**Suggested solution:** Always require valid IP and port, plus a selected server in scan mode. Validate discovered ports to `1..65535`. Optionally clear a selected server when it disappears from discovery while not relaying.

**Priority:** Medium — misleading UI and a silent Start failure.

**Implementation:** Fixed. `isReadyToConnect` now requires valid IP/port in both modes and a selected server in scan mode; `startRelay()` checks `isReadyToConnect`; discovery validates ports to `1..65535`.

---

## BUG-14 — Touchpad input may conflict with Compose touch handling

**Location:** `ControllerRelayScreen.kt`, `MainActivity.kt`

**Problem:** The Compose screen contains scrollable content and a dim-mode `pointerInput { detectTapGestures(onDoubleTap = ...) }`. If touchpad pointer events are routed through normal touch dispatch, they can be consumed by Compose gestures or interfere with the dim-mode exit gesture.

**Suggested solution:** Intercept touchpad events at the activity dispatch layer or use a dedicated, non-consuming pointer path. Keep the dim-mode double-tap gesture separate from touchpad relay input, and test with the screen both awake and dimmed.

**Priority:** Medium for the feature; no current defect until touchpad support is added.

**Implementation:** Fixed for MVP1. Touchpad events do not pass through `dispatchTouchEvent` or Compose gestures: they are read from captured pointer events on a 1 dp view, so Compose scroll and the dim-mode double-tap gesture keep working. `ACTION_DOWN`/`ACTION_UP` (finger contact) are ignored; only `BUTTON_PRIMARY` press/release is tracked. Hardware validation of the dim-mode gesture with capture active is still pending.

---

## BUG-15 — Discovery JSON is decoded with the platform default charset

**Location:** `DiscoveryClient.kt`

**Problem:** `String(packet.data, 0, packet.length)` uses the platform default charset. Receiver names containing non-ASCII characters may be decoded incorrectly.

**Suggested solution:** Decode with `Charsets.UTF_8`.

**Priority:** Low — cosmetic/name-display issue.

**Implementation:** Fixed.

---

## BUG-16 — Persisted slot mapping is not validated when loaded

**Location:** `UserPreferences.kt` (`getSlotMapping`)

**Problem:** Values are read from preferences without checking that they are in `0..3` or that the mapping is a valid permutation. Corrupt or old preferences could produce duplicate/out-of-range network slots.

**Suggested solution:** Validate each value and fall back to the local slot for invalid entries; optionally normalize duplicates on load.

**Priority:** Low — only affects corrupted/legacy preferences.

**Implementation:** Deferred. `updateSlotMapping` already rejects out-of-range new values, so this is mainly a migration/robustness cleanup.

---

## BUG-17 — Gson dependency is declared but unused

**Location:** `app/build.gradle.kts`, `gradle/libs.versions.toml`

**Problem:** The Gson dependency is present but no source file references Gson.

**Suggested solution:** Remove the dependency unless it is planned for the touchpad protocol work.

**Priority:** Low — build size/maintenance only.

**Implementation:** Deferred to avoid unrelated build changes in this pass.

---

## BUG-18 — Only template tests exist; no tests cover serialization or input logic

**Location:** `app/src/test`, `app/src/androidTest`

**Problem:** The project only has the generated example tests. The packet serializer, slot merging, trigger logic, and discovery lifecycle are untested.

**Suggested solution:** Add JVM unit tests for `RelaySerializer`, `ControllerInputProcessor` (using fake `MotionEvent`/`KeyEvent` where possible or refactoring pure logic), and a UDP loopback test for the relay/discovery lifecycle.

**Priority:** Low now, higher as touchpad work lands.

**Implementation:** Partially fixed. `RelaySerializerTest` now covers the 15-byte layout, unchanged base bytes, and the touchpad flag. Slot merging, trigger logic, discovery, and the relay lifecycle remain untested.

---

## BUG-19 — Touchpad heartbeat keeps re-asserting a released click

**Location:** `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt` (`launchSlotPipeline`, heartbeat block)

**Problem:** The 1 Hz heartbeat was started from `touchpadClick.filter { it.slotId == localSlotId && it.held }` with an unbounded `while (true)` loop inside `collectLatest`. The filter drops the `held = false` emission, so `collectLatest` never sees the release and the loop keeps running for the rest of the relay session. After the release packet, the heartbeat sent `touchpadClick = true` again roughly once per second, producing a phantom touchpad press on the PC that toggled with normal gameplay (each real state change sent `false`, the next heartbeat re-sent `true`). The heartbeat also copied the current controller state, so phantom presses carried whatever buttons/sticks were active.

**Suggested solution:** Drive the heartbeat from the hold state including the release emission, so `collectLatest` cancels the loop on release instead of relying on an external break.

**Priority:** High (feature). The relaunched MVP1 touchpad path would otherwise leave the virtual touchpad pressed.

**Implementation:** Fixed. `slotTouchpadClick` now maps every `touchpadClick` value to `slotId == localSlotId && held` and the heartbeat loop is `while (held)`, so the `false` emission cancels the running loop (`collectLatest`) and a new `while (false)` block exits immediately. The 40 ms minimum pulse, the 1 s interval, the `CONFLATED` per-slot channel, the release frames from the normal state stream, and the receiver are unchanged. Because click updates and the heartbeat run on the same main-dispatcher pipeline, a canceled tick cannot enqueue a `true` frame after the release frame. See `docs/touchpad-heartbeat-handoff.md` §10.
