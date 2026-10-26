# Task name
Fix hidden display takeover focus, typing, and Recents issues

## Task description
Fix all the inconsistent takeover test issues: focus checks, typing failures, Recents selection, and leftover test tasks. Determine which failures come from the app and which come from the tests, and fix both.

## Details
The takeover test launches a fixture on a hidden display, types text, increments a counter, opens the same activity through Recents, and checks that its state survives and hidden control stops.

### Focus
- On the Pixel 5 running Android 14, the globally active accessibility window can belong to the hidden display while MyBot remains visible on the main display.
- The assertion using rootInActiveWindow.packageName can therefore fail without the main screen changing.
- Use observations tied to the intended display and verify that hidden control preserves the main screen.

### Typing
- The type command sometimes reports success, but the expected editor text does not appear.
- Dedicated input tests passed on the Pixel and emulator. Those tests wait for idle after tapping the editor; the takeover test types immediately.
- Investigate editor focus, input connection session changes, and asynchronous text delivery. Establish whether the failure is test timing or a product defect before changing behavior.
- Verify actual editor contents, including text replacement, Unicode, and multiline input.

### Recents
- Leftover fixture tasks can make the selector choose an older activity. Fourteen old fixture tasks were found during investigation.
- The Pixel's Recents label is on a clickable parent, while the snapshot child has no content description. The current selector expects both the label and snapshot resource ID on one node.
- Select the exact task created by the test, verify that it moves to the main display, and check that its text and counter survive.
- Clean up fixture tasks reliably, including after failures, without removing unrelated tasks.

### Verification
- Reproduce each failure with focused evidence before applying a fix. Avoid weakening assertions simply to make the test pass.
- The pre-merge baseline also failed at focus and Recents checks. One baseline emulator run passed, while later runs failed at different Recents steps. A merged run failed at typing after stale fixture tasks were removed.
- Run repeated clean takeover tests on Android 14 and the newer personal emulator. Check focus, observed text, exact task identity, preserved state, and rejection of hidden control after takeover.
- Keep the passing failed-launch/reconnect, ownership, atomic batch, background schedule, and dedicated input checks passing.
