# Markdown and links

Bot answers render headings, lists, emphasis, code, and tables. Web links (`http`/`https`) open in the default system browser, while non-web links open the registered Android app. User messages remain literal.

## Sub-features

- Render formatted answers as they stream.
- Render table cells and selectable code.
- Open Markdown web links and bare `http`/`https` URLs in the default system browser via `CATEGORY_BROWSABLE` selector, and non-web URIs (`tel:`, `mailto:`, custom schemes) in registered Android apps.
- Show distinct failure banners when launch fails (`Could not open the browser.` for web links vs `Could not open the link.` for non-web links).
- Follow device light/dark appearance.

## How to get to it (user POV)

Ask the bot for a formatted answer in chat, read it, and tap a link in the answer. Change Android's appearance setting and return to the app to see its theme.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, the configured model can answer, and a browser/link handler is installed.

- **Request formatting and open a link.** Run `python $verify drive --run $run --feature markdown`. Inspect the resulting PNG for the unique rendered heading, table, bold word, and code block. The helper requires the table labels outside the user prompt bubble and a standalone Website link in its own final paragraph, taps the Website link, captures the resolved default browser and external resumed activity, and returns to chat.
- **Proof.** Retain the unique `markdown-<id>/` directory, including the prompt action, XML/PNGs, Website activity dump, and matching SQLite conversation. Inspect the image; token matching alone does not prove typography or table layout.
- **Other links and appearance.** Ask for a bare `https://example.org/plain` URL alone in its own paragraph and repeat the link path. For telephone/email/custom links, require a registered handler and inspect its resulting activity. For appearance, switch Android's system theme (`cmd uimode night yes` / `no`) and capture the returned chat in each appearance, restoring the original setting.
- **Component checks.** `ChatMarkdownTest` can supplement visual evidence for spans, streaming, and intent dispatch.

## Gotchas

- Markdown links render as URL spans inside a merged paragraph text node rather than separate accessibility nodes. Exact-text link tapping only matches when the link is the sole content of its paragraph with no extra words or punctuation.
- A real model may omit requested formatting. Report the unmet response precondition; do not claim table/link coverage from a heading.
- Accessibility text alone does not prove typography or table layout; inspect the PNG.
- A visible URL alone does not prove Android opened it.
- Missing browser, phone, email, or custom-scheme handlers fail the corresponding entry's precondition. Never install handlers or clear app state to hide that failure.
