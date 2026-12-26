## Projects

### The user can create projects.

Project creation is available after [setup](main-screen.md#chat-and-bots-are-available-after-setup).

### Creating a project asks for its name and folder name.

The dialog saves the project name and creates its folder inside the app's private projects directory, rejecting blank names, invalid folder names, and folders already assigned to another project.

### A project's folder identifies the project.

- Use the folder to select, open, and delete a project.
- Use the same folder reference if a project is recreated there.

### Selecting a project opens its active chat.

- Connect to the project's existing chat, including its scheduled runs.
- Create a chat only when the project has none.
- Preserve history when opening or reopening the project.

Tapping a project opens the chat for its working folder with a back button. Other project agents keep running. An unloaded session restores its saved history.

### Each project has a saved session ID that Pi uses when opening the project.

The app persists each project's session ID and the selected project in Android preferences, uses the ID for the Pi Durable session directory, and restores the selected project when the service starts.

### Chat is in project mode when a project is selected.

The chat header shows the project name, a Project mode label, and a Clear button.

### Clear resets the current project's chat.

- Clear the current chat when the user presses Clear.
- Keep the project's saved conversation ID.
- Preserve project files and other projects' chats.

Clear resets the selected Pi Durable conversation through its public command API and clears its prompt draft.

### Each project's sessions run in that project's folder.

The app starts the Pi Durable session in the selected project's folder under /projects inside PRoot.

### Agents can create and delete projects.

- The projects command lists, creates, and deletes projects through the private Android bridge.
- Agent creation preserves the selected chat and leaves the new project's session unopened.
- Deletion closes the project's session and removes its app record and folder.

The bundled control-bot skill uses these commands to configure bots before their first session starts.
