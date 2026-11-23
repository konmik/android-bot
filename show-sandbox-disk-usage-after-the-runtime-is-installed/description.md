# Task name
Show Sandbox disk usage after the runtime is installed

## Task description
Report Sandbox storage in App information after the app has installed and started its runtime.

## Details
Install the debug app on the Android 17 phone emulator. Complete setup, send a chat prompt, and wait for a reply. Go to Settings and open App information. Bots, Runtime, and Other report disk usage. Sandbox reports "Unavailable" across repeated visits while the runtime is active.

The App information requirements define Sandbox as the installed environment outside Runtime. Report its allocated storage without double counting files already included in the other categories.
