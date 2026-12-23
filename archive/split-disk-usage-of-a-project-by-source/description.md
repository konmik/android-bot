# Task name
Split disk usage of a project by source

## Task description
Split the disk usage of a project by its source (folder, session, images, etc.).

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/gateway/monitor/SystemMonitor.kt`, `projectDisk(folder)` currently walks `files/linux/data/projects/<folder>` and `files/linux/data/sessions/<sessionId>` together and returns a single combined `DiskReading`.
- Inside `files/linux/data/sessions/<sessionId>`, chat image attachments live under `attachments/` (see `ChatImages.kt`), while session transcripts/history and durable session files live in the session directory itself; check whether any other per-project sources (such as subfolder sessions tracked in `sessions/folders.json` or screenshots/images associated with the project) should also be accounted for.
- Replace the single `DiskReading` returned by `DeviceSystemMonitor.projectDisk` with a structured breakdown (similar to `DiskSnapshot` used by `AppInformationScreen`), separating at least project folder, session data, and images/attachments (avoiding double-counting nested directories like `sessions/<sessionId>/attachments`).
- Update `ProjectDetailsViewModel` (`androidApp/src/main/kotlin/com/zoffl/mybot/ui/projectdetails/ProjectDetailsViewModel.kt`), `ProjectDetailsDialog` (`androidApp/src/main/kotlin/com/zoffl/mybot/ui/projectdetails/ProjectDetailsDialog.kt`), and their unit/UI/monitor tests to display the split disk usage breakdown clearly.
