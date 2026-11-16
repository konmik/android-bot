---
name: sqlite
description: Create, change, or verify bot SQLite helpers.
---

# SQLite

Reuse the bot's existing database and helper. When structured storage is needed, create a bot-specific helper in its working directory and use that helper for routine database access.

## Database helper

Expose domain operations through the helper, including current-data queries, history with changed fields, and restoration. Accept an explicit persistent database path. Only initialization creates a database; other commands fail if it is missing.

## Append-only records

- Use positive integer record IDs and integer revisions. Allocate both inside a write transaction, counting deleted records when allocating IDs.
- Store a complete record in every revision. Partial corrections copy unspecified fields from the latest revision. Add a creation timestamp for each revision, separate from domain dates. Order versions by revision, not timestamp.
- Insert corrections and deleted markers as new revisions. Restoration copies a chosen source record, including its deletion marker, at the current revision plus one. Support undoing an active record's correction directly, without deleting it first. Reject missing source revisions and corrections to deleted records. Preserve existing rows and schema; duplicate revisions fail rather than replace history.
- Every mutation interface, including CLI commands, requires the caller's expected current revision for corrections, deletions, and restorations. Check it and append inside the same write transaction. Reject stale or missing targets. Fetching the latest revision on the caller's behalf defeats this check. A guarded INSERT that inserts zero rows is a failure, not success.
- Query a view that selects the latest revision before filtering deleted records. Return history in revision order, including deleted versions and domain-field comparisons with the preceding revision.
- Bind SQL parameters, reject non-finite numeric input before writing, and commit related changes together.

Read [the SQL example](references/append-only.sql) when creating a schema. Its guarded INSERT SELECT statements require a one-row result. Run seed data only on a disposable database and adapt the meal fields to the bot.

## Verification after changes

Create a separate verification script that drives every public helper command against disposable, file-backed SQLite databases.

- Cover empty initialization and, when present, a disposable copy of existing data made with SQLite's backup API from a read-only source.
- Check the target path, schema, and a usable read before driving an initialized database and after unexpected failures.
- Assert returned values, exit codes, and complete persisted records through an independent read-only connection. Cover every public command's success and failure paths, known units and totals, non-finite input, partial corrections, duplicate revisions, stale and missing targets, deletion, restoring a chosen earlier revision of both active and deleted records, and persistence after reopening. Delete the highest allocated ID before adding another to prove IDs are not reused.
- For operations with related writes, force a later write to fail after an earlier write succeeded in the same transaction. Assert the database is unchanged through an independent read-only connection. Validation before any write does not prove rollback.
- Compare actual values with expected values; truthy rows or output are not proof of equality. Verify the verifier on disposable helper copies that deliberately break partial-field preservation and transaction rollback. Each copy must reach the intended scenario and fail on its violated data invariant, with earlier valid operations still succeeding. An unrelated error or timeout is not proof. Bound subprocess timeouts and run each copy's checks without recursively launching more copies. Require a passing run with the original helper afterward.
- Keep a command coverage list and runnable setup, verification, and cleanup invocations with the scripts. Log each executed command with its arguments, expected result, and actual result to an evidence path outside disposable state. Clean only resources the run created, then read the evidence and assert disposable state is gone. Compute the final exit status after these checks; any failure must make the run fail.

Run verification before using user data and after changing the helper, schema, or verifier. Report blocked cases as unverified. Correct defects without weakening expected behavior.
