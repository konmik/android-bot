# App verification map

Launch with the parent skill, retain `$verify` and `$run`, and pass doctor before driving. Pass the serial assigned by `pick-emulator` to launch with `--serial`. The selected name must contain `personal`. Open chat requires completed app setup, including permissions and web search. The composer must be empty. Live chat and search require working credentials and network access.

- [Chat and input](chat.md): Send, keyboard entry points, two replies, composer controls, and return to history.
- [Background notification](notification.md): Home, notification tap, double-Back/reopen, rotation, revoked permission on Main, and activity recreation.
- [Tool grouping](tools.md): two real Bash calls grouped as `Run commands` with count `2`, expandable details, and hidden raw output when collapsed.
- [Markdown and links](markdown.md): rendered formatting and Android link handling.
- [Web search](search.md): prove a `search.mjs` helper call and open a source URL.
- [Device control](device.md): reach Settings -> Device control -> Android debugging, inspect status and virtual screen toggle, and return.
- [Settings and telemetry](settings.md): verify Settings home layout (`Providers and models`, `System`), `Analytics and crash reports` toggle persistence, and `App information`.

For every entry point, retain the action and resulting state, plus the named side effects. Record unmet preconditions as failures. A check of one entry point does not cover others. Generated artifacts live under the printed run directory and survive cleanup. Only the journey actually executed is verified; the index is a coverage map, not a pass record.
