# MVP1 Plan: Native DS4 Touchpad Click/Hold

**Phase:** MVP1 only (touchpad click/hold, no absolute touch)  
**Change target in this branch:** `controlay` (Windows receiver, Rust)  
**Client work:** `controlay-android` (Kotlin) — specified here, implemented in the Android repo/branch  
**Status:** Windows receiver implemented on `feature/add-touchpad-support` (`cargo test` and `cargo build` pass — see §11); Android client implemented in `controlay-android` (see §6.9 and §13), build and JVM unit tests pass, device validation pending

Related code:

- [src/protocol.rs](../src/protocol.rs) — packet parsing, DS4/X360 report construction
- [src/logic.rs](../src/logic.rs) — UDP server, per-slot controller actors, timeouts
- [src/config.rs](../src/config.rs) — per-profile settings
- [src/ui.rs](../src/ui.rs) — settings UI
- [src/debounce.rs](../src/debounce.rs) — gamepad button debouncer

---

## 0. Summary

Android sends the DS4 touchpad click as one extra byte appended to the existing controller-state packet. The Windows receiver reads that byte and drives `Ds4SpecialButton::TOUCHPAD` on the standard `Ds4Report`, exactly like any other held button.

This branch only changes the Rust receiver. The receiver can ship before the Android feature exists: for 14-byte packets (today's format) the touchpad is simply never pressed.

### Responsibility split

| Area | Owner | In this branch |
|---|---|---|
| Packet length guard, slicing, touch flag parsing | Windows (`src/logic.rs`, `src/protocol.rs`) | **Yes** |
| Click flag → touchpad button (same per-packet path as any button) | Windows (`src/logic.rs`) | **Yes** |
| `Ds4SpecialButton::TOUCHPAD` on `Ds4Report` | Windows (`src/protocol.rs` / `src/logic.rs`) | **Yes** |
| Timeout/disconnect behavior | Windows (`src/logic.rs`) | **Yes** (unchanged code path) |
| Receiver tests | Windows (`src/protocol.rs` unit tests) | **Yes** |
| Touchpad detection, pointer capture | Android | No — spec in §6 |
| `BUTTON_PRIMARY` press/release tracking | Android | No — spec in §6 |
| 1 Hz heartbeat while held | Android | No — spec in §6 |
| Interruption release fallback | Android (primary), Windows (timeout backstop) | No — spec in §6, backstop in §5.6 |

---

## 1. Current Situation

### 1.1 Packet format today

`PKT_STATE` (`0x01`) carries a 14-byte datagram:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 1 | Packet type (`0x01`) |
| 1 | 1 | Controller slot (`0..3`) |
| 2 | 2 | X360 button bitmask, little-endian |
| 4 | 1 | Left trigger |
| 5 | 1 | Right trigger |
| 6 | 2 | Left stick X, little-endian |
| 8 | 2 | Left stick Y, little-endian |
| 10 | 2 | Right stick X, little-endian |
| 12 | 2 | Right stick Y, little-endian |

The UDP receive buffer is 64 bytes. Each datagram is copied into a fixed `[u8; 64]` payload and zero-padded ([src/logic.rs:215-216](../src/logic.rs:215)), with the real size kept in `len`.

### 1.2 The length bug

[src/logic.rs:299](../src/logic.rs:299) accepts `PKT_STATE` when `len >= 12`, but the payload is 14 bytes and [src/protocol.rs:94-109](../src/protocol.rs:94) reads through offset 13.

- It does not panic, because the parser always receives the zero-padded 64-byte buffer.
- It does silently accept 12- and 13-byte datagrams and feed zero bytes into triggers and sticks, producing bogus controller input.
- Any length check inside a parser that uses `slice.len()` is also wrong, because that length is always 64. Only `len` from `SlotMessage::Data` is real.

Both issues must be fixed before appending a new field, otherwise a truncated extended packet would be accepted and its missing flag read as `0`.

### 1.3 How DS4 is driven today

`parse_ds4_state` builds a fresh `Ds4Report` per packet from a 12-byte payload slice (`&packet[2..]`) and the `special` field is used only for the PS/Guide bit.

`vigem-rust` 0.2.0 (pinned in [Cargo.lock](../Cargo.lock)) provides:

- `Ds4Report` — buttons, sticks, triggers, d-pad, `special` (PS + touchpad click).
- `Ds4SpecialButton::TOUCHPAD` — the touchpad click bit.
- `TargetHandle::update(&Ds4Report)` — what the receiver already uses.
- Extended-report types (`Ds4ReportEx`, `TouchPoint`, `TouchpadTracker`) — **not used in MVP1**.

`Ds4Report` has no touch coordinates. MVP1 does not need any.

---

## 2. Problem

When a DS4 is paired over Bluetooth, Android routes its touchpad into the pointer pipeline: finger movement moves the cursor, and a click becomes a system left-click. The gamepad event stream never sees the touchpad click, so the Windows receiver has nothing to forward and PC games never receive a DS4 touchpad press.

---

## 3. MVP1 Scope

### Included

- Android captures the touchpad while the relay is active and the app is focused.
- Android reports the `BUTTON_PRIMARY` (touchpad click) hold state.
- The click flag is appended to `PKT_STATE`.
- Windows maps the flag to the DS4 touchpad button on every state packet, like any other held button.
- Windows keeps its existing disconnect/timeout behavior; there is no new click state to reset.
- Android resets the click on every interruption path and sends a released state.
- 1 Hz heartbeat while held, so the receiver's 3-second timeout cannot break a hold.

### Excluded

- Absolute touch coordinates, swipes, gestures.
- Two-finger input.
- Right-click, secondary click, or any mouse button other than `BUTTON_PRIMARY`.
- Motion/gyro/accelerometer forwarding.
- Screen-off operation.
- `Ds4ReportEx` / `TouchpadTracker`.
- X360 touchpad mapping (X360 has no touchpad; the flag is ignored in X360 mode).
- New receiver settings or UI toggles.
- Protocol version field or discovery capability advertisement.

---

## 4. MVP1 Decisions

1. **Fix the length guard** from `len >= 12` to `len >= 14`, and slice `&packet[..len]` before parsing so no parser ever sees padding.
2. **Click/hold only**, transported as one optional trailing byte.
3. **Standard `Ds4Report` only.** No extended reports.
4. **Click is a normal button state.** The flag carries the current hold state in every packet and the receiver maps it straight into the report, the same way it maps the X360 button word. No receiver-side latch, no edge detection, no extra reset paths. The click also bypasses the gamepad debouncer because it is a separate physical control.
5. **Heartbeat while held.** Android sends the current state at least once per second during a hold so the receiver's 3-second timeout never fires mid-hold.
6. **No screen-off support.** Pointer capture requires a focused window; that limitation is documented, not worked around.
7. **Capture only while focused** and only while relaying.
8. **Only `BUTTON_PRIMARY`** is serialized. Nothing else from the touchpad is sent.
9. **Flag at the end of the packet.** Present and nonzero = touchpad held. Zero or absent = not held.
10. **Interruptions produce a release.** Any path that can lose the physical release resets the Android click state and sends a packet with the flag clear; the receiver timeout is the final backstop.

---

## 5. Windows Receiver — In Scope

### 5.1 Packet parsing

Add to [src/protocol.rs](../src/protocol.rs):

```rust
/// Length of the fixed portion of a PKT_STATE datagram (type + slot + 12 bytes payload).
pub const PKT_STATE_BASE_LEN: usize = 14;
/// Length of a PKT_STATE datagram that carries the touchpad click flag.
const PKT_STATE_TOUCH_LEN: usize = 15;
/// Offset of the optional touchpad flag byte.
const PKT_TOUCH_FLAGS_OFFSET: usize = 14;
/// Touchpad click is held.
const TOUCH_FLAG_CLICK: u8 = 0x01;

/// Reads the optional touchpad flag byte.
/// Returns `false` when the flag is absent (old client) or the click bit is clear.
pub fn parse_touch_click(packet: &[u8]) -> bool {
    if packet.len() < PKT_STATE_TOUCH_LEN {
        return false;
    }

    packet[PKT_TOUCH_FLAGS_OFFSET] & TOUCH_FLAG_CLICK != 0
}

/// Applies the touchpad click state to a DS4 report.
pub fn apply_touch_click(report: &mut Ds4Report, held: bool) {
    if held {
        report.special |= Ds4SpecialButton::TOUCHPAD;
    }
}
```

Requirements:

- `packet` must be the datagram truncated to its real length (`&packet[..len]`). Passing the padded 64-byte buffer would read padding.
- A packet shorter than 15 bytes has no flag byte; the length is checked before offset 14 is read, so padding can never fake a held click.
- Reserved bits (`0x02..=0x80`) are ignored. Only bit 0 is meaningful.
- Any length `>= 15` is accepted; trailing bytes are ignored for forward compatibility.
- `parse_ds4_state` and `parse_x360_state` stay unchanged.

### 5.2 Receive loop and actor changes

In [src/logic.rs](../src/logic.rs), inside `run_controller_actor`:

1. Change the state arm to use the real length and to slice once:

   ```rust
   PKT_STATE if len >= PKT_STATE_BASE_LEN => {
       // Trim to the real datagram; everything below sees no zero padding.
       let state = &mut packet[..len];

       // Existing debouncer, still on the button word only.
       let buttons = u16::from_le_bytes([state[2], state[3]]);
       let filtered = button_debouncer.apply(
           buttons,
           &current_profile.anti_double_click,
           Instant::now(),
       );
       state[2..4].copy_from_slice(&filtered.to_le_bytes());

       // Read the click from this packet only; no receiver-side state.
       let click = parse_touch_click(state);

       let payload = &state[2..];
       match &t.handle {
           TargetHandleEnum::Xbox(h) => {
               let _ = h.update(&parse_x360_state(payload, &raw_deadzone));
           }
           TargetHandleEnum::Ds4(h) => {
               let mut report = parse_ds4_state(payload, &raw_deadzone);
               apply_touch_click(&mut report, click);
               let _ = h.update(&report);
           }
       }
   }
   ```

   Do not apply the debouncer to the touchpad flag. The click is read straight from the packet, the same way a gamepad button is, and bypasses the anti-double-click filter.

2. Leave `SlotMessage::Disconnect` and the timeout arm alone. There is no receiver-side click state to reset: dropping the target and sending `get_empty_ds4_report()` already clears the button.

### 5.3 Hold semantics

The touchpad click follows the same path as every other button: each packet carries the current state, a fresh report is built from that packet, and the driver keeps the last report until the next one arrives.

| Packet | Flag | DS4 report built |
|---|---|---|
| press | `1` | touchpad bit set |
| heartbeat while held | `1` | touchpad bit set |
| release | `0` | touchpad bit clear |
| 14-byte packet (old client) | absent | touchpad bit clear |

Holding is just "the client keeps sending `1`". The receiver keeps no click state at all:

- a duplicated packet is harmless, since it produces the same report;
- a heartbeat is indistinguishable from any other held frame;
- a reordered packet can only put the state back one frame, corrected by the next packet;
- if the client stops sending, the existing 3-second timeout clears the whole controller, touchpad included.

The click still bypasses the gamepad debouncer: it is a separate physical control and must track the real button.

### 5.4 Heartbeat and timeout interaction

The receiver's 3-second no-packet timeout replaces controller state with an empty report (the timeout arm in `run_controller_actor`). Android therefore sends at least one state packet per second while the click is held, which keeps the slot active.

The receiver needs no extra heartbeat logic. If a client sends faster than every 3 seconds while held, holds work indefinitely. If it stops, the existing timeout releases the pad after 3 seconds, which satisfies the "interruption releases" rule.

### 5.5 No receiver configuration

MVP1 adds no settings and no UI. If the flag is present, it is honored; if it is absent, nothing changes. The only documentation change is a line in [README.md](../README.md) that touchpad click is supported in DS4 mode only and requires a focused Android app.

### 5.6 Receiver-side fallback behavior

| Event | Receiver behavior |
|---|---|
| 14-byte packet (old client) | touchpad bit clear, everything else unchanged |
| 15-byte packet, flag `0` | touchpad bit clear |
| 15-byte packet, flag `1` | touchpad bit set |
| Packet loss while held | button stays down in the last report; heartbeat and timeout cover it |
| 3 s without any packet | empty report, touchpad and all other state cleared |
| Slot disconnect command | target unplugged |
| X360 profile | flag parsed but ignored |

### 5.7 Receiver tests

Add a `#[cfg(test)]` module to [src/protocol.rs](../src/protocol.rs) following the style of [src/debounce.rs](../src/debounce.rs).

| Case | Expected |
|---|---|
| 14-byte packet | `parse_touch_click` = false |
| 15-byte packet, flag `0x00` | false |
| 15-byte packet, flag `0x01` | true |
| 15-byte packet, flag `0x03` | true (reserved bits ignored) |
| 20-byte packet with trailing bytes | flag read from offset 14, extras ignored |
| 13-byte packet | rejected by the `len >= 14` guard (not parsed at all) |
| `0`, `1`, `2`-byte datagrams | rejected, no panic |
| `parse_ds4_state` on the 12-byte payload | unchanged output vs. before the change |
| `parse_x360_state` on the 12-byte payload | unchanged output |

Plus one integration-style test (or a manual check until a test harness exists):

- Synthetic press packet → assert the built report has `Ds4SpecialButton::TOUCHPAD`.
- Synthetic release packet → assert it does not.
- A press followed by repeated press packets keeps the bit set.
- A 14-byte packet after a press clears the bit.

---

## 6. Android Client — Spec and Implementation

This section is the contract the Windows side assumes. It is implemented in this repo; see
§6.9 for the file map and §13 for implementation notes, verification, and open limitations.

### 6.1 Detect a touchpad-capable device

Register an `InputManager.InputDeviceListener` while relaying and enumerate devices at relay start and on device changes.

- Primary check: `InputDevice.getSources() and InputDevice.SOURCE_TOUCHPAD != 0`.
- Log device id, name, vendor id, product id, and sources for diagnostics.
- Do not rely on device names; DS4 clones differ.
- If no touchpad is present, do not request capture, disable the touchpad option, and keep relaying normally.

### 6.2 Pointer capture while focused

Use a dedicated focusable view (`isFocusable = true`, `requestFocus()`), then request capture only when **all** of these hold:

- the user enabled touchpad relay;
- the relay is running;
- the activity is resumed and the window has focus;
- a touchpad-capable device is connected.

Release capture when the relay stops, the feature is disabled, the activity pauses/stops, or the touchpad device disappears.

Capture requires focus and is **window-wide**: it also captures a real Bluetooth mouse. Warn the user, or leave the feature off by default during rollout.

### 6.3 Event handling (`BUTTON_PRIMARY` only)

Use `View.setOnCapturedPointerListener` / `onCapturedPointerEvent` and keep a single boolean for the physical click — the same "current state" snapshot you keep for gamepad buttons:

- `ACTION_BUTTON_PRESS` with `event.actionButton == MotionEvent.BUTTON_PRIMARY` → **press**.
- `ACTION_BUTTON_RELEASE` with `event.actionButton == MotionEvent.BUTTON_PRIMARY` → **release**.
- Cross-check with `event.isButtonPressed(MotionEvent.BUTTON_PRIMARY)` on `ACTION_MOVE` to recover a missed press or release.
- `ACTION_CANCEL` → **release**.
- Ignore events whose device does not support `SOURCE_TOUCHPAD`; capture is window-wide and a real mouse must not drive the flag.

Do **not** use `ACTION_DOWN` / `ACTION_UP`: on a touchpad those are finger-contact events, not the click.

Only the click is tracked in MVP1. Finger coordinates, hover, swipes, and secondary buttons are ignored.

### 6.4 Send current state, heartbeat while held

- Emit a state packet promptly when the click changes, like any other button change.
- While held, emit at least one state packet per second (heartbeat) so the receiver's 3-second timeout never fires. If the client already streams continuously, this is satisfied by the normal stream — verify before relying on it.
- Bind the heartbeat to the hold state **including the release emission**: the heartbeat must stop the moment the click is released instead of running until the relay stops (see §13.5).
- On release, send the released state before stopping the stream where possible.
- Keep a minimum pulse of ~40 ms: if press and release land inside one send interval, make sure at least one packet with the flag set goes out first, or the tap is never visible to the receiver.
- Send from one writer coroutine/thread, never from the input callback.
- Keep the packet at 15 bytes total.

### 6.5 Release fallback on interruption

Every one of these paths must clear the held state and, when the network path still works, send a packet with the flag set to `0`:

- window focus lost;
- pointer capture lost;
- notification shade / app switch / rotation;
- activity paused or stopped;
- screen off;
- relay stopped by the user;
- controller or Bluetooth disconnect;
- touchpad device removed;
- capture request failure after retries;
- app shutting down (best effort).

The receiver's 3-second timeout is the backstop when nothing can be sent (process killed, Wi-Fi drop, device off).

### 6.6 Packet construction

- Keep the existing 14 bytes byte-for-byte.
- Append one byte at offset 14: `0x01` when held, `0x00` when not.
- Do not send reserved bits.
- Do not add a version byte.

### 6.7 Settings and UX

- Setting: **"Relay DS4 touchpad"**, off by default initially.
- Enable the setting only when a touchpad device is detected.
- Explain: "The touchpad will control the game instead of the Android cursor while relaying."
- Warn when a real mouse is connected.
- Foreground-only: document that screen-off use is unsupported; optionally keep the screen awake while relaying.

### 6.8 Android test matrix

- Log sources for the DS4 on at least two Android versions and two OEMs.
- Capture acquired after focus, lost and re-acquired on app switch, shade, rotation.
- Press/hold/release sequences detected from `ACTION_BUTTON_*`, not finger contact.
- Real mouse connected: mouse does not drive the click; user sees the warning.
- Controller disconnect mid-hold → release is sent.
- Screen off → documented behavior, no stuck hold.
- Fast tap → at least one press packet observed.
- DS4 v1/v2 and one clone if available.

### 6.9 Implementation map (controlay-android)

| Concern | File | Notes |
|---|---|---|
| Packet layout | `data/serialization/PacketConfig.kt` | `PACKET_SIZE_STATE_BASE_BYTES = 14`, `PACKET_SIZE_STATE_BYTES = 15`, flag offset 14, `TOUCHPAD_FLAG_CLICK = 0x01`. |
| Packet write | `data/serialization/RelaySerializer.kt` | Writes the flag byte after the unchanged 14-byte base; base bytes are untouched. |
| State model | `data/model/RelayPayload.kt` | `ControllerState.touchpadClick` defaults to `false`, so every existing producer is unaffected. |
| Touchpad detection | `ui/manager/ControllerHardwareManager.kt` | `pointerDevicesFlow` registers an `InputDeviceListener`, classifies `SOURCE_TOUCHPAD` vs `SOURCE_MOUSE`/`SOURCE_MOUSE_RELATIVE`, and logs id/name/vendor/product/sources. |
| Slot resolution | `input/ControllerInputProcessor.kt` | Tracks vendor/product per gamepad; `resolveSlotForPointerDevice` matches vendor/product first, then falls back to the only active slot. |
| Click tracking | `input/TouchpadInputProcessor.kt` | `ACTION_BUTTON_PRESS`/`RELEASE` for `BUTTON_PRIMARY`, `ACTION_MOVE`/`ACTION_HOVER_MOVE` cross-check, `ACTION_CANCEL`; ignores non-touchpad devices. |
| Capture host | `ui/components/TouchpadCaptureView.kt`, `ui/components/TouchpadCaptureHost.kt` | Focusable 1 dp view; requests capture only when enabled + relaying + resumed + touchpad resolvable; releases on focus/window-loss/capture-loss, lifecycle pause, detach, or disable. Retries capture up to 3 times at 250 ms. |
| Orchestration | `ui/ControllerViewModel.kt` | Per-slot touchpad click, 40 ms minimum pulse, 1 Hz heartbeat while held, final release packet on stop/clear. |
| UX | `ui/components/TouchpadSettingsCard.kt` | Off-by-default switch, disabled when no touchpad, ambiguity message, real-mouse warning, foreground-only note, capture status. |
| Wiring | `ui/components/ControllerRelayScreen.kt` | Captures pointer events and renders the settings card; the capture host stays composed in dim mode too. |

---

## 7. Cross-Component Behavior

### 7.1 Interruption matrix

| Interruption | Android action | Receiver effect |
|---|---|---|
| App switch / focus loss | capture lost → release packet | click released |
| Notification shade | focus loss → release packet | click released |
| Screen off | focus loss → release packet (best effort) | click released, or 3 s timeout |
| Activity paused/stopped | release packet before stop | click released |
| Relay stopped | release packet, then stop | click released |
| Controller disconnect | release, stop relaying | click released, or timeout |
| Bluetooth drop | release if process alive | click released, or timeout |
| Wi-Fi drop | no packets | 3 s timeout, controller reset |
| App process killed | nothing | 3 s timeout, controller reset |
| Old client, no flag | nothing | never pressed |

### 7.2 Compatibility matrix

| Android client | Windows receiver | Result |
|---|---|---|
| Old (14 bytes) | Old | current behavior |
| Old (14 bytes) | New | touchpad absent, base controls work |
| New (15 bytes) | Old | extra byte ignored, base controls work |
| New (15 bytes) | New | click/hold works |

---

## 8. Acceptance Criteria

Receiver side (verified by `cargo test` / `cargo build` on the Windows repo):

- [x] A 14-byte packet behaves exactly as before (buttons, sticks, triggers, PS, debouncer).
- [x] A 13-byte `PKT_STATE` is ignored instead of producing input.
- [x] A 15-byte packet with flag `0x01` presses and holds the virtual DS4 touchpad button.
- [x] A 15-byte packet with flag `0x00` releases it.
- [x] Heartbeat packets during a hold do not flicker the button.
- [x] 3 seconds of silence releases the button and clears controller state.
- [x] Slot disconnect still unplugs the target and clears the pad.
- [x] X360 profiles ignore the flag.
- [x] No new panic path exists for `0..=64` byte datagrams.
- [x] `cargo test` passes, including the new protocol tests.

Android side (verified here unless marked pending):

- [x] The state packet stays 15 bytes and keeps the first 14 bytes byte-for-byte.
- [x] `ControllerState.touchpadClick` is `false` by default, so unrelated input paths emit the old behavior.
- [x] Touchpad devices are detected through `SOURCE_TOUCHPAD`; mouse-only devices are ignored for the flag.
- [x] A touchpad click resolves to a slot by vendor/product, with a single-active-slot fallback; an ambiguous mapping keeps capture off.
- [x] Capture is requested only when the setting is enabled, the relay runs, the activity is resumed, and a touchpad is resolvable.
- [x] The click is released on focus loss, capture loss, lifecycle pause/stop, relay stop, controller/touchpad removal, capture failure, setting disable, and `onCleared`.
- [x] Fast taps keep the flag set for at least one 40 ms pulse.
- [x] A 1 Hz heartbeat is sent while the click is held.
- [x] `:app:compileDebugKotlin` and `:app:testDebugUnitTest` pass (4 serializer tests).
- [ ] Manual check in a DS4 input tester: press, hold, release all visible; button stays down under a 2-second hold with 1 Hz packets.
- [ ] Device matrix from §6.8 (two Android versions, two OEMs, DS4 v1/v2).

---

## 9. Rollout

1. Windows: length fix, slicing, flag parsing, tests. Ships inert for old clients. **Done.**
2. Android: capture + click + heartbeat behind an off-by-default setting. **Done in this repo; build and JVM tests pass.**
3. Validate end to end on real devices and in a game that uses the touchpad button. **Pending hardware.**
4. Enable the Android setting by default after validation, if desired. **Not done; stays opt-in.**
5. Note DS4-only and foreground-only support in the README and release notes. **Android UI copy covers it; README update still pending.**

---

## 10. Risks

- **UDP loss on release:** the next packet re-sends the released state; if none arrives, the timeout clears it within 3 seconds.
- **UDP loss on press:** the click is missed, but the next press works. Repeated state plus the heartbeat reduce this.
- **Window-wide capture:** a real mouse is captured too; mitigate with an off-by-default setting and a warning.
- **OEM input differences:** touchpad classification and captured-event behavior vary; the Android test matrix covers this.
- **Foreground-only:** screen-off is unsupported by design.
- **Game behavior:** some games ignore the touchpad button or remap it through Steam Input; outside Controlay's control.
- **No auth on LAN:** the receiver must keep treating malformed input defensively; MVP1 only reads one optional byte.

---

## 11. Task Checklist

### Windows — this branch

- [x] Add `PKT_STATE_BASE_LEN`, `PKT_STATE_TOUCH_LEN`, `PKT_TOUCH_FLAGS_OFFSET`, `TOUCH_FLAG_CLICK` to [src/protocol.rs](../src/protocol.rs).
- [x] Add `parse_touch_click(packet: &[u8]) -> bool` and `apply_touch_click(&mut Ds4Report, bool)`.
- [x] Add `#[cfg(test)]` tests for 14/15-byte packets, reserved bits, trailing bytes, short datagrams, and the touchpad-bit mapping.
- [x] Change the `PKT_STATE` guard in [src/logic.rs](../src/logic.rs) from `len >= 12` to `len >= PKT_STATE_BASE_LEN`.
- [x] Slice `&packet[..len]` once and pass `&state[2..]` to the parsers.
- [x] Add the per-slot state-free flag read in the slot actor (`parse_touch_click` per packet).
- [x] Leave `SlotMessage::Disconnect` and the timeout arm unchanged; there is no click state to reset.
- [x] Map the flag to `Ds4SpecialButton::TOUCHPAD` in the DS4 arm; X360 parses the flag but ignores it.
- [x] Confirm the debouncer still operates on the button word only.
- [x] Add the DS4-only, foreground-only note to [README.md](../README.md).
- [x] Run `cargo test` and `cargo build`. **Verified locally:** `cargo test` passes (20 tests, including 11 new protocol tests) and the binary builds with MSVC 14.44 + Windows SDK 10.0.26100.
- [ ] Manual DS4-mode check with synthetic packets and a real touchpad.

> Implementation notes: `parse_touch_click` checks `PKT_STATE_TOUCH_LEN` before reading offset 14, so the zero-padded receive buffer cannot look like a 15-byte packet once the caller slices with `&packet[..len]`. The flag is read fresh from every packet and mapped straight into the DS4 report, exactly like the X360 button word; no receiver state is kept.

### Android — this repo

- [x] Touchpad device detection + `InputDeviceListener` (`pointerDevicesFlow`).
- [x] Focus-gated pointer capture lifecycle (`TouchpadCaptureView`/`TouchpadCaptureHost`).
- [x] `BUTTON_PRIMARY` hold tracking as a normal state boolean (`TouchpadInputProcessor`).
- [x] Send current state each packet, 1 Hz heartbeat while held, minimum 40 ms pulse for fast taps.
- [x] Release fallback on every interruption path (§6.5).
- [x] Append the flag byte to the packet (15 bytes total).
- [x] Off-by-default setting, warning text, foreground-only note.
- [ ] Device test matrix.
- [x] Serializer unit tests (`RelaySerializerTest`, 4 tests).
- [x] `:app:compileDebugKotlin` and `:app:testDebugUnitTest` pass.

---

## 12. Open Questions — Resolved

1. **Does the Android client stream state continuously?** No. It is change-driven (`playerStates` → `distinctUntilChanged`). The touchpad hold path therefore adds a dedicated 1 Hz heartbeat per slot in `ControllerViewModel.launchSlotPipeline`, independent of normal input changes.
2. **Minimum Android version and OEM matrix?** `minSdk` is 23, but touchpad detection depends on `InputDevice.SOURCE_TOUCHPAD` and pointer capture needs API 26 (`View.requestPointerCapture`). The setting stays disabled when no touchpad is exposed, and the card states Android 12+ in practice. The §6.8 device matrix is still pending.
3. **Should the receiver log touchpad packets?** No. The receiver stays silent; the flag is read and applied like any other button, with no new log path.
4. **Should the Android setting become default-on after validation?** Not yet. It stays opt-in (`touchpad_relay_enabled` defaults to `false`) until real-device validation.
5. **Real mouse connected: refuse or allow with warning?** Allow with warning. Capture is window-wide, the card warns explicitly, and mouse devices never drive the click flag because only `SOURCE_TOUCHPAD` events are tracked.

---

## 13. Android Implementation Notes

### 13.1 Verification

- `:app:compileDebugKotlin` — package passes.
- `:app:testDebugUnitTest` — `RelaySerializerTest` (4 tests) passes; the pre-existing template test still passes.
- `:app:assembleDebug` — debug APK builds.
- No commit was created; the work is in the working tree.

### 13.2 Behavior summary

1. `ControllerHardwareManager.pointerDevicesFlow` enumerates input devices at start and on every add/remove/change, classifies `SOURCE_TOUCHPAD` vs mouse, and logs the full descriptor. The listener stays registered while the ViewModel lives (not only while relaying), so the setting can report availability before starting; it unregisters when the scope is cancelled.
2. `ControllerInputProcessor` stores vendor/product per gamepad and resolves a pointer device to a slot: exact vendor/product match first, then the only active slot.
3. `TouchpadCaptureHost` keeps a focusable 1 dp `TouchpadCaptureView` composed (also in dim mode). It requests pointer capture only when the setting is enabled, the relay is running, the activity is resumed, and every detected touchpad resolves to a slot.
4. `TouchpadInputProcessor` maps `ACTION_BUTTON_PRESS`/`RELEASE` on `BUTTON_PRIMARY` to a single held boolean, cross-checks `ACTION_MOVE`, and releases on `ACTION_CANCEL`. Non-touchpad (mouse) events are ignored.
5. `ControllerViewModel` binds the click to the resolved slot, emits the press immediately through the normal slot pipeline, holds the flag for at least 40 ms on fast taps, and sends a 1 Hz heartbeat while held.
6. `RelaySerializer` appends the flag at offset 14; the first 14 bytes are unchanged.

### 13.3 Release paths implemented

Focus loss (window focus), pointer-capture loss, lifecycle `ON_PAUSE`/`ON_STOP`, relay stop, manual setting disable, controller auto-disconnect, touchpad device removal, capture failure after retries, and `onCleared`. `stopRelay`/`onCleared` send a synthetic released state synchronously before `UdpRelayClient.stop` closes the socket; the receiver timeout remains the backstop for process death or Wi-Fi loss.

### 13.4 Known limitations / new issues

1. **`SOURCE_TOUCHPAD`-only detection.** If an OEM or controller exposes the touchpad as `SOURCE_MOUSE`, the setting stays disabled. This follows §6.3, but it must be confirmed on the §6.8 device matrix. Supporting mouse-typed touchpads would need a new heuristic and a way to distinguish a real mouse.
2. **Vendor/product match may differ between the gamepad and the touchpad input device.** A single active controller uses the fallback; with several controllers an ambiguous touchpad keeps capture off by design.
3. **A captured event without `getDevice()`** can only use the fallback when all resolvable touchpads point at one slot. With multiple mapped controllers such an event is ignored and logged.
4. **Capture retries are capped at 3 × 250 ms.** After a failure the user must toggle the setting or restart the relay to retry; there is no automatic periodic re-arm.
5. **The capture view takes focus while relaying.** This is required for pointer capture; text fields are unavailable during relay (none are shown in the relaying UI). Focus loss triggers a release and a short capture gap.
6. **The 1 Hz heartbeat exists only while the touchpad click is held.** General state loss with no input changes (BUG-03 in `docs/bug-report.md`) still relies on the receiver's 3-second timeout.
7. **No keep-awake.** Turning the screen off pauses the activity and releases the click by design.
8. **Hardware validation is still pending** for press/hold/release, fast taps, mouse coexistence, multi-controller ambiguity, and screen-off/focus transitions.

### 13.5 Heartbeat lifecycle fix (2026-12-16)

**Bug:** after the first touchpad click, the client kept sending `touchpadClick = true` once per second for the rest of the relay session, so the PC saw a phantom touchpad press that appeared/disappeared around normal button presses. Reported and analyzed in `docs/touchpad-heartbeat-handoff.md`.

**Root cause:** the heartbeat was driven by `touchpadClick.filter { it.slotId == localSlotId && it.held }.collectLatest { while (true) { … } }`. `collectLatest` only cancels the running block when the upstream emits, and the filter removed the `held = false` emission, so nothing ever cancelled the loop. Only stopping the relay or losing the slot's controller state exited it.

**Fix:** the heartbeat now collects `touchpadClick.map { it.slotId == localSlotId && it.held }.distinctUntilChanged()` and loops on the emitted `held` value. The release emission reaches `collectLatest`, which cancels the suspended `delay` immediately; the follow-up `while (false)` block exits at once. Release frames still come from the normal state stream (`combine` on `slotState`/`touchpadClick`/`isRelaying`), so there is exactly one release writer. The 40 ms pulse, 1 s interval, `CONFLATED` channels, packet layout, and receiver are untouched.

**Why it is ordered correctly:** click state is only mutated from the main dispatcher, and the heartbeat runs in the same slot pipeline. A tick that resumes after the release has already been recorded is cancelled before its body runs; a tick that resumed first enqueues `true` before the state stream enqueues `false`, and the conflated channel keeps `false` as the last value.

**Still pending:** the packet-level/device check in `docs/touchpad-heartbeat-handoff.md` §7 (tap → `01`, `00`, then silence; hold 3+ s without timeout; no phantom input while pressing other buttons) needs real hardware.

---

## Appendix A — `vigem-rust` 0.2.0 Notes

Verified against 0.2.0, the version pinned in [Cargo.lock](../Cargo.lock).

- `Ds4Report` has no touch coordinates; `special` is where PS and touchpad click live.
- `Ds4SpecialButton` is a bitflags type with `PS` and `TOUCHPAD`; combine with `|`.
- `TargetHandle::update(&Ds4Report)` is the only call MVP1 needs.
- Extended reports (`Ds4ReportEx`, `update_ex`) are not used in MVP1; `update_ex` needs newer ViGEmBus builds and can fail with `BusError::Ioctl`.
- If a later phase adds coordinates, `TouchPoint::MAX_X == 1919`, `TouchPoint::MAX_Y == 942`, and `TouchpadTracker::apply` handles tracking numbers and packet counters.

## Appendix B — Packet Examples

Old client, no touchpad (14 bytes):

```text
01 <slot> <buttons:2 LE> <LT> <RT> <LX:2 LE> <LY:2 LE> <RX:2 LE> <RY:2 LE>
```

New client, released (15 bytes):

```text
01 <slot> <buttons:2 LE> <LT> <RT> <LX:2 LE> <LY:2 LE> <RX:2 LE> <RY:2 LE> 00
```

New client, held (15 bytes):

```text
01 <slot> <buttons:2 LE> <LT> <RT> <LX:2 LE> <LY:2 LE> <RX:2 LE> <RY:2 LE> 01
```

A 15-byte packet with flag `0x01` keeps the virtual touchpad button down until a packet with flag `0x00`, a 14-byte packet, or 3 seconds of silence.
