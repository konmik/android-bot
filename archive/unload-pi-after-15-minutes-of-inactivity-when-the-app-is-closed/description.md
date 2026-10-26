# Task name
Unload Pi after 15 minutes of inactivity when the app is closed

## Task description
Unload Pi after 15 minutes of inactivity, but only while the app is closed. A notification alone does not mean the app is running. Use the notification only to prevent the system from killing Pi while it is actively working.

## Details
Track whether the app UI is open separately from the foreground service and its notification. Apply the inactivity timeout to every loaded chat, including the selected chat, while the app is closed. Keep idle Pi sessions loaded while the app is open.

Do not unload Pi while it is working. If the app is closed when work finishes, start the 15-minute inactivity timer then. Cancel the timer when the app opens or Pi resumes work. Start a fresh timer when the app closes with Pi idle.

The current timeout is 10 minutes and excludes the selected chat. Closing the app currently leaves that chat selected. Update this behavior and tie the foreground notification to active Pi work rather than idle session lifetime.

Verify that active work continues after closing the app, idle sessions unload after 15 minutes with the UI closed, reopening the app cancels unloading, and the notification alone does not keep idle Pi loaded.
