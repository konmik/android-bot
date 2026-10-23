# MyBot verification map

Launch with the parent skill, retain `$verify` and `$run`, and pass doctor before driving. Pass the serial assigned by `pick-emulator` to launch with `--serial`. The selected name must contain `personal`. It reports an error when none is available. No emulator is started. The composer must be empty; existing conversation data is preserved. Live chat/search need valid bundled credentials and network access.

- [Chat and input](chat.md): Send, keyboard entry points, two replies, and return to history.
- [Background notification](notification.md): Home, notification tap, Back/reopen, rotation, permission denial, and activity recreation.
- [Tool grouping](tools.md): two real Bash calls collapsed between prompt and answer.
- [Markdown and links](markdown.md): rendered formatting and Android link handling.
- [Web search](search.md): prove a search helper call and open a source URL.
- [Device control](device.md): reach Android debugging setup and inspect connection state.

For every entry point, retain the action and resulting state, plus the named side effects. Record unmet preconditions as failures. A check of one entry point does not cover others. Generated artifacts live under the printed run directory and survive cleanup. Only the journey actually executed is verified; the index is a coverage map, not a pass record.
