## Agent environment

### The agent runs inside PRoot.

The app installs its packaged Linux filesystem into private storage and starts Linux Node.js through the bundled PRoot executable.

### The agent is Pi Durable.

One Linux Node.js process runs the pinned Pi Durable source through a JSON command and event adapter. Each loaded conversation uses an isolated worker thread with its own session directory and device-control owner.

### Runtime dependencies are acquired separately from generated app assets.

- Acquire dependencies through the repository install command.
- Keep acquisition scripts under scripts/install.
- Use the Pi checkout under C:/external and published Android binaries for PRoot and its libraries.
- Keep downloaded and prepared dependencies separate from generated APK assets.

The installer prepares pinned sources, binary downloads, the model catalog, and JavaScript dependencies under build/dependencies. Gradle assembles runtime assets under androidApp/build/generated/environment.

### The bundled environment includes the commands needed for normal agent work with files and text.

The build adds a pinned Debian tool layer to the packaged Linux filesystem, including required libraries, package records, and trusted HTTPS certificates for Git.

- Shell and paths: `bash`, `sh`, `pwd`, `env`, `printenv`, `dirname`, `basename`, `realpath`, `readlink`.
- Files and directories: `ls`, `find`, `xargs`, `mkdir`, `rmdir`, `cp`, `mv`, `rm`, `touch`, `ln`, `stat`, `file`, `chmod`, `mktemp`, `du`, `df`.
- Text and search: `cat`, `head`, `tail`, `sed`, `awk`, `grep`, `rg`, `sort`, `uniq`, `cut`, `paste`, `tr`, `wc`, `tee`, `printf`, `nl`, `expand`, `unexpand`, `split`, `join`, `comm`.
- Changes and structured data: `diff`, `cmp`, `patch`, `jq`, `git`, `node`.
- Archives: `tar`, `gzip`, `gunzip`, `zip`, `unzip`.
- Script utilities: `date`, `sleep`, `timeout`, `sha256sum`, `base64`, `test`, `true`, `false`.

Bash also provides `cd`, `command`, `read`, `export`, and `set`. These commands are available before the agent installs anything or accesses the network.
