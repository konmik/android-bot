## Backup

### Settings allows selection of the backup server, port, folder, username, and password.

- Use SFTP server, port, folder, username, and masked password fields.

The connection screen saves its configuration independently of provider authentication.

### Backup settings persist independently of provider credentials.

The app validates the connection fields and atomically saves them in private storage excluded from Android backup and device transfer.

### Cancel and Back discard unsaved backup settings.

The screen reloads the saved connection when opened and keeps unsaved credentials out of activity state.

### Invalid connection settings do not replace the saved connection.

The app requires a host, username, password, absolute folder, and a port from 1 to 65535, then preserves the draft with a generic error if saving fails.

### Settings provides one backup action for conversations and projects.

- Back up conversations and projects together in one action.
- Reject backup while bot work is running.

The session coordinator rejects backup while any loaded project session is starting, responding, or has background work or a queued prompt. It also rejects backup until closing workers finish. It checks every session under its action lock, including projects that are not selected.

### Backup uploads conversation session information and projects to the saved SFTP folder.

The app uploads a uniquely named ZIP containing conversation session files and image attachments, project metadata and session IDs, project files, and the default chat workspace using the saved connection.

### Backup keeps the source files consistent and reports completion or failure.

The session coordinator blocks prompts and project changes during backup, the screen disables controls during the upload, and success appears only after the remote temporary file becomes the final archive.

### Backup keeps the action label unchanged during the upload.

The Back up now action stays visible and disabled while separate text reports progress.

### Backup excludes app credentials and runtime files.

The archive reads files/linux/data, keeps the sessions/, projects/, and workspace/ folders plus project metadata, snapshots SQLite databases, excludes credentials and runtime files, and rejects symbolic links.
