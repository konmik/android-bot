## Branding

### Use the app name from a single source.

- Define the app name once.
- Derive app branding and bundled Markdown from that definition.

`rootProject.name` defines the app name. Gradle generates the Android label resource and `BuildConfig.APP_NAME` from it. Kotlin uses the constant directly, and the runtime receives it through `APP_NAME`. The build renders `{{APP_NAME}}` in bundled Markdown before packaging.
