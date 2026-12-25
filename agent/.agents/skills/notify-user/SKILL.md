---
name: notify-user
description: Send the user an Android notification with a title and body through {{APP_NAME}}.
---

Resolve `scripts/notify.mjs` from this skill's directory and use its absolute path.

```sh
node /opt/com.zoffl.android.bot/.agents/skills/notify-user/scripts/notify.mjs --title 'Task finished' --body 'Your report is ready.'
```

Supply both a nonempty title and body. Quote both values to preserve spaces and line breaks.
Add `--bot 'BOT_ID'` to open that bot's chat when the user taps the notification. Use the bot's stable ID from `projects.mjs list` in [the control-bot skill](../control-bot/SKILL.md).
Without `--bot`, tapping the notification opens the app. Unknown bot IDs return an error.
The command returns JSON. Check `ok` before reporting success. A successful result contains `posted: true`.
If the command returns `permission_required`, tell the user to allow notifications for {{APP_NAME}} in Android Settings.
