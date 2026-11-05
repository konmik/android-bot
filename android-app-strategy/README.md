# Android App Strategy

The [component graph architecture](architecture/component-graph.md) defines ViewModel and service roots, [component registries](architecture/component-registries.md), stateful components, external gateways, and state composition.
## Use in an Android app

Copy this folder into the repository root. Use Python 3.11 or newer, an Android application module, the Kotlin Android compiler, Koin, Compose, and Gradle with JaCoCo.

Create `android-app-strategy.json` at the repository root. Bind the checks to the application's symbols and module.

```json
{
  "namespace": "org.example.app",
  "uiPackage": "org.example.app.ui",
  "resultType": "org.example.app.result.Result",
  "atomicWriter": "org.example.app.storage.writeAtomically",
  "componentFactory": "org.example.app.di.AndroidComponentFactory",
  "module": ":app",
  "coveragePackage": "org/example/app/**",
  "additionalCoverage": []
}
```

Apply the settings script after `pluginManagement` in `settings.gradle.kts`.

```kotlin
apply(from = file("android-app-strategy/gradle/settings.gradle"))
```

Apply the quality script in the root build after applying JaCoCo and setting its version.

```kotlin
apply(from = rootProject.file("android-app-strategy/gradle/quality.gradle"))
```

Apply the Android script in the application build after applying the Android and Kotlin plugins.

```kotlin
apply(from = rootProject.file("android-app-strategy/gradle/android.gradle"))
```

Link `rules.md` from the repository's agent instructions. Keep application behavior, dependencies, device selection, and runtime packaging in the application repository.

## Run checks and tests

Run commands from the consuming repository root. Each Python check also accepts `--root` to select another repository.

```powershell
.\gradlew.bat check
```

`check` runs every source check, inspections, checker tests, the application module's lint and local tests, and normal Android device tests. The application repository can attach its own checks to this task. Normal device tests exclude `LargeTest`. `verifySlow` runs that group only when explicitly requested. `verify` runs checks and inspections, not the test suites.

## Inspections

The inspection runner uses Windows with Hyper-V and Android Studio build `262.10968.63.2623.16689957`. Set `ANDROID_STUDIO_HOME` or pass `--studio` to select the installation. Its pinned container image and Qodana profile live in `inspections/`.

The check downloads Podman `6.1.4`, verifies its pinned SHA-256 checksum, and caches it under `.qodana/tools`. Pass `--podman` to use an installed Podman 6 or newer executable. The check reuses the rootless `qodana` connection, creates its VM when absent, and starts it when stopped. Normal checks run without administrator approval and keep the default Podman connection unchanged.

Run the host setup once from an administrator PowerShell to configure Hyper-V permissions. Sign out and sign back in after setup to activate the new group membership.

```powershell
python android-app-strategy/checks/check_inspections.py --root . --setup-host
```

Run the inspection check directly or through Gradle `check`, `checkInspections`, or `verify`.

```powershell
python android-app-strategy/checks/check_inspections.py --root .
```

## Coverage

`appCoverageReport` runs local and normal device tests and combines their JaCoCo results. `appCoverageReportFromResults` reads existing completed results. `appCoverageVerification` requires 95 percent line coverage and 85 percent branch coverage. `coveragePackage` selects application classes. `additionalCoverage` selects extra coverage files produced by application-specific test processes.

The source checks scan Kotlin sources under `*/src/`. Composition also checks Java sources. The settings script supplies Kotlin code style and AndroidX defaults while preserving explicit project properties.

`checkStateFlows` checks production classes, objects, and interfaces that publish observable or mutable state. It requires one read-only StateFlow with an immutable project class or sealed state type. ViewModels must publish state. Import aliases, typealiases, inherited contracts, forwarded properties, and inferred flow builders are resolved. Declare the StateFlow type explicitly when its payload comes from a factory whose return type cannot be inferred by the source check.

Published state cannot contain mutable project properties, mutable collections, arrays, coroutine handles, or nested observable state. Private implementation records and command-only IO adapters do not need empty state flows. Resource operations and command results remain methods.
