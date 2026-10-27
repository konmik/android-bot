---
name: control-bot
description: Create or delete a MyBot bot, including requests to create or delete a project. Use the schedule skill too when the user requests scheduled bot execution.
---

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. Set these shortcuts to the resolved absolute paths in each shell call:

```sh
projects=scripts/projects.mjs
```

A bot is a project in the MyBot UI. Its folder contains `AGENTS.md` for instructions and `MEMORY.md` for persistent notes. Use `$projects` to manage the app record. Creating a folder alone does not register a project. Commands return JSON. Check `ok` before reporting success.

## Create a bot

1. Use the user's bot name and requirements. Ask for a missing name or purpose. Derive a single folder name from the name.
2. Run `$projects list` to check for an existing bot. Reuse a matching bot only when the user intends it. Choose a different folder for a distinct bot. Preserve existing files.
3. Run `$projects create --name 'Bot name' --folder 'bot-name'`. Use the returned project's `cwd` for all bot files. Creation keeps the current chat selected and does not start the new bot.
4. Write `AGENTS.md` in that folder. Turn the requirements into instructions for the bot's purpose, tasks, constraints, and expected output. Specify what one scheduled invocation does when scheduling is requested. Instruct the bot to read `MEMORY.md` at the start of each invocation. Keep only lasting facts and useful corrections in memory, and update it only when those change. Keep conversations and Markdown files concise. Omit routine run logs, tool details, and repeated or unchanged results. Report meaningful outcomes, failures, or required user actions briefly.
5. Create `MEMORY.md` with any initial facts supplied by the user. Leave it empty when there are none. Read both files back to verify the setup.
6. If the user requests a schedule, read [the schedule skill](../schedule/SKILL.md). Create a Pi task with `--cwd` set to the bot's absolute folder and `--name` set to its name. Use the user's timing and this prompt unless they supply another one: `This is a scheduled invocation. Follow AGENTS.md, read MEMORY.md, and perform your task. Update MEMORY.md only with lasting facts or useful corrections. Omit routine logs and unchanged results. Report meaningful outcomes, failures, or required user actions briefly.` Check for an equivalent task before adding one. Report the bot and schedule results separately if scheduling fails.

## Delete a bot

1. Run `$projects list` and resolve the requested bot to its project ID and `cwd`. Ask which bot when the name is ambiguous.
2. Read [the schedule skill](../schedule/SKILL.md). List tasks and delete those whose working directory is the bot's folder or a child folder. Verify success before proceeding so scheduled work cannot recreate deleted files.
3. Run `$projects delete PROJECT_ID`. This removes the app record and bot folder. Check `$projects list` to verify removal.
