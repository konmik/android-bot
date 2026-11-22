# Task name
Clear stale project folder errors when the folder is corrected

## Task description
Stop showing the invalid folder error after the user fixes the folder name in New project.

## Details
Open New project. Enter a project name and the folder name `bug/bash`. Tap Create and confirm the dialog shows "Enter a single folder name." Change the folder to `bug-bash`. The same error remains visible even though tapping Create now succeeds.

Update the validation feedback as the user edits the folder. Keep rejecting invalid paths and duplicate folders.
