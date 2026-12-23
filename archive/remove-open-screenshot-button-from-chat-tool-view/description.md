# Task name
Remove Open screenshot button from chat tool view

## Task description
Remove the "Open screenshot" button from the chat tool view.

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/ToolTimeline.kt`, `ToolStepRow` currently renders an `AppOutlinedButton` for `step.preview` with `"View click"` when `step.header.kind == ToolStepKind.Click` and `"Open screenshot"` otherwise, followed by the clickable screenshot thumbnail (`step.header.thumbnail`).
- Remove the `"Open screenshot"` button while keeping the clickable screenshot thumbnail and the `"View click"` button for click steps (and clean up `ToolStepState.preview` in `ChatTimelineState.kt` if it is only needed for click steps).
- Update `ToolTimelineTest` and `ToolTimelineDetailsTest` under `androidApp/src/androidTest/kotlin/com/zoffl/mybot/` to match (opening screenshot preview via the thumbnail instead of the removed button, and removing obsolete `"Open screenshot"` assertions).
