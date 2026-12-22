# Task name
Default Open Chat to virtual screen

## Task description
Make the virtual screen the default display for app launches in Open Chat instead of requiring a hidden flag.

## Details
- Currently `androidApp/src/main/kotlin/com/zoffl/mybot/stateful/device/DeviceControl.kt` and `androidApp/src/main/kotlin/com/zoffl/mybot/gateway/device/DeviceCommandRouter.kt` default `PhysicalAllowed` (Open Chat) intent launches to `ActionDisplay.Physical` when `hidden` is omitted.
- Default intent launches to the virtual screen (`ActionDisplay.Hidden`) unless the caller explicitly requests the main screen (for example via a visible/main-screen flag or `hidden: false`, still rejected under `VirtualOnly`).
- Update `agent/.agents/skills/device-control/scripts/control.mjs` (options and default 45s intent timeout budget), `agent/.agents/skills/device-control/SKILL.md`, `spec/feature/androidApp/device-control.md`, and the matching runtime and Android tests.
