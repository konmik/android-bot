## Virtual screen

### Keep virtual screen always on

- Provide a toggle in Device control settings to keep the virtual screen always on.
- Persist the toggle across app restarts.
- While enabled, do not destroy the virtual screen after the one-minute idle timeout.
- While enabled, keep the virtual screen and its running apps alive when the app restarts.
- When the app restarts while a detached helper is running, reconnect automatically to that helper and its existing virtual screen.
- When disabled, resume the one-minute idle timeout for an unowned virtual screen and stop keeping the helper alive across app restarts.
- Explicit disconnect closes the helper and removes the virtual screen even when always on is enabled.

*Spec*

- Store the always-on preference in Android debugging settings preferences.
- Sync the always-on policy to the detached helper (`HiddenAppServer` in `:privilegedProcess`) on connect and whenever the toggle changes.
- Expose a loopback reconnect socket from the detached helper authenticated through `HelperAuthentication` and `BoundedLine` from `:shared` with a random secret stored in app no-backup files.
- On helper startup or auto-reconnect, attempt reconnecting to the saved helper endpoint before starting a new helper under `app_process` over ADB.
- Shut down and replace the helper if the installed APK path changed across an app update so `app_process` runs the `:privilegedProcess` code packaged in `:androidApp`.
