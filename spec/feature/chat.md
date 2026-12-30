## Chat

### The app automatically follows the device's dark mode setting.

The app selects the Material color scheme from the system appearance for the main screen, chat, and settings, and Android selects a matching window theme for launch screens and native controls.

### Chat opens from the main screen.

- Open the general conversation from Open chat on the main screen.
- Open a project's conversation and prompt input from its main-screen row.

The main screen exposes these actions after [setup](main-screen.md#chat-and-bots-are-available-after-setup).

### General chat and project chats have a back button and no drawer.

The floating chat header shows a back arrow in a rounded rectangle that returns to the main screen while preserving the conversation and prompt draft, and chats contain no drawer or drawer gesture.

### Chat history with pi-durable is shown in the chat window.

The app opens the selected Pi Durable conversation and displays its snapshots in a scrolling conversation as messages change.

### Chat identifies its conversation by its working folder.

- Use the working folder to open the conversation and keep its draft and attachments with that chat.

Open Chat uses `/workspace`. Project chats use the project folder under `/projects`. The conversation registry uses these paths to look up the active chat. The opening contract is defined in [Chat opening](chat-opening.md).

### Each bot has one active chat.

- Allow only one active chat per bot for manual messages and scheduled runs.
- Allow different bots to have active chats at the same time.
- Automatically connect to that chat when the user opens the bot chat.
- Show scheduled messages and answers when the user opens the app and then the bot chat.
- Preserve the chat when the user leaves it, closes the app, or restarts the app.
- Clear the chat only when a scheduled run starts or the user presses Clear.

Manual chat and scheduled runs in the same working folder use the same registered conversation.
Each scheduled turn waits for existing work, clears the conversation once, and submits its prompt.
Opening the chat restores its saved history without clearing it.

### The chat top bar shows the app's status as an icon on the right without moving the title.

The top bar reserves a fixed space on the right for the ten Braille spinner frames drawn on a fixed dot grid at 80 milliseconds per frame, uses the original thinking-level, summarization, and retry colors, shows a rounded rectangle around active status, hides the icon and rectangle when idle, and keeps status text and retry counts in its accessibility description.

### Bot answers render Markdown formatting correctly.

The chat renders bot text with a selectable Material Markdown renderer that supports headings, emphasis, lists, code, quotes, and tables, and updates as answers stream in.

### Links in bot answers open web URLs in the default system browser.

Markdown links and bare web URLs open in the default system browser via a browsable ACTION_VIEW browser selector intent, while non-web links use ACTION_VIEW for their registered Android app.

### Tool calls use a compact timeline in the message stream.

- Show collapsed tool actions in a timeline.
- Give screenshots and clicks distinct action rows.
- Allow opening arguments, results, screenshots, and click locations from the relevant row.

Device-control results provide screenshot previews and click coordinates. Tool rows retain running, completed, and failed states while preserving the order of conversation content.

### Consecutive tool calls of the same type share an expandable group.

- Group consecutive actions of the same type.
- Keep individual action details accessible inside the group.

Groups preserve action order. Different phone actions, such as screenshots and clicks, remain distinct types.

### Opening the chat starts an associated pi-durable session.

Opening chat binds to the foreground service's selected Pi conversation. The service retains the shared runtime, and switching conversations does not stop other loaded sessions.

### A prompt entered in the chat is passed to its associated pi-durable session.

Tapping Send or pressing Enter writes the entered text and persistent image references as a JSON prompt command to the associated process through standard input. The worker reads attached files into Pi image content blocks.

### Submitted messages appear immediately.

- Show the first submitted message immediately, including while its conversation is starting.
- Keep the submitted text and attachments visible until Pi's history contains the accepted message.

The chat displays the pending submission locally and reconciles it with the worker's accepted message instead of waiting for startup to finish.

### Chat offers offline Android dictation.

- Provide a standard microphone button in the message input.
- Use Android's on-device speech recognition.

The microphone requests audio permission, starts or stops recognition, and inserts recognized text into the draft without sending it. Recognition errors appear in the chat, and unavailable offline languages direct the user to Android's language settings.

### The empty chat explains conversations and bots.

- Invite the user to chat or ask to create a bot with their own rules.
- Explain that a bot can control other apps in hidden or regular mode and run on a schedule.
- Keep the introduction simple and clearly formatted.

The introduction occupies the empty conversation area above the message input.

### Enter on the keyboard sends the prompt.

The keyboard Send action and Enter submit a message with nonblank text or attached images when the chat is ready. Accepted submissions clear the input and attachments, while Shift+Enter inserts a new line.

### The interface uses one configured app name.

App naming follows [Branding](branding.md). Chat components use `BuildConfig.APP_NAME` directly.

### Chat offers a real-time virtual screen preview at 1/8 scale.

- Provide a toggle button in the chat top bar to show or hide a floating preview of the virtual screen.
- Size the preview panel to 1/8 of the screen area while preserving aspect ratio and fitting within the chat viewport.
- Stream virtual display frames in real time onto an embedded hardware-accelerated surface while the preview is open and stop streaming when hidden or leaving chat.
- Show an inactive or disconnected placeholder when no virtual screen frame is active or device control is disconnected.
