# Replace prompt sections

Add Markdown files under `agent/extensions/prompt-sections/sections/` to replace Pi's system prompt sections.
Supported names are `preamble.md`, `tools.md`, `rules.md`, `docs.md`, `project_context.md`, `skills.md`, and `cwd.md`.

Each file contains the replacement text without outer section tags.
Missing files leave the original sections unchanged.
An empty file replaces its section with empty content.
Whitespace is preserved.
Unreadable files stop session initialization.

Build the app with `.\gradlew.bat :androidApp:assembleDebug`, install the APK, and restart the chat session.
The build bundles the package and its Markdown files under `/opt/mybot/extensions/prompt-sections/`.
The worker installs the extension after Pi's prompt extension through `openDurable({ extensions })`.
The existing Pi source resolver loads its public Durable imports from the bundled source.

The factory also accepts another directory as a filesystem path or file URL.

```javascript
const promptSections = await createPromptSections(new URL("./prompts/", import.meta.url));
```

The extension uses the section wrappers shown in Pi Durable's [system prompt example](https://github.com/earendil-works/pi/blob/ede2c9b468d8e061c557d16957513715e6d49cd6/packages/durable/test/examples/14-system-prompt.ts).

Prepare the pinned Pi source and dependencies from the repository root, then run the runtime suite. It includes the package tests.

```powershell
.\install.ps1
.\gradlew.bat :androidApp:prepareEnvironment
node --test "tests/runtime/*.test.mjs"
```

To run only the package tests after preparation:

```powershell
node --import ./tests/runtime/support/durable.mjs --test agent/extensions/prompt-sections/test/index.test.mjs
```
