## Main screen

### The main screen is the first screen shown when the app starts.

- Open the main screen on a fresh launch.
- Return from chat to the main screen on Android Back.

The main screen owns navigation to settings and conversations.

### Chat and bots are available after setup.

- Allow opening general chat and saved projects.
- Open a project's chat directly when its row is tapped.
- Allow creating projects.
- Block chat startup until the default model is authenticated in Settings.
- Show a model-setup card while no authenticated default is available.
- Require device-control setup before opening chat and projects while ADB is disconnected.
- Show the device-control card from the current connection state, without waiting for a failed command.
- Require a default search engine before opening chats or projects and before creating a project.
- Show the web search setup card while no default search engine is available.

The setup cards open the corresponding settings page.

### Setup guidance follows AOSP design language.

- Use a reusable component for model and device-control setup cards.
- Use the app's AOSP settings design language.
- Explain that device control stays on this phone.

The shared card contains an information icon, heading, explanatory text, detail, and settings action.
