## Bundled runtime

### The app bundles the latest Node distribution to run Pi Durable.

The installer acquires the pinned Linux Node.js image and required packages into build/dependencies. Gradle packages the prepared filesystem and native libraries into the app.

### The app runs Pi Durable in a background process.

- Start Pi promptly and retain it while the session service is running.
- Keep loaded conversations running independently when switching chats.
- Share the process with scheduled Pi conversations.

The foreground service retains one Pi host through PRoot and exchanges JSON commands and events on background coroutines. Conversation closure releases its worker; service destruction releases the host retention. Scheduled prompts open separate Pi conversations.
