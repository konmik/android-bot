## Agent lifecycle

### Background sessions

- Keep each project's agent running when the user leaves its chat or switches projects.
- Keep agents running when the activity closes.
- Hide the notification while the app is visible, including while agents work.
- Keep an ongoing notification during background work and hide it after 5 continuous minutes of background inactivity.

The foreground service owns a session map keyed by saved conversation IDs. Project selection changes the displayed conversation without stopping other agents.

### Shared runtime

- Share one Node.js process across loaded project agents.
- Keep each agent's history, working directory, and device-control identity separate.
- Share the runtime with scheduled Pi conversations.
- Start Pi as early as possible when the app's session service starts.
- Keep the shared process running for the session service's lifetime, even when no conversation is loaded.

The runtime routes commands and events by conversation ID. Each Pi session runs in a worker thread with its own environment and JavaScript heap. The foreground service retains the process separately from individual sessions, so unloading the last conversation does not stop Pi.

### Inactivity

- Do not unload a session while its chat is open and the app is visible.
- Unload an inactive session after 10 minutes of inactivity.
- Keep sessions loaded while they have pending work, including tools, retries, or compaction.
- Preserve saved history when a session unloads.
- Restore an unloaded session when the user returns to it or sends another message.
- Deliver the first message after restoration.

The session coordinator starts the inactivity timer only when a session has no active viewer in the visible app and no pending work, and cancels the timer if the user returns or interacts with it. Pi's session task graph prevents unloading while background work remains. An unloaded chat keeps its last displayed messages. Restoration uses the saved conversation ID.

### Explicit closure

- Clear starts an empty chat in the selected conversation.
- Clear applies the current default model and its effort from Settings.
- Clear preserves other agents and project files.
- Service destruction closes all of its project sessions.

Clear resets the selected conversation while preserving its saved ID. Closing a session releases its worker and device-control owner. Scheduled runs use the same conversation as manual chat, and their messages remain available after the worker closes.
