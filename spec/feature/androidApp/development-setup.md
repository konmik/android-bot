## Development setup

### Worktree setup reuses dependencies and local configuration.

- Link installed dependencies, local.properties, and .env from the main checkout into a new worktree.
- Fail setup when the expected main-checkout dependencies are missing.
- Remove only those links on cleanup.
- Keep the project environment configuration in the main checkout.

The Codex environment invokes scripts/codex/worktree.py for setup and cleanup. On Windows, build/dependencies uses a junction and the two configuration files use hard links. Cleanup validates link ownership before removing a link.

### Release builds use a persistent signing key.

- Store the release signing key in C:/g/_p/MyPrivateBot/.
- Sign the release APK and install it on the connected Pixel when requested.

The release key is a password-protected PKCS12 keystore kept outside the repository, with its password stored alongside it. The release APK is aligned before signing and its signature is verified before installation.
