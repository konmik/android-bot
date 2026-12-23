# Task name
Vertically align elements in working status in chat

## Task description
Vertically align the elements in the working status indicator in the chat screen.

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/ChatPromptComposer.kt`, the bottom action row renders the working status inside a `Row` with `verticalAlignment = Alignment.CenterVertically` containing `PiStatus(..., modifier = Modifier.size(20.dp).clearAndSetSemantics {}, ...)` and a `Text` styled with `MaterialTheme.typography.labelSmall`.
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/PiStatus.kt`, the `Canvas` applies `.size(24.dp)` after `modifier`, but draws the 6-dot braille spinner using hardcoded `24.dp`-based coordinates (`Offset((9 + dot / 3 * 6).dp.toPx(), (6 + dot % 3 * 6).dp.toPx())`, centered at `(12.dp, 12.dp)`). When constrained to `20.dp` by `ChatPromptComposer`, the dots are shifted down and right relative to the `20.dp` box center (`10.dp, 10.dp`), misaligning the spinner vertically with the adjacent status text.
- Center the drawn spinner dots relative to the actual canvas `size` (or align the spinner and text bounds/spacing consistently) and verify visual vertical alignment across the status elements in `ChatPromptComposer` and `PiStatus` (including `PiStatusTest`).
