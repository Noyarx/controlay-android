# Handoff: DS4 touchpad heartbeat never stops (MVP1 bug)

**Date:** 2026-12-16
**Project:** `controlay-android` (Android client)
**Related branch:** `master` working tree with the MVP1 touchpad pass applied
**Companion receiver:** `controlay` branch `feature/add-touchpad-support` @ `d6deb1f` (already committed and pushed; no changes needed)
**Plan:** `docs/touchpad-mapping-plan.md` (MVP1, §6.4 heartbeat, §6.5 interruptions)

---

## 1. Summary

MVP1 DS4 touchpad click/hold works on the first click, but afterwards the Android client keeps re-sending `touchpadClick = true` once per second for the rest of the relay session. The release packet is sent once, then the heartbeat presses the virtual touchpad again and leaves it pressed.

The game therefore sees a phantom touchpad press (a second, "different" input) that appears/disappears around real button presses. Pressing any other DS4 button sends a `touchpadClick = false` state frame, and the next heartbeat re-asserts `true`, so the phantom input toggles with normal gameplay.

This is an Android-side lifecycle bug. The Windows receiver is correct and must not be changed for this fix.

---

## 2. Reported symptom

- The first touchpad click registers correctly on the PC.
- Pressing any other DS4 button afterwards makes the game register a different input, as if another button is being spammed.

---

## 3. Root cause

`ControllerViewModel.launchSlotPipeline()` starts the 1 Hz heartbeat with a **filtered** flow and an **unbounded** loop:

`app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt:234-252`

```kotlin
launch {
    // The state stream is change-driven, so a held touchpad click needs its own
    // heartbeat to stay under the receiver's 3 second timeout.
    touchpadClick
        .filter { it.slotId == localSlotId && it.held }   // <-- release is dropped here
        .collectLatest {
            while (true) {                                 // <-- never cancelled on release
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
```

`collectLatest` cancels the running block only when the **upstream flow emits a new value**. The `filter` removes the `held = false` emission, so `collectLatest` never sees the release and the `while (true)` block keeps running. The loop only exits if relaying stops or the slot's controller state disappears.

This also violates the plan, which specifies a heartbeat **while held** (`docs/touchpad-mapping-plan.md` §3 Included, §5.3-§5.4, §6.4). After release the click is not held, yet `touchpadClick = true` frames continue to be generated.

### What the receiver sees (single tap, relay running)

| Time | Sender event | 15-byte state flag (byte 14) | PC result |
|------|--------------|------------------------------|-----------|
| t = 0 ms | click press | `0x01` | touchpad pressed |
| t = 40 ms | click release (min pulse) | `0x00` | touchpad released |
| t = ~1000 ms | heartbeat tick | `0x01` | touchpad pressed again |
| t = ~2000 ms | heartbeat tick | `0x01` | stays pressed (no release sent) |
| any button press/release | state stream (`click = false`) | `0x00` | releases phantom press |
| next heartbeat | heartbeat tick | `0x01` | press returns, carrying current buttons/sticks |

So after the first tap the touchpad bit is mostly `true`, the state stream briefly clears it on every real state change, and the heartbeat sets it again 1 s later. The heartbeat also copies the **current** controller state, so phantom `0x01` frames arrive with whatever buttons/sticks are held, which is how "press another button -> a different input repeats" manifests.

Note the state stream itself is correct: line 223-231 sends `state.copy(touchpadClick = click)` where `click` is the real hold state (including `false` on release).

---

## 4. Why the Windows receiver is not at fault (do not change it)

Verified in `controlay` @ `d6deb1f`:

- `vigem-rust` pins the DS4 wire layout (`Ds4Report` size 10, `buttons` u16 at offset 4, `special` at offset 6, triggers at 7/8; `Ds4SpecialButton::TOUCHPAD = 0x02`). The flag lands in the correct byte.
- `parse_ds4_state` builds a fresh report for every packet and `apply_touch_click` only ORs the touchpad bit. There is no latch, no edge detection, no reset path; a `0x00`/absent flag clears the bit on the next frame.
- `ButtonDebouncer` rewrites only the buttons word (`state[2..4]`) and can only suppress rising edges; it cannot fabricate a press.
- 15-byte packets parse correctly; legacy 14-byte packets behave as before; Android's serializer offsets match the receiver (`buttons` 2-3, triggers 4-5, axes 6-13, flag 14).
- `cargo test` passes (20 tests).

Conclusion: the extra input can only come from repeated packets generated on the phone. The only repeated packet source in the client is this heartbeat.

---

## 5. Implement the fix (Android only)

### 5.1 Required behaviour

- Heartbeat sends at 1 Hz **only while the click is held** for that slot.
- Releasing the click must cancel the heartbeat immediately, not after the next tick.
- A release packet (`touchpadClick = false`) must still go out through the normal state stream (already handled by lines 223-231).
- Keep the 40 ms minimum pulse (`TOUCHPAD_MIN_PULSE_MS`), the `CONFLATED` per-slot channel, and the 1 s interval (`STATE_HEARTBEAT_MS`).
- Do not touch `RelaySerializer`, `PacketConfig`, `TouchpadInputProcessor`, `TouchpadCaptureView`, or the receiver.

### 5.2 Preferred patch

Replace the heartbeat block at `ControllerViewModel.kt:234-252` with a flow that emits the release too, so `collectLatest` cancels the loop:

```kotlin
launch {
    // The state stream is change-driven, so a held touchpad click needs its own
    // heartbeat to stay under the receiver's 3 second timeout.
    touchpadClick
        .map { it.slotId == localSlotId && it.held }
        .distinctUntilChanged()
        .collectLatest { held ->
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
```

Why this works: `held = false` now reaches `collectLatest`, which cancels the previous block and starts a `while (false)` block that exits immediately. No extra flag, no shared mutable state.

Keep the original comment. Do not keep the `.filter { ... }` and then add `while (true)`; the filter is the bug.

### 5.3 Acceptable alternative

If you prefer minimal diff, keep the filter but re-check the live state at the start of every iteration:

```kotlin
touchpadClick
    .filter { it.slotId == localSlotId && it.held }
    .collectLatest {
        while (true) {
            delay(STATE_HEARTBEAT_MS)
            if (!isRelaying.value) break
            val held = touchpadClick.value.let { it.slotId == localSlotId && it.held }
            if (!held) break
            val state = inputProcessor.playerStates.value[localSlotId] ?: break
            relayClient.sendState(
                state.copy(slotId = networkSlotId(localSlotId), touchpadClick = true)
            )
        }
    }
```

This has a worst case of one extra heartbeat tick if the release lands during the `delay`. The §5.2 version is preferred.

### 5.4 Do not do

- Do not remove the heartbeat: holds would then rely on other state changes and the receiver's 3 s timeout could fire mid-hold.
- Do not send a `touchpadClick = false` packet from the heartbeat loop as a "fix"; the state stream must remain the single source of release frames.
- Do not change the Windows receiver, the packet layout, the flag semantics, or the 40 ms pulse.
- Do not add receiver-side edge detection or a latch; the receiver is intentionally stateless.

---

## 6. Suggested test (optional, JVM)

The pipeline is a `ViewModel` and needs Android framework classes, so the cheapest deterministic test is a small flow-shape test with `kotlinx-coroutines-test`:

1. Add to `gradle/libs.versions.toml`:
   - `coroutines = "1.10.2"` (align with the version pulled by `androidx.lifecycle`; bump only if Gradle reports a conflict)
   - `kotlinx-coroutines-test = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-test", version.ref = "coroutines" }`
2. Add `testImplementation(libs.kotlinx.coroutines.test)` to `app/build.gradle.kts`.
3. New test in `app/src/test/java/com/arounre/controlay/ui/` that mirrors the heartbeat flow:

```kotlin
@Test
fun heartbeat_stops_after_release() = runTest {
    val click = MutableStateFlow(false)
    val sent = mutableListOf<Boolean>()
    val job = launch {
        click.map { it }.distinctUntilChanged().collectLatest { held ->
            while (held) {
                delay(1000)
                sent += true
            }
        }
    }
    click.value = true
    advanceTimeBy(3500)
    click.value = false
    advanceTimeBy(10)
    job.cancel()
    assertEquals(3, sent.size) // no extra beat after the release
}
```

If adding the dependency is not desired, skip the JVM test and use the device procedure in §7; it is conclusive.

---

## 7. Verification (must do before handoff/PR)

1. Build: `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`.
2. Device run with the receiver:
   - Start relay to the Windows receiver with the virtual DS4.
   - Tap the touchpad once (or click and hold for ~2 s, then release).
   - Touch **nothing** for at least 5 s.
   - Expected: touchpad appears pressed only during the tap/hold, then stays released.
3. Packet-level confirmation (Wireshark on the Windows port, or a temporary `Log.d` in `UdpRelayClient.sendState` showing byte 14):
   - Expected sequence for a tap: `01` then `00`, then **no further** `01` frames.
   - Current broken build: a `01` frame roughly every 1000 ms forever.
4. Regression: hold the touchpad for 3+ s; the receiver must not time out (1 Hz heartbeats keep arriving) and the touchpad must stay down. Release and confirm it clears.
5. Regression: press/hold other DS4 buttons with and without a touchpad click; no phantom input in a DS4 tester (e.g. hardwaretester.com/gamepad) or the target game.

### Acceptance criteria

- [ ] Heartbeat stops within one tick (preferably immediately) after the touchpad release.
- [ ] No `touchpadClick = true` frames are sent when the click is not held.
- [ ] Tap still emits at least one `0x01` frame (40 ms pulse preserved).
- [ ] Hold longer than 3 s is not interrupted by the receiver timeout.
- [ ] Release always clears the touchpad bit.
- [ ] No changes in `docs/touchpad-mapping-plan.md` wire format, Windows `controlay` repo, or packet layout.

---

## 8. Repo state at handoff

- `controlay-android` (`master`) still has the MVP1 touchpad work uncommitted (modified files plus new `TouchpadInputProcessor.kt`, `TouchpadCaptureHost.kt`, `TouchpadCaptureView.kt`, `TouchpadSettingsCard.kt`, `docs/`, `tasks/`). Apply this fix to that same working tree so it ships with the MVP1 touchpad pass.
- `controlay` branch `feature/add-touchpad-support` @ `d6deb1f` is committed and pushed; working tree clean; `cargo test` 20/20. No receiver change is required for this bug.
- When the fix is committed, follow the repo commit convention: `+` additions, `-` removals, `*` behaviour changes. Example:
  ```
  Fix touchpad heartbeat stopping on release

  * Cancel the 1 Hz heartbeat loop as soon as the click is released
  * Base the heartbeat lifecycle on the held state incl. the release emission
  ```

---

## 9. References

- `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt:214-252` - slot pipeline, state stream, heartbeat
- `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt:26-27` - `TOUCHPAD_MIN_PULSE_MS`, `STATE_HEARTBEAT_MS`
- `app/src/main/java/com/arounre/controlay/data/serialization/RelaySerializer.kt` - 15-byte serializer, flag at byte 14
- `app/src/main/java/com/arounre/controlay/data/serialization/PacketConfig.kt` - packet constants
- `docs/touchpad-mapping-plan.md` §3 Included, §5.3-§5.4, §6.4-§6.5 - heartbeat and release requirements
- Receiver: `src/logic.rs:299-324`, `src/protocol.rs:142-163` (verified correct; no changes)

---

## 10. Resolution (2026-12-16)

Applied the §5.2 preferred patch to `app/src/main/java/com/arounre/controlay/ui/ControllerViewModel.kt` in the same working tree (uncommitted, alongside the MVP1 touchpad pass):

```kotlin
val slotTouchpadClick = touchpadClick
    .map { it.slotId == localSlotId && it.held }
    .distinctUntilChanged()
...
launch {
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
```

- `.filter { … && it.held }` removed: the release emission now reaches `collectLatest`, which cancels any suspended tick and starts an immediately exiting `while (false)` block.
- Untouched, as required: `RelaySerializer`, `PacketConfig`, `TouchpadInputProcessor`, `TouchpadCaptureView`, the 40 ms `TOUCHPAD_MIN_PULSE_MS` pulse, the 1 s `STATE_HEARTBEAT_MS` interval, the `CONFLATED` per-slot channels, unwrapped state-stream release frames, and the Windows receiver.
- Ordering: click state is only mutated on the main dispatcher, so a tick that is already past its `delay` enqueues `true` before the release frame enqueues `false`; the conflated channel therefore ends on `false`. A tick whose resume runs after the release is cancelled before its body executes. No phantom `true` can survive the release.
- Optional JVM test from §6 was skipped (it would need a new `kotlinx-coroutines-test` dependency and would only mirror the operator chain, not exercise the ViewModel).

Verification done here: `:app:compileDebugKotlin`, `:app:testDebugUnitTest`, and `:app:assembleDebug` pass (JDK 21). The §7 device/packet checks remain open.

Docs updated with the same fix: `docs/touchpad-mapping-plan.md` §6.4 and §13.5, `docs/bug-report.md` BUG-19.

