# Chat and input

Send a message to assistant, read the assistant response, continue the same conversation, and return without losing the session.

## Sub-features

- Open the launcher chat and reach Ready.
- Submit with Send, keyboard Send, Enter, or keypad Enter.
- Insert a line break with Shift+Enter; ignore blank submissions.
- Retain two replies and the assistant process across Home/reopen.

## How to get to it (user POV)

Open the app from Android's launcher. Type into Message, then choose Send or use the keyboard. Press Home and reopen the app to return to the conversation.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and DeepSeek can answer.

- **Send and continue.** Run `python $verify drive --run $run --feature chat`. The UI harness enters `Reply with only CHAT_` followed by a random token, taps Send, then asks assistant to repeat the previous token. Both replies must show the same token and retain the same assistant PID.
- **Return.** The same command presses Home and reopens `.MainActivity`. Both token replies must remain visible and the assistant PID must match.
- **Proof.** Require exit code zero, `chat/actions.jsonl`, `chat/result.txt`, `chat/session-proof.txt`, `chat/process-proof.json`, and before/after XML and PNGs. The token must exist in a persisted session file.
- **Keyboard paths.** Derive the selected serial from `(Get-Content (Join-Path $run 'state.json') | ConvertFrom-Json).serial`. Focus the current `android.widget.EditText` using its dumped bounds, type `Reply%swith%sonly%sKEYBOARD_OK` with `adb -s $device shell input text`, and press `adb -s $device shell input keyevent KEYCODE_ENTER`. Capture snapshots before typing, before Enter, and after the reply; require one new reply and an empty composer. Repeat with `KEYCODE_NUMPAD_ENTER`. Keyboard Send and Shift+Enter require an IME or hardware keyboard that exposes those actions; record the action and resulting UI with screenshots. The Send-button harness alone does not cover these entries.

## Gotchas

- Existing drafts cause failure and must remain intact.
- The two replies involve live requests and append to real session files.
- Home/reopen retention is a running-session check; it does not prove persistence across force-stop or device reboot.
- `ChatInputTest` covers keyboard behavior as a component, including blank input and Shift+Enter. It does not replace the live user paths. Missing keyboard/IME capability is a failed precondition for those entries.
