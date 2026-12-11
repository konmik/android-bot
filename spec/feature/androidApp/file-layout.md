## File layout

### Pi working files are in a separate folder.

The app stores provider credentials in files/pi/agent, Pi Durable conversations in files/linux/data/sessions, and replaceable runtime files in versioned environment directories.

### Tools are in a separate folder.

The Linux filesystem contains Node and Bash, while Android's native library directory contains PRoot and its required native libraries.

### The default chat workspace is in a separate folder.

- Keep a source default-workspace folder under agent.
- Supply AGENTS.md explaining the general conversation's context.

The app binds files/linux/data/workspace to /workspace inside PRoot for the default chat. Workspace initialization supplies the bundled instructions there. They explain shared files, registered bots, and scheduled conversations.

### Projects are under a dedicated projects folder.

The app binds files/linux/data/projects to /projects inside PRoot and gives each project its own subfolder.
