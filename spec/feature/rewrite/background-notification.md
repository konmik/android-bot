## Background notification

### Session notification

- The app hides the session notification while the app is visible, including while Pi is working.
- Show the notification when the app enters the background.
- Keep the notification visible while background work is active.
- Hide the notification after 5 continuous minutes of background inactivity.
- Show the notification again when background work resumes.
- Notification text describes startup, active work, or the idle grace period accurately.

*Spec*

- Cancel the inactivity timer when the app returns to the foreground or work resumes.
- Remove foreground-service mode when hiding the notification, without stopping the service or Pi.
- Idle status updates do not restart the inactivity timer or restore a hidden notification.
- Rewrite sends app visibility to its Pi service through its existing process connection.
