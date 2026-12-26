## System-prompt plugin

### Bundled Markdown can replace individual system-prompt sections.

- Provide a Pi extension that replaces prompt sections from supplied Markdown files.
- Leave a section unchanged when its replacement file is absent.
- Bundle the extension with Pi Durable using its extension API.

The prompt-sections package lives under agent/extensions and is installed after Pi's prompt extension. It supports preamble, tools, rules, docs, project_context, skills, and cwd sections. Supplied text is preserved, including an empty replacement. The build renders `{{APP_NAME}}` from the root project name in every bundled Markdown file, including workspace instructions, skills, and prompt sections. Spaces inside the braces are allowed. Unknown variables stop the build. The loader reads the rendered text without runtime substitution.

### The preamble uses the configured app name.

- Use the app name defined by [Branding](branding.md) for the model's identity.
- Describe the app as an Android automation bot with automations set up by the user.
- Explain that the app helps set up and run automations inside the app's bundled Linux environment.
- Briefly explain the app, its Linux paths, bots, and scheduled conversations.
- Describe a scheduled invocation as a separate conversation.
- Do not duplicate the skills list or device-bridge instructions in the preamble.

The bundled preamble distinguishes the Linux root from Android and identifies /workspace, /projects, and /root.

