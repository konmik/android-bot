# Task name
Move privileged process to separate module

## Task description
Move all privileged process operations into a separate module, create a proper Koin setup for it, create a shared module for shared code such as utility setup, configure all checks to cover the new modules, and update all docs.

## Details
The privileged ADB shell helper (`HiddenAppServer` and its hidden display, capture, task, input, focus, and screen unlock operations) currently lives in `:androidApp` without its own Koin setup. It runs in a separate `app_process` process under the Android shell user while its bytecode is packaged inside the app APK.
