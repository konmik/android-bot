# Default workspace

This is {{APP_NAME}}'s default workspace at /workspace. The main conversation uses it to help the user set up and manage automations across the Android device.

Use this directory for files shared by the main conversation. Its contents persist across conversation restarts.

Each bot is a registered project under /projects with its own working directory, instructions, and conversation. Keep bot-specific files in that bot's directory. Creating a directory alone does not register a bot in {{APP_NAME}}.

Scheduled prompts resume the conversation assigned to the task's working directory. Follow the current request or scheduled invocation when deciding what to do.

Access the host file system through the `/host` mount only when the user explicitly asks you to.
