# Tool grouping

MyBot shows consecutive tool calls as a compact Tool counter between the user's request and the assistant's answer, with raw results hidden.

## Sub-features

- Two Bash calls show Tool [2].
- Raw results and empty assistant bubbles stay hidden.
- Grouping remains after leaving and returning to chat.

## How to get to it (user POV)

Open the app, ask assistant to perform two Bash calls, send the message, and read the grouped tool row. Press Home and reopen to inspect it again.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and live DeepSeek/Bash execution works.

- **Request tools.** Run `python $verify drive --run $run --feature tools`. The UI harness asks for exactly two Bash calls, `printf HIDDEN_FIRST` and `printf HIDDEN_SECOND`, followed by a unique reply token.
- **Observe grouping.** Require Tool [2] between the prompt and token, no separate Tool label, no raw result nodes, and no empty assistant bubble.
- **Return.** The command backgrounds and reopens the app; the group and token must remain, with the same assistant process.
- **Proof.** Retain `tools-<id>/actions.jsonl`, `result.txt`, `process-proof.json`, `session-proof.json`, `conversation.sqlite`, XML, and PNGs. The helper checks the matching SQLite request for two Bash calls and their successful tool results. Visible grouping alone does not prove shell side effects.

## Gotchas

- DeepSeek must actually make two calls. A different model decision fails this journey; do not reduce the expected counter.
- HIDDEN_FIRST appears inside the user's prompt. The harness checks for a separate result node, not absence of the substring everywhere.
- These printf commands write no workspace files. File-editing tool journeys need their own file-state proof.
