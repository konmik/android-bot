This is an Android app built with Kotlin and Compose.

https://github.com/user-attachments/assets/446fa167-6322-45d9-80eb-b1bf2fff3da8

### Install runtime dependencies

Install Git, Python 3.12 or newer, Node.js 22.19 or newer, pnpm 12.15.0. Run from the repository root:

```powershell
.\install.ps1
```

The installer uses the pinned Pi revision from `C:\external\pi`, cloning the repository there if it is missing. Use `-PiSource <directory>` to select another checkout. Pi runs from its TypeScript sources.

Published Android packages provide PRoot and its libraries. The installer downloads the pinned Node.js Linux image and Debian file-tool packages. It installs JavaScript dependencies from the tracked pnpm lockfile. Downloads and the acquisition receipt stay under `build/dependencies`. Gradle assembles runtime assets under `androidApp/build/generated/environment`.

The app uses the pinned model catalog. Before building a debug APK, set `MODEL_API_DEV_KEY` in the ignored root `.env` file.

### Running the app

Use the run configurations provided by the run widget in your IDE's toolbar. You can also use these commands and options:

- Android app: `./gradlew :androidApp:assembleDebug`

### Running tests

Use the run button in your IDE's editor gutter, or run tests using Gradle tasks:

- Local tests: `./gradlew :androidApp:testDebugUnitTest`
- Android device tests: `./gradlew :androidApp:connectedDebugAndroidTest`

Run the runtime tests from the repository root:

```powershell
node --test "tests/runtime/*.test.mjs"
```

### Release

- `scripts/release/prepare_github_release.py`: Prepares GitHub releases.
