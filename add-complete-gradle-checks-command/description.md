# Task name
Add a complete Gradle checks command

## Task description
Add one Gradle command that runs all automated app checks and tests, including the checks currently missed by running the normal and slow suites. Use the name checkAll. Keep this separate from the verification skill and do not use a PowerShell wrapper. Update wt-merge to require the complete checks before merging into master.

## Details
- Keep check as the normal checks and tests command, and keep individual tasks available for focused runs.
- Make checkAll include all source checks, Android Studio inspections, source-checker tests, runtime tests, app unit tests, normal Android device tests, and slow Android device tests.
- Include debug and release APK builds, debug and release lint, build configuration and task creation checks, and coverage enforcement.
- Use separate Gradle tasks for normal and slow device tests instead of switching their selection based on the requested command name. The aggregate must run both suites.
- Combine coverage from unit tests and both device suites before enforcing the existing 100 percent line and branch requirements. Ensure one device suite does not overwrite the other's coverage.
- Make the aggregate fail when a required check fails or does not complete. Report each required check's result clearly.
- Update wt-merge to require checkAll to pass on the exact final commit before advancing master. If master advances or fixes change the code, repeat the required checks on the resulting commit.
- Keep Git merge handling in wt-merge and automated code checks in Gradle. Leave the separate verification skill independent.
