# Task name
Prevent virtual display from interrupting main keyboard

## Task description
When the bot runs in the background on a virtual display, the user's keyboard on the main screen sometimes becomes unresponsive, including on the latest Android versions. Fix this so background virtual-display work does not interrupt normal keyboard usage on the main screen.

## Details
Root cause verified in AOSP (`InputMethodManagerService`, `WindowManagerService`, `RootWindowContainer`, and `VirtualDisplayAdapter`):
- Android only allows the single top focused display (`mTopFocusedDisplayId`) to own the active `InputMethodManagerService` client and IME binding.
- `HiddenVirtualDisplayGateway` creates a trusted virtual display (which `VirtualDeviceImpl` gives `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS`) without `VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED`.
- App launches, task raises, taps, and `HiddenInputFocus.renewDisplayFocus()` move the virtual display to the top of `RootWindowContainer`. `InputMethodManagerService` then unbinds the main screen's client, swaps its single active IME binding to `AdbInputMethod`, and rejects IME calls from Display 0 with `INVALID_DISPLAY_ID`.

Method to fix:
1. Add `VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED` (`1 << 16`) alongside `VIRTUAL_DISPLAY_FLAG_TRUSTED` and `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS` in `HiddenVirtualDisplayGateway.buildDisplayConfig()`. New virtual displays are added at `POSITION_BOTTOM`, and this flag prevents launches, taps, and focus updates from moving the virtual display above Display 0 while keeping its own per-display focus (`DisplayContent.hasOwnFocus()`). No extra permission is required beyond `ADD_TRUSTED_DISPLAY`.
2. Stop binding a software IME to the virtual display: remove `setInputMethodComponent(AdbInputMethod)` from `HiddenVirtualDisplayGateway.buildVirtualDeviceParams()`, set the virtual display IME policy to `WindowManager.DISPLAY_IME_POLICY_HIDE`, and stop calling `HiddenInputFocus.renewDisplayFocus()` for virtual-display text entry.
3. Replace soft-keyboard text entry on virtual displays with non-IME input:
   - Primary: use `UiAutomation` (with `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`) via `getWindowsOnAllDisplays()` for the virtual display ID to find the focused editable `AccessibilityNodeInfo`, set text with `ACTION_SET_TEXT` (full Unicode and emoji support), and trigger submit with `R.id.accessibilityActionImeEnter`.
   - Fallback for custom-drawn views that reject `ACTION_SET_TEXT`: create a `VirtualKeyboard` via `VirtualDevice.createVirtualKeyboard()` associated with the virtual display ID and send hardware key events directly to that display without touching `InputMethodManagerService` or `mTopFocusedDisplayId`.
