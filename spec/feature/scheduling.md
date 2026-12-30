## Scheduling

### Scheduled task management

- List current scheduled tasks.
- Schedule a new task.
- Cancel or delete a task.

The bundled schedule skill lists and manages persisted tasks through the private Android bridge.
Tasks use an offset timestamp or five-field cron expression, a captured phone timezone or explicit timezone, and the current or specified Linux directory.
The list includes task IDs, actions, next run times, status, and the latest result.
Cancellation disables future alarms and stops active work while retaining the task.
Deletion also removes its record.

### Scheduled actions

- Start Pi using a schedule.
- Run scheduled Pi prompts in the same saved chat used for manual messages in that folder.
- Clear that chat once when the scheduled run starts, before submitting its prompt.
- Keep the scheduled conversation visible when the user opens the bot chat.
- Start any shell command using a schedule.
- Start an Android intent using a schedule.

The task service resolves the folder's saved conversation and serializes scheduled turns for that chat.
After existing work and history loading finish, the turn clears the conversation before submitting its prompt.
Dispatch retries do not clear it again. The service saves the result and the same session ID.
For bot execution, the control-bot skill uses the bot's project folder and a prompt to follow its instructions and update its memory.
Shell commands run through Bash in the bundled PRoot environment with bounded output, a timeout, and process cleanup.
Shared schedule models live in `:shared` for both `:androidApp` and `:privilegedProcess`.
Scheduled intents only launch activities on the hidden display through the detached shell helper (`:privilegedProcess`, running under `app_process`). After an app-process restart, device control reconnects through Wireless debugging before launching the intent. Android permissions still apply. Broadcast and service intents are rejected.

### Background execution

- Start scheduled tasks even when the app process is not running.
- Restore schedules after device restarts and clock changes.
- Make scheduled task results available to Pi.

Android exact alarms start a dedicated foreground service with a notification and a bounded wake lock. Each service start enters the foreground before checking the delivery, including duplicate deliveries.
The receiver restores alarms after boot, app replacement, clock changes, and exact-alarm access grants.
Restoration skips missed cron occurrences and rearms overdue one-time tasks.
The task store retains the latest bounded output or error.
Interrupted executions are recorded without automatically replaying their external effects.
