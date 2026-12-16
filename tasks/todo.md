# Task: Android DS4 touchpad click/hold (MVP1)

## Decisions confirmed with user

- Touchpad click maps to the controller slot whose gamepad has the same vendor/product ID. If none matches and exactly one slot is active, use that slot. Otherwise capture is inactive.
- A connected real mouse is allowed, but the UI warns that pointer capture is window-wide. Mouse events are ignored for the touchpad click flag.

## Implementation plan

- [x] Add 15-byte state packet support (`ControllerState.touchpadClick`, `PacketConfig`, `RelaySerializer`).
- [x] Add touchpad-capable pointer device discovery (`SOURCE_TOUCHPAD`) and mouse detection to `ControllerHardwareManager`.
- [x] Add vendor/product tracking and touchpad-to-slot resolution to `ControllerInputProcessor`.
- [x] Add captured-pointer click tracking (`ACTION_BUTTON_PRESS/RELEASE`, `ACTION_MOVE` cross-check, `ACTION_CANCEL`).
- [x] Add `TouchpadCaptureView` with focus-aware pointer capture, retries, and release on focus/capture loss.
- [x] Add ViewModel touchpad state, off-by-default preference, 40 ms minimum press pulse, and 1 Hz state heartbeat.
- [x] Add touchpad settings card with detection/support/mouse warning and capture status.
- [x] Wire capture host into the Compose screen and release on relay stop/interruption.
- [x] Add serializer unit test for the 15th flag byte.
- [x] Build and run unit tests.
- [x] Update `docs/touchpad-mapping-plan.md` and report remaining risks.
- [x] Update `docs/bug-report.md` for BUG-04/BUG-14/BUG-18.
- [x] Fix touchpad heartbeat so it stops on release (`docs/touchpad-heartbeat-handoff.md` §5.2).
- [x] Update `docs/bug-report.md` (BUG-19), `docs/touchpad-mapping-plan.md` (§6.4, §13.5), and the handoff (§10).

## Verification

- [x] `:app:compileDebugKotlin`
- [x] `:app:testDebugUnitTest` (5 tests, 0 failures)
- [x] `:app:assembleDebug`

## Review

- Implemented the full MVP1 click/hold path: 15-byte packet, touchpad discovery, slot resolution, pointer capture, 40 ms pulse, 1 Hz heartbeat, and release on every interruption path.
- Capture stays off unless the setting is enabled, the relay is running, the activity is resumed, and every detected touchpad resolves to a slot.
- Fixed the heartbeat lifecycle bug: the hold filter dropped the release emission, so `collectLatest` never cancelled the `while (true)` loop and the touchpad stayed phantom-pressed. The heartbeat now collects the mapped hold state (including `false`) and loops on `held`, so the release cancels the tick immediately.
- Remaining risk: `SOURCE_TOUCHPAD` detection and DS4 vendor/product behavior need real-device validation; device matrix from the plan is still pending.
- The heartbeat fix's packet-level checks (tap → `01`/`00`/silence, 3 s hold without timeout, no phantom input) still need a device + receiver run.
- No commit created.
