# Task name
Redesign stop button

## Task description
Redesign the stop button.

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/ChatTopBar.kt`, `ChatTopBarActions` renders the stop action when `state.showStop` is true using `ChatTopBarButton` (`40.dp` `OutlinedIconButton` with `RoundedCornerShape(8.dp)`, `errorContainer` background, and `buttonFrameBorder(enabled)`) containing `R.drawable.ic_chat_stop` (a 10x10 square inside a 24dp vector) with content description `R.string.device_control_stop`.
- When idle, the same top bar slot renders the clear chat button (`R.drawable.ic_chat_clear`).
