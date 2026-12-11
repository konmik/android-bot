## App information

### App information shows version and resource usage.

- Show app version, RAM, and disk usage.
- Use the same settings components and design language as the other settings screens.

The screen has App, RAM, and Disk usage sections.

### RAM usage is split into App, Runtime, and Other.

- Show the three readings separately.
- Keep each process in only one total.

App measures the current Android app process. Runtime measures the shared Pi Node process, including its worker threads. Other totals remaining app-owned processes such as PRoot, shells, and commands. Readings use resident memory from /proc, displayed in MiB with one decimal place.

### RAM readings refresh while App information is visible.

- Sample on opening and every two seconds while resumed.
- Distinguish stopped processes from unavailable readings.
- Stop sampling when the screen is left or the app pauses.

The collector uses the app UID and Pi process arguments to identify processes. Missing runtime processes show Stopped; failed readings show Unavailable.

### Disk usage is split into Bots, Runtime, Sandbox, and Other.

- Show bot storage separately from Runtime and other app storage.
- Split Runtime and Sandbox into separate entries.
- Do not count storage in more than one entry.

Bots includes conversations, attachments, project files, and the default workspace. Runtime includes its private settings and the runtime and app code inside installed environments. Sandbox contains the rest of those Linux environments. Other contains remaining app data, caches, APKs, and native libraries. The collector measures allocated blocks without following symbolic links or counting a hard-linked inode twice.
