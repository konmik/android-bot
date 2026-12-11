## Notification

### Agent notifications

- The agent can use a bundled skill to send a notification to the user.
- The skill sends a title and body text to the app.
- The app shows a regular Android notification with that title and body.
- The skill accepts an optional bot folder name as the notification destination.
- Tapping a notification without a bot folder opens the app.
- Tapping a notification with a bot folder opens the chat for that folder.

The notify-user skill sends the message through the private app socket without requiring ADB access.
Each message appears separately on the Agent notifications channel.
The app checks that the supplied bot folder belongs to a project before posting.
Each notification keeps its own destination. The app selects the project and opens its chat on both a fresh launch and an existing activity.
The command returns an error when app notifications or the channel are blocked.

### When the app goes into the background, it shows a notification to keep conversations running.

The session service owns the project sessions. While the app is visible, its notification is hidden, including while Pi works. In the background, the service uses foreground mode and shows an ongoing notification with Android's standard chat icon. Its status accounts for all loaded project sessions, provider work, and active device control. The notification hides after 5 continuous minutes of background inactivity and returns when background work resumes. The text describes startup, current work, or inactivity. Hiding it removes foreground mode and keeps the service and sessions running. Tapping the notification reopens the app. The app requests notification permission once and keeps the service running if permission is denied.

### Scheduled tasks show a foreground notification while they run.

The scheduled task service shows its own notification until its active work finishes.
