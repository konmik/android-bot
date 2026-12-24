# Task name
Setup LeakCanary

## Task description
Set up LeakCanary in the project.

## Details
- Application module is `:androidApp`, and LeakCanary is not currently configured in `gradle/libs.versions.toml` or `androidApp/build.gradle.kts`.
- Add the LeakCanary dependency via the version catalog using `debugImplementation` so it is only included in debug builds and never ships in release builds.
- Verify debug builds, unit tests, and Android instrumentation tests work cleanly with LeakCanary enabled.
