## Pi process

### Process lifecycle

- The app starts the Pi process when the app starts.
- When the app starts while the Pi process is still running, the app connects to the running Pi process.
- The Pi process can start again after stopping.

### Notification

- Hide the notification while the app is visible, including while Pi is working.
- Show the notification while the app is in the background and Pi is working.
- Hide the notification after 5 continuous minutes of background inactivity.
- Notification text distinguishes startup, active work, and inactivity.
