---
name: schedule
description: List, create, cancel, or delete scheduled prompts, shell commands, and Android intents, including recurring cron tasks.
---

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. Set these shortcuts to the resolved absolute paths in each shell call:

```sh
schedule=scripts/schedule.mjs
control=../device-control/scripts/control.mjs
```

Use `$schedule` for tasks that must start later even when the app's process is gone. Android stores the tasks and wakes the app. Responses are JSON. Check `ok` before reporting success. Run `$schedule --help` for options.

```sh
$schedule list
$schedule status
$schedule add --at '2027-01-01T09:00:00+01:00' --pi 'Summarize the project changes' --name 'Project summary'
$schedule add --cron '0 9 * * 1-5' --timezone Europe/Berlin --cwd /workspace --shell 'git status --short'
$schedule add --at '2027-01-01T09:00:00Z' --intent '{"mode":"activity","action":"android.settings.SETTINGS","package":"com.android.settings"}'
$schedule cancel TASK_ID
$schedule delete TASK_ID
```

Choose exactly one time option and one action. `--at` needs an ISO timestamp with an explicit UTC offset or `Z`. Cron has five numeric fields for minute, hour, day of month, month, and weekday. Fields support `*`, lists, ranges, and steps. Weekdays 0 and 7 mean Sunday. Restricted day of month and weekday fields use OR. The timezone defaults to the phone's timezone captured at creation. The working directory defaults to the current session's directory. Use an explicit timezone when the user's intended local time differs. `--timeout-seconds` accepts 1 through 3600.

The runtime resumes the conversation assigned to the task's working directory. Conversation turns in the same directory run sequentially. Tasks in different directories can run concurrently. A shell action runs its command in the task's working directory. Intent JSON supports `mode` (`activity`), `uri`, `action`, `data`, `package`, `component`, `type`, `categories` as strings, and `extras` as string, number, or boolean values. Use a URI alone or separate intent fields. Scheduled intents only launch activities. Hidden routing is automatic through the app's authorized ADB connection. Android permissions still apply. Check the recorded result before claiming an activity opened.

Check `$schedule status` for exact alarm access. If access is missing, open the package-specific settings intent returned by status or the failed add response using `$control intent`. For example, `$control intent --action android.settings.REQUEST_SCHEDULE_EXACT_ALARM --data 'package:PACKAGE_FROM_RESPONSE'`. The user grants access in Android settings. Retry the add after access is granted.

Use `$schedule list` to find IDs, next runs, status, and the latest result or conversation ID. Cancellation disables future runs and stops a running task. Deletion also removes its record. Missed cron occurrences are skipped. An overdue one-time task runs once when scheduling is restored. A task never overlaps itself. Android force-stop prevents scheduled execution until the user opens the app again.
