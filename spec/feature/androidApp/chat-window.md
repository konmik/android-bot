## Chat window

### The message composer sits at the bottom of the chat.

- Reserve enough bottom spacing to show the latest message above the input.
- Keep the latest message above the input when the keyboard or input height changes, including while an answer streams.

The history runs behind the composer. Bottom content padding uses the measured composer height so the last message can scroll fully into view.

### Chat opens at the latest message and keeps the reading position fixed while an answer streams.

- Open at the latest message without showing intermediate history or jumping after opening.
- Keep the reading position fixed while answer text grows.
- When the reply finishes, animate the scroll if needed to show the full reply or the end of a reply that is too long to fit.
- Reveal the completed reply even if the user has scrolled within that reply.
- Preserve the reading position if the user has scrolled away to read earlier messages.
- Preserve the reading position when older messages load or the keyboard changes while reading history.
- Animate scrolling to each newly submitted message instead of jumping.
- Place the submitted message around the middle of the usable screen so part of the previous message remains visible.
- Reserve space for the submitted turn's answer.
- Let streaming text fill the reserved space without repeatedly scrolling the conversation.
- Keep the reserved space when the answer finishes.

The list groups each user message with its images and following answer and tool rows under a stable turn key. The submitted turn reserves a viewport of space and animates once to its middle-screen position. Opening an existing conversation settles at its latest content after Markdown measurement. Input resizing keeps the tail above the input when already at the bottom, while stable turn keys preserve history being read.

### The top bar floats over the conversation without a solid background.

The chat extends history behind the status bar, measures the top bar with the status bar inset, and draws its controls over the messages.

### Back, New, and active status appear in rounded rectangles matching the message input.

Each control uses the input's surface color, 8 dp corners, and 2 dp shadow, while idle status keeps its space without a visible rectangle.

### A continuous fade dims messages beneath the top bar and status bar while the title remains plain text.

The top bar uses the page background color at 90 percent opacity, 75 percent at 40 percent of the fade, and zero at its end, 44 dp below the controls.
