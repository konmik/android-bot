## Device control

### Device control modules

- All Accessibility features live in a separate module.
- The Accessibility module is optional and selected through a build variant.
- ADB-only features live in another module.
- The ADB module is included by default.
- Builds without the Accessibility module do not declare its service or request Accessibility access.

The default build uses the ADB backend. Accessibility code and Android service declarations belong only to builds that include that feature.

### Gradle module layout

- `:privilegedProcess` holds the detached ADB shell helper (`HiddenAppServer` and its hidden display, capture, task, input, focus, and screen unlock operations) with its own Koin setup (`privilegedModule()`).
- `:androidApp` packages `:privilegedProcess` into the app APK and launches it under `app_process`.
- `:shared` holds shared utilities (`Result`, `AppDispatchers`, `Log`, `AppJson`, `coroutineModule`), helper wire and authentication utilities (`HelperAuthentication`, `BoundedLine`), and shared device, schedule, and credential models used by both `:androidApp` and `:privilegedProcess`.
- All checks (source checks, inspections, lint, unit tests, coverage, and CRAP) cover `:androidApp`, `:privilegedProcess`, and `:shared`.

The app and the detached shell helper share wire framing, mutual authentication, and models through `:shared`, while privileged `app_process` operations remain isolated in `:privilegedProcess`.

### The app controls other Android apps through ADB.

- Implement screenshots, coordinate gestures, text replacement, editor actions, navigation, intents, and idle waits without Accessibility access.
- Support visible apps and [hidden apps](hidden-launch.md).

The backend uses the detached shell helper from `:privilegedProcess` on this phone. The private device bridge keeps the same command and screenshot records for both displays.

### The user enables device control through Android debugging setup.

- Let the user enable Developer options, turn on Disable adb authorization timeout and Wireless debugging, and enter Android's pairing code.
- Verify that Android's ADB authorization timeout is disabled before pairing finishes.
- Discover pairing and connection ports and connect automatically.
- Make Connected, authorization timeout required, and Disconnected status visually distinct.
- Show errors instead of leaving pairing stuck when setup fails.
- Make Start pairing open Developer options even when Android Settings already has another page open.

The app uses a pairing notification for code entry, discovers this phone's ADB endpoints, and observes Android's authorization timeout setting so pairing completes once ADB is connected and the timeout is disabled. The setup screen reports connection state, progress, and errors.

### Device control survives network changes.

- Keep active device control connected when the phone changes Wi-Fi networks.
- Keep active device control working without Wi-Fi or mobile data.
- Do not require a cable for active device control.

ADB starts the detached helper (`HiddenAppServer` from `:privilegedProcess`) under `app_process`. The app and helper authenticate each other through `HelperAuthentication` and `BoundedLine` from `:shared` using separate proofs from a random launch secret. Commands continue over loopback when Wireless debugging or network connections stop. When always on is enabled in [Virtual screen](virtual-screen.md), the detached helper stays alive across app restarts and the app reconnects over loopback without requiring Wireless debugging. Starting a fresh helper after an app-process or phone restart requires Wireless debugging.

### Phone commands preserve a healthy helper connection.

- Keep the helper connected when a command times out or is cancelled.
- Keep the helper connected when a task stops, releases control, or fails to clear its hidden target.
- Reuse a healthy helper when setup requests another connection.
- Cancel pairing separately from active phone control.
- Keep authenticated ADB open after helper startup and reuse it to restart the helper.
- Keep the connections open when a socket write stalls or a command sends an invalid frame.
- Return connection errors to the model so it can decide what to do next.

The app owns the ADB connection independently of the helper. The local writer sends requests and cancellations in order, and callers enforce their own deadlines. A bad frame affects only the command associated with it. A failed release keeps its cleanup pending for the next launch. Each device-control command reports its own result, and a retry is a new command.

### Device-control setup guidance follows connection state.

- Show the setup invitation whenever device control is unavailable.

The [main screen](main-screen.md) uses its current ADB connection state to show the setup card and opens Android debugging from the card's action.

### The app controls the device through a bundled CLI.

- `control.mjs` `screenshot` and `batch` commands automatically attach screenshot PNG images to bash tool results so the model can inspect them directly.
- Device control supports installed-app lookup, status, screenshots, coordinate gestures, focused text entry, editor actions, navigation, intents, idle waits, batches, and release.

The bundled CLI script `control.mjs` communicates with Android over the private bridge. A zero-tool runtime hook reads the returned screenshot file and attaches the PNG image directly to the bash result without a separate image-read call.

### The CLI communicates with Android through a private local bridge.

A filesystem socket in app-private storage connects the Linux runtime to Android with request IDs, owner tokens, bounded timeouts, and cancellation when the client disconnects.

### The app observes the screen through screenshots.

- Accessibility queries and element selectors are disabled.
- The model chooses controls from screenshots and acts in screenshot coordinates.

The ADB backend supplies screenshots and gestures without an accessibility tree or element queries.

### The app can enter text and use supported editor actions.

The app focuses a field with a coordinate tap. A bundled input method replaces that field's text and invokes its current editor action. The shell helper selects the input method for the operation and restores the previous keyboard afterward.

### Coordinate taps and gestures are supported.

- Convert taps, long presses, and both swipe endpoints from screenshot coordinates to device coordinates automatically.
- Coordinate gestures use the latest screenshot captured in the same session.
- Require a screenshot before coordinate gestures and forget captured screenshots when control is released.
- Keep screenshot records separate for each conversation and display.
- Reject out-of-bounds coordinates and screenshots whose display geometry has changed.

Android tracks the latest screenshot geometry for each owner without exposing internal screenshot IDs. Coordinate gestures use that latest capture, and Android maps each axis using its actual size ratio and validates the display before dispatching the gesture.

### The app can open menus and scroll using screenshot coordinates.

The app taps menu controls and uses swipes to scroll. A new screenshot shows the result before the model chooses controls from the changed screen.

### The app can navigate the device.

The press command supports Back, Home, recent apps, notifications, and quick settings through ADB. Hidden displays support Back.

### The app can send Android intents.

The intent command dispatches an intent URI or structured action, data, component, package, categories, and primitive extras under Android's permission and activity launch rules. App launches default to hidden control on the virtual display in all conversations. Open Chat conversations can opt into the main screen with `--main-screen` (`hidden: false`). Hidden launches acquire the shared hidden display and bind later commands to the selected app. Its reuse and one-minute idle expiry are defined in [Hidden launch](hidden-launch.md). Selecting that app in Recents transfers it to the main display and ends hidden control.

### The app can group predictable actions and observe their result.

- Execute action batches sequentially.
- Stop a batch at its first failed action.
- Wait locally for a bounded quiet period before the final screenshot.
- Return one final screenshot instead of an image after every action.

The device lease and action lock protect the batch. Idle waits sample screenshots until the display remains visually stable for the quiet period. The model inspects the final image to confirm the requested result.

### Screenshot images use a bounded resolution.

- Downscale screenshots to 720 pixels on the shorter side while preserving aspect ratio.
- Keep images at their original size when their shorter side is already 720 pixels or less.
- Encode screenshots as PNG.

The 720-pixel short-side bound is chosen because it is optimal for AI image and text recognition. The final encoded image dimensions determine coordinate conversion.

### Screenshot outputs attach images directly and hide private metadata.

- Attach the verified PNG image from `control.mjs` `screenshot` and `batch` outputs directly to bash tool results.
- Strip internal bridge and coordinate-frame metadata from `control.mjs` outputs before returning them to the model.
- Preserve user image attachments and saved conversation history.

A zero-tool runtime hook inspects successful bash results from `control.mjs`, verifies the PNG header and dimensions against the reported screenshot metadata, and appends the image block directly to the tool result.

### Only one conversation can operate the device at a time.

A shared coordinator holds a conversation lease across commands, rejects competing owners, and releases control on explicit release, turn completion, session failure, or replacement.

### The user can see and stop active device control.

The foreground notification shows active device control and provides Stop, which cancels pending work and prevents the stopped conversation from issuing further controls until a new user message resumes it.
