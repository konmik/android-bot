# Device control

The app opens Android debugging setup from Settings. A paired wireless debugging connection lets the agent capture screenshots and control the phone through its phone tool.

## Sub-features

- Show the current debugging connection in Settings.
- Open setup, inspect pairing instructions, and return with Done.
- Start pairing through the app's notification and a six-digit Android pairing code.
- Disconnect from setup, or stop active control from the session notification.
- A failed control request offers Android debugging from chat.

## How to get to it (user POV)

From Main, open the menu, choose Settings, then Android debugging. Setup shows Connected, Waiting for Wireless debugging, or Disconnected. Done returns to Settings. New pairing requires Developer options and Wireless debugging on the device, notification permission, and local-network permission on Android 37 or later.

## Driving it with ADB

Preconditions: launch and doctor pass, idle chat, and no concurrent driver.

Run `python $verify drive --run $run --feature device`. It opens the menu and Settings, captures connection status, opens Android debugging, records its activity and instructions, chooses Done, and returns to chat. It does not choose Start pairing or Disconnect and does not edit credentials.

Retain `device-<id>/actions.jsonl`, result, process proof, Settings/setup XML and PNGs, and `activity.txt`.

For a phone screenshot journey, require an already paired, connected device and an active registered conversation. Ask the model to call the phone tool with empty actions. Retain its screenshot tool result. Pairing, disconnect, coordinate actions, and the active-control Stop action need separate explicit journeys; merely viewing setup does not prove them.

## Gotchas

- Opening setup resumes previously enabled automatic connection. It does not initiate new pairing.
- A disconnected device cannot complete screenshot or control journeys. Capture the disconnected status and attempted route; do not grant permissions or replace pairing credentials to hide that prerequisite.
- An existing pairing is not proof that a screenshot or coordinate action succeeded.
