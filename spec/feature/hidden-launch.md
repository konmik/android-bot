## Hidden launch

### Launch and control an app on a hidden screen

- App launch defaults to the virtual display in all conversations; Open Chat can opt into the main screen with `--main-screen` (`hidden: false`).
- Hidden launch starts the app on a virtual display without replacing the user's main screen.
- Later control commands in the conversation target the hidden display.
- Hidden control supports screenshots, coordinate gestures, focused text entry, editor actions, and Back.

`control.mjs intent` launches an app on the virtual display by default through the detached shell helper (`HiddenAppServer` in `:privilegedProcess`) started by ADB under `app_process`. Bot and scheduled conversations always use hidden control, while Open Chat can opt into the main screen with `--main-screen` (`hidden: false`). The helper supplies the display automatically. The first launch requests a separate task so Android does not move an existing main-screen activity into the hidden display. Screenshots and actions use the selected task, and failed hidden launches never fall back to the main screen.

Hidden actions temporarily focus the virtual display and restore the previous task afterward. Focus restoration does not override a user takeover.

### Sequential bots reuse one hidden display.

- Sequential bots reuse the same virtual display.
- Only one bot controls the display at a time.
- A bot releases control when its turn finishes, stops, fails, or explicitly releases control.
- The next bot can acquire the display immediately after control is released.
- Releasing control starts a one-minute idle timer unless always on is enabled in [Virtual screen](virtual-screen.md).
- Acquiring control cancels the idle timer.
- The timer does not run while a bot holds control, including time spent waiting for its model.
- After one idle minute with always on disabled, close the display and release its image buffers even if app tasks remain on it.
- The next hidden app launch creates a display when none exists.
- Bot identities and screenshots remain separate when the display is reused.
- Reject screenshots and input from a previous control lease.
- Bots do not receive an API for display creation, sharing, expiry, or destruction.
- The skill's app commands manage the display automatically without instructions about sharing in bot prompts.

The detached helper in `:privilegedProcess` runs its own Koin setup (`privilegedModule()`) and owns one reusable display and its idle deadline. The device command bridge releases the lease at turn completion and cancels pending input before handoff. App launch acquires the display internally. A generation check prevents an old idle callback from destroying an acquired display. Display removal destroys its remaining activity content instead of moving it to the physical screen.

### Hidden typing uses ADB without a transparent window

- Do not create a transparent activity or overlay for hidden text entry or editor actions.
- Do not pause or resume the controlled activity during hidden input.

The virtual display is created with own-focus and steal-top-focus disabled flags, no bound input method component, and hidden display IME policy so background work does not disturb the main screen's keyboard or focus.

Hidden text entry and editor actions use `UiAutomation` on the virtual display to find the focused editable node, set text via `ACTION_SET_TEXT`, and submit via `ACTION_IME_ENTER`. When a custom-drawn view rejects those actions, the shell helper falls back to a `VirtualKeyboard` associated with the virtual display to send hardware key events directly without touching the system input method service. Text and editor actions validate display ownership before and after input and cancel immediately on user takeover.

### Bring the app to the main screen

- The hidden app appears in the recent apps list.
- Selecting the app moves its task to the main screen in the foreground.
- The bot stops controlling the target app after the user takes over.

Android exposes the virtual device's tasks in Recents and moves the selected task to the main display. The helper detects task movement, and subsequent commands return `user_takeover` until an explicit app launch selects a target.

### Set up hidden launch

- The user can pair and connect the app through Android Wireless debugging.
- Starting the shell helper requires an authorized ADB connection.
- Hidden control does not require Accessibility access.

Settings opens a separate pairing screen. The bundled ADB client connects to this phone through loopback and starts `HiddenAppServer` (packaged from `:privilegedProcess` into the `:androidApp` APK) under `app_process`. Hidden control then uses the authenticated local connection described in [Device control](device-control.md#device-control-survives-network-changes). The ADB identity stays in private storage excluded from backups. Disconnect removes hidden displays without moving their remaining apps to the main screen.

### Hidden launch works on Android 14.

- Recognize and reuse this phone's existing companion-device association.
- Do not create duplicate associations when retrying a hidden launch.
- Support the Pixel's Android 14 companion-device behavior.

Association lookup uses Android's structured companion-device API instead of depending on shell output formatting.

### Failed hidden launches do not leave subsequent control stuck.

- Report a hidden-launch failure without opening the app on the main screen.
- Clear the failed hidden target when control is released so subsequent screenshots can work.

The conversation's selected target and device-control lease are cleared together on release.

### Virtual display matches screenshot size

- Size the virtual display to the bounded screenshot width and height so hidden screenshots require no downscaling.
- Limit the short side to at most 720 pixels while preserving the main display aspect ratio, keeping smaller screens at their original size.
- Scale the virtual display density proportionally to preserve app layout scale.

Virtual display creation derives its width, height, and density from the default display's real metrics using the same 720-pixel short-side screenshot bound chosen as optimal for AI image and text recognition.
