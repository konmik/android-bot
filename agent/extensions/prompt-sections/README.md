# Replace prompt sections

Add Markdown files under `agent/extensions/prompt-sections/sections/` to replace Pi's system prompt sections.
Supported names are `preamble.md`, `tools.md`, `rules.md`, `docs.md`, `project_context.md`, `skills.md`, and `cwd.md`.

Each file contains the replacement text without outer section tags.
Missing files leave the original sections unchanged.
An empty file replaces its section with empty content.
Whitespace is preserved.
Unreadable files stop session initialization.

The build renders variables in all bundled Markdown, including workspace instructions, skills, and prompt sections. Put a variable name between double braces, with optional spaces. The available variable is `APP_NAME`, which comes from the root project name. Unknown variables stop the build. The runtime reads the rendered text without substituting variables.

Build the app with `.\gradlew.bat :androidApp:assembleDebug`, install the APK, and restart the chat session.
The build bundles the package and its Markdown files under `/opt/com.zoffl.android.bot/extensions/prompt-sections/`.
The worker installs the extension after Pi's prompt extension through `openDurable({ extensions })`.
The existing Pi source resolver loads its public Durable imports from the bundled source.

The factory also accepts another directory as a filesystem path or file URL.

```javascript
const promptSections = await createPromptSections(new URL("./prompts/", import.meta.url));
```

The extension uses the section wrappers shown in Pi Durable's [system prompt example](https://github.com/earendil-works/pi/blob/ede2c9b468d8e061c557d16957513715e6d49cd6/packages/durable/test/examples/14-system-prompt.ts).
