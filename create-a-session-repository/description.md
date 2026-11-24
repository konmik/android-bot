# Task name
Create a session repository

## Task description
Create a session repository for the rewrite that connects to or restores a session based on its working directory. Each folder can have one session. Store sessions in a map keyed by working directory (`cwd`), with a stateful session as each value.

## Details
Reuse the same stateful session for repeated requests for a folder. Coordinate concurrent requests so they cannot connect or restore two sessions for the same folder. Keep each session's state in a single read-only StateFlow and use Pi's public APIs to connect or restore it.
