# Device control

The app opens Device control and Android debugging setup from Settings. A paired wireless debugging connection lets the agent capture screenshots and control the phone through the `device-control` skill (`scripts/control.mjs`) via `bash`.

## Sub-features

- Show the current debugging connection in Settings -> Connections -> Device control and under Control access -> Android debugging.
- Toggle `Keep virtual screen always on` on the Device control screen.
- Open Android debugging setup, inspect connection status, the five pairing steps (step 3 shows a checkmark when authorization timeout is disabled), any `Open notification settings` permission blocker or `Pairing` loading indicator, and return via top-bar `Back`.
- Start pairing through the `Pair Android debugging` notification and a six-digit Android pairing code, or open Developer options when authorization timeout is enabled.
- Run default virtual-screen app control with `DISPLAY_IME_POLICY_HIDE` and focus isolation so virtual-display work and text entry (`UiAutomation` + `VirtualKeyboard` fallback) do not interrupt the user's main-screen keyboard, while `--main-screen` text entry uses `AdbInputMethod`.
- Toggle `Virtual screen preview` from the Chat top bar and stop active control from the session notification `Stop` action.
- Incomplete device control readiness returns to Main and displays `Set up device control`.

## How to get to it (user POV)

From Chat, tap `Back` to return to Main, then tap the top-bar `Settings` icon, choose `Device control`, then `Android debugging`. Setup shows `Connected`, `Authorization timeout enabled` (with `Open Developer options`), `Waiting for Wireless debugging`, or `Disconnected` (the last two show `Start pairing`). Top-bar `Back` returns through `Device control` and `Settings` to Main. New pairing requires Developer options and Wireless debugging on the device, notification permission, and local-network permission on Android 37 or later.

## Driving it with ADB

Preconditions: launch and doctor pass, idle chat, and no concurrent driver.

Run `python $verify drive --run $run --feature device`. It navigates Chat `Back` -> Main `Settings` -> `Device control` (verifying `Android debugging` and `Keep virtual screen always on`) -> `Android debugging` (verifying `Pair this phone` and one of the four status titles), records `activity.txt` and screenshots, then taps `Back` through `Device control` and `Settings` and returns to chat. It does not tap `Start pairing` or toggle settings permanently and does not edit credentials.

Retain `device-<id>/actions.jsonl`, result, process proof, Settings/Device control/setup XML and PNGs, and `activity.txt`.

For a phone screenshot or virtual-display keyboard isolation journey, require an already paired, connected device and an active registered conversation. Ask the model to run `scripts/control.mjs screenshot` or virtual-display `type` via `bash`. Retain its tool result. Pairing, virtual-screen (default) vs main-screen (`--main-screen`) control, coordinate actions, main-screen IME preservation during virtual-display input, `Virtual screen preview`, and the active-control `Stop` action need separate explicit journeys; merely viewing setup does not prove them.

## Gotchas

- `SessionService` and `AdbPairingService` start automatic connection; opening `Android debugging` observes authorization timeout status and does not initiate new pairing.
- There is no `Done` or `Disconnect` button in the setup UI; navigate back with top-bar `Back`.
- A disconnected device cannot complete screenshot or control journeys. Capture the disconnected status and attempted route; do not grant permissions or replace pairing credentials to hide that prerequisite.
- An existing pairing is not proof that a screenshot or coordinate action succeeded.
