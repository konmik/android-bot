# Markdown and links

Assistant answers render headings, lists, emphasis, code, and tables. Links open the registered Android app. User messages remain literal.

## Sub-features

- Render formatted answers as they stream.
- Render table cells and selectable code.
- Open Markdown links and bare URLs through Android.
- Follow device light/dark appearance.

## How to get to it (user POV)

Ask assistant for a formatted answer in chat, read it, and tap a link in the answer. Change Android's appearance setting and return to the app to see its theme.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, DeepSeek can answer, and a browser/link handler is installed.

- **Request formatting.** Run `python $verify prompt --run $run --text 'Write a Markdown heading VerificationHeading and a table with Name Value and Result 42 and a link labeled Website to https://example.com' --expect '(?m)^VerificationHeading$'`. Inspect prompt-after.xml and PNG for a rendered heading, table cells, and Website. The heading assertion alone does not prove the remaining formatting.
- **Open link.** Set `$device = (Get-Content (Join-Path $run 'state.json') | ConvertFrom-Json).serial`. From the current XML, resolve the Website node and its bounds. Run `adb -s $device shell input tap $x $y` at that node's center and `adb -s $device shell dumpsys activity activities`. Require a registered browser/chooser to become resumed; capture `python $verify snapshot --run $run` and retain the tap command and activity output in the run directory. Press `adb -s $device shell input keyevent KEYCODE_BACK` to return.
- **Other links and appearance.** Ask for a bare `https://example.org/plain` URL and repeat the link path. For telephone/email/custom links, require a registered handler and inspect its resulting activity. For appearance, switch Android's system theme through Settings and capture the returned chat in each appearance, restoring the original setting.
- **Proof.** Keep typed prompt, Send action, resulting formatting, resolved link node, tap action, and external resumed activity. Component checks in `ChatMarkdownTest` can supplement visual evidence for spans, streaming, and intent dispatch.

## Gotchas

- A real model may omit requested formatting. Report the unmet response precondition; do not claim table/link coverage from a heading.
- Accessibility text alone does not prove typography or table layout; inspect the PNG.
- A visible URL alone does not prove Android opened it.
- Missing browser, phone, email, or custom-scheme handlers fail the corresponding entry's precondition. Never install handlers or clear app state to hide that failure.
