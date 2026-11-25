# Task name
Centralize rewrite timeouts

## Task description
Create `constants.gradle` as the centralized catalogue for rewrite timeout constants. Move the existing rewrite timeout constants into it. Add a comment stating that only timeout constants belong in this file and that they may be added only when the user explicitly asks. Update AGENTS.md to require that all rewrite timeouts be registered in constants.gradle.

## Details
The rewrite currently shares one 15-second timeout between waiting for Pi host readiness and waiting for a session state reply. Keep the existing duration and behavior for both waits, with the value defined in `constants.gradle`.
