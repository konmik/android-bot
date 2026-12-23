# Task name
Configure Firebase and add metrics and Crashlytics

## Task description
Configure Firebase in the project and add metrics and Crashlytics.

## Details
- Application module is `:androidApp` (`com.zoffl.mybot`, with optional `verificationApplicationId` Gradle property override).
- No Firebase, Google Services, Analytics, or Crashlytics plugins, dependencies, or `google-services.json` are currently configured in `build.gradle.kts`, `androidApp/build.gradle.kts`, or `gradle/libs.versions.toml`.
- Add the Firebase BOM, Firebase Analytics (for metrics), and Firebase Crashlytics SDKs and Gradle plugins (`com.google.gms.google-services` and `com.google.firebase.crashlytics`) via the version catalog.
- Configure `google-services.json` handling so builds and tests (including debug, unit tests, and verification application IDs) continue to work cleanly.
- Wire up Crashlytics crash/non-fatal reporting and core app metrics/analytics tracking cleanly through DI without violating Android architecture rules or leaking sensitive user data.
