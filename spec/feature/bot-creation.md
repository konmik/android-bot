## Bot creation

### Create a bot through chat

- The control-bot skill is available in every project.
- Requests to create or delete a bot select the control-bot skill.
- A bot is a project in the user interface.
- The user supplies the bot's name and requirements.
- Creating a bot registers a project and writes its instructions to AGENTS.md in its folder.
- Each bot has MEMORY.md for persistent facts, progress, and pending work.

The bundled skill uses the projects command through the private Android bridge.
ProjectSessions registers the project without selecting it or starting its chat, so instructions exist before its first invocation.
The skill tells each bot to read and update its own memory file.

### Schedule a bot

- When the user requests scheduling, creation also uses the schedule skill.
- Scheduled Pi execution uses the bot's folder as its working directory.
- Manual messages and scheduled runs share the bot's single active chat.
- A scheduled run clears that chat when it starts.
- The scheduled prompt tells the bot to follow its instructions, perform its task, and update its memory.

The skill supplies the bot's absolute directory through --cwd and uses the user's timing.
Each scheduled invocation uses the bot's saved conversation and reads the bot's files.
Opening the bot chat shows the scheduled run's messages and answers.

### Delete a bot through chat

- The user can request deletion by bot name.
- Deletion removes the project's app record and bot folder.
- The skill deletes schedules for the bot's folder and its child folders before deleting the bot.

The skill resolves the name to a project folder before deletion.
ProjectSessions closes the deleted project's chat and returns to the default chat when the deleted project was selected.
