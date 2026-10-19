# Web search

Ask assistant to research a topic using its bundled web-search skill and return a source URL in chat.

## Sub-features

- Discover and invoke the bundled search skill from a chat request.
- Show a collapsed tool row and a sourced answer.
- Open the source through Android's registered browser.

## How to get to it (user POV)

Open the app, ask assistant to search the web, send the request, and read or open a cited source.

## Driving it with ADB

Preconditions: launch and doctor pass, an empty composer, live DeepSeek credentials, search network access, and a browser for opening sources.

- **Search through chat.** Run `python $verify prompt --run $run --text 'Use your web-search skill to search the web for DeepSeek Search API documentation. Reply briefly with one source URL.' --expect 'https?://'`. Require a collapsed Tool row and an answer containing a source URL. Preserve the prompt, Send action, and resulting XML/PNG.
- **Prove actual search.** Read only the current session file containing that unique user request with `adb -s $device shell run-as com.zoffl.mybot cat $sessionPath`, storing output locally inside the run directory. Find the Bash call invoking `search.sh`, its successful tool result, and the assistant's source URL. A model-generated URL without that tool result fails actual search verification. Use `$device` from the run state; list available sessions with `adb -s $device shell run-as com.zoffl.mybot find files/pi/sessions -type f -name '*.jsonl'`.
- **Open source.** Follow the source-link tapping and external activity proof in [Markdown and links](markdown.md).

## Gotchas

- A URL assertion is only a response check; session evidence must prove the real search helper ran successfully.
- `tests/runtime/verify_search.py --agent` exercises a separately spawned RPC agent rather than the app's chat input. Use it only as supplemental runtime evidence.
- Search makes real network calls and writes chat history. There is no dry-run.
- A provider/search error is a failed journey, not permission to substitute canned results.
