---
name: sqlite
description: Use when the user's task requires structured data storage.
---

# SQLite

`sqlite3` is bundled in the bot's Linux environment.

Create a database only when the task requires one.

Keep databases in the current working directory, which persists across restarts.

Keep only the minimum number of columns and rows required to perform the task.

When creating, updating, or deleting records, inform the user and include the database name.
