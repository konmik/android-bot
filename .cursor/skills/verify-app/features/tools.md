# Tool grouping

The app shows consecutive tool calls as a collapsible `ToolTimeline` group between the user's request and the bot's answer, with raw results hidden while collapsed and inspectable when expanded.

## Sub-features

- Two consecutive Bash calls collapse into a `Run commands` header with count badge `2` and status `Done` (a single Bash call shows `Run command`).
- Raw outputs, arguments, and empty bot bubbles stay hidden while collapsed.
- Tapping `Run commands` expands individual step rows (`printf HIDDEN_FIRST`, `printf HIDDEN_SECOND`); tapping a step expands `Arguments` and `Output`.
- Grouping remains after leaving and returning to chat.

## How to get to it (user POV)

Open the app, ask the bot to perform two Bash calls, send the message, and read the grouped `Run commands` row. Tap it to inspect each command and its `Arguments` and `Output`, collapse it again, then press Home and reopen to inspect it.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and live model/Bash execution works.

- **Request tools.** Run `python $verify drive --run $run --feature tools`. The UI harness asks for exactly two Bash calls, `printf HIDDEN_FIRST` and `printf HIDDEN_SECOND`, followed by a unique reply token.
- **Observe grouping and expansion.** Require `Run commands`, count `2`, and `Done` between the prompt and token, with no `Run command`, `Arguments`, `Output`, `HIDDEN_FIRST`, or `HIDDEN_SECOND` nodes visible while collapsed. Tap `Run commands` to confirm both command rows appear, tap `printf HIDDEN_FIRST` to confirm `Arguments`, `Output`, and `HIDDEN_FIRST` appear, then collapse again.
- **Return.** The command backgrounds and reopens the app; `Run commands`, `2`, and the token must remain, with the same bot runtime.
- **Proof.** Retain `tools-<id>/actions.jsonl`, `result.txt`, `process-proof.json`, `session-proof.json`, `conversation.sqlite`, XML, and PNGs (including `tools-expanded` and `tools-step-detail`). The helper checks the matching SQLite request for two Bash calls and their successful tool results. Visible grouping alone does not prove shell side effects.

## Gotchas

- The configured model must actually make two calls. A different model decision fails this journey; do not reduce the expected counter.
- `HIDDEN_FIRST` appears inside the user's prompt. The harness excludes the prompt text when checking collapsed output visibility.
- These `printf` commands write no workspace files. File-editing tool journeys need their own file-state proof.
