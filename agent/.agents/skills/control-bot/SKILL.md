---
name: control-bot
description: Create or delete a bot in {{APP_NAME}}, including requests to create or delete a project. Use the schedule skill too when the user requests scheduled bot execution.
---

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. Set these shortcuts to the resolved absolute paths in each shell call:

```sh
projects=scripts/projects.mjs
```

A bot folder contains `AGENTS.md` for instructions. Use `$projects` to manage the app record. Commands return JSON. Check `ok` before reporting success.

## How to create a bot

1. Use the user's bot name and requirements. Ask for a missing name or purpose. Derive a single folder name from the name.
2. Run `$projects list` to check for an existing bot. Reuse a matching bot only when the user intends it. Choose a different folder for a distinct bot. Preserve existing files.
3. Run `$projects create --name 'Bot name' --folder 'bot-name'`. Use the returned project's `cwd` for all bot files.
4. Copy `BASE-BOT-AGENTS.md` to `AGENTS.md` in the bot's folder. Append the user's bot-specific instructions at the end of the file. For scheduled bots, describe what one invocation does.
5. If the user requests a schedule, read [the schedule skill](../schedule/SKILL.md). Create a prompt task with `--cwd` set to the bot's absolute folder and `--name` set to its name. Use the user's timing and this prompt unless they supply another one: `This is a scheduled invocation. Follow AGENTS.md and perform your task.`
6. Verify `$projects list` and scheduled tasks if any were scheduled.

## How to delete a bot

1. Run `$projects list` and resolve the requested bot to its project ID and `cwd`. Ask which bot when the name is ambiguous.
2. Read [the schedule skill](../schedule/SKILL.md). List tasks and delete those whose working directory is the bot's folder or a child folder. Verify success before proceeding so scheduled work cannot recreate deleted files.
3. Run `$projects delete PROJECT_ID`. This removes the app record and bot folder. Check `$projects list` to verify removal.
