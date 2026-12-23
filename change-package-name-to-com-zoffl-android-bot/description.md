# Task name
Change package name to com.zoffl.android.bot

## Task description
Change the package name to `com.zoffl.android.bot`.

## Details
- Current package name and application ID is `com.zoffl.mybot`.
- Update Gradle configuration:
  - `androidApp/build.gradle.kts` (`namespace`, default `applicationId`, `org.robolectric.packagesToNotAcquire`, and `SlowTest` tag)
  - `build.gradle.kts` (Jacoco `includes`)
- Move source directories and update package declarations, imports, manifests, resources, and test configs across `androidApp/src/{main,test,androidTest,testSupport}` (including `AndroidManifest.xml`, `robolectric.properties`, and any authorities/actions/intents referencing `com.zoffl.mybot`).
- Update tooling, scripts, and skills referencing `com.zoffl.mybot` or `com/zoffl/mybot`:
  - `android-tooling.json` and `android-tooling/tests/*`
  - `scripts/benchmark/startup.py`, `scripts/checks/test_crap.py`, `scripts/verification/*`
  - `agent/.agents/skills/device-control/SKILL.md`
  - `.agents/skills/*` and `.cursor/skills/*` (only if appropriate; check instruction-editing constraints before touching instruction files)
- Run a full search across the repository after renaming to ensure no stale `com.zoffl.mybot` or `com/zoffl/mybot` references remain, and verify with the full test and check suite.
