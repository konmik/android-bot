# Chat and input

Send a message to the bot, read the bot response, continue the same conversation, and return without losing the session.

## Sub-features

- Open Main (once setup cards clear), choose Open chat (or a project row), and reach an idle enabled composer; empty general chat shows capability bullets while an empty project chat shows its folder path and `AGENTS.md` instructions.
- Show the active model and thinking-level subtitle, scheduled-runs banner, and request-error banner in the chat top bar.
- Submit with Send, keyboard Send, Enter, or keypad Enter; ignore blank text-only submissions and restore rejected prompt text/images when the composer is still empty.
- Insert a line break with Shift+Enter.
- Retain replies and the Linux Node host across Home/reopen.
- Animate submitted messages toward the middle while retaining previous history and keeping the submitted turn still while its reply streams.
- Load older history when scrolling upward; on a history error, show the error text and pause auto-paging (no Retry button).
- Attach images (`Pick image` / `Take photo` / `Remove`) and submit image-only or captioned prompts.
- Dictate via offline speech recognition (`Dictate`), steer or stop an active reply (`Steer` / `Stop`), clear an idle conversation (`Clear`, showing `"Clear chat?"` confirmation when history or draft exists), report AI content (`Report AI content` when assistant messages exist -> reason dialog -> `"Report submitted."`), and toggle the `Virtual screen preview` overlay from the top bar.

## How to get to it (user POV)

Open the app from Android's launcher, then choose Open chat. Type into Message, then choose Send or use the keyboard. Press Home and reopen the app to return to the conversation.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and the configured model can answer.

- **Send and continue.** Run `python $verify drive --run $run --feature chat`. The UI harness enters `Reply with only CHAT_` followed by a random token, taps Send, then asks bot to repeat the previous token. Each reply must show the same token when it is reached, and the Linux Node host PID must stay unchanged.
- **Return and report dialog.** The same command presses Home and reopens `.MainActivity`. The latest token reply must remain visible and the Linux Node host PID must match. It then taps `Report AI content`, confirms the `Report AI content` dialog opens, and dismisses it with `Cancel`. Scroll to earlier replies rather than requiring every reply to be visible at once.
- **Proof.** Require exit code zero, `chat-<id>/actions.jsonl`, `result.txt`, `session-proof.json`, `conversation.sqlite`, `process-proof.json`, and before/after XML and PNGs. The unique request and bot reply must exist in the retained SQLite conversation. Inspect a screen recording for movement when checking animation; layout component tests provide additional frame checks.
- **Keyboard paths.** Derive the selected serial from `(Get-Content (Join-Path $run 'state.json') | ConvertFrom-Json).serial`. Focus the current `android.widget.EditText` using its dumped bounds, type `Reply%swith%sonly%sKEYBOARD_OK` with `adb -s $device shell input text`, and press `adb -s $device shell input keyevent KEYCODE_ENTER`. Capture snapshots before typing, before Enter, and after the reply; require one new reply and an empty composer. Repeat with `KEYCODE_NUMPAD_ENTER`. Keyboard Send and Shift+Enter require an IME or hardware keyboard that exposes those actions; record the action and resulting UI with screenshots. The Send-button harness alone does not cover these entries.

## Gotchas

- Existing drafts cause failure and must remain intact.
- The two replies involve live requests and append to real session files.
- Home/reopen retention is a running-session check; it does not prove persistence across force-stop or device reboot.
- `ChatInputTest` covers keyboard behavior as a component, including blank input and Shift+Enter. It does not replace the live user paths. Missing keyboard/IME capability is a failed precondition for those entries.
