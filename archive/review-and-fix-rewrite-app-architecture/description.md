# Task name
Review and fix rewrite app architecture

## Task description
Review the rewrite app against the Android architecture docs, flag all issues, and fix the confirmed issues.

## Details
- Review the full `rewrite` app against `android-app-strategy/rules.md` and the linked architecture documents.
- Validate the following findings against the current implementation and fix confirmed violations:
  1. The Node host disposes sessions on input closure without awaiting active prompts or cancellation.
  2. Closing stdout after startup can leave the host waiting indefinitely for a live Pi process to exit.
  3. Forced process termination is requested without awaiting exit before temporary files are removed.
  4. The session layer replaces startup and process failure details with a generic output-closed error.
  5. Stop disappears while cancellation is pending, leaving no retry when cancellation times out in the stopping phase.
  6. Published runtime installation state exposes a filesystem object instead of plain application data.
  7. Chat state initialization and dependency updates bypass the required composition pattern and shared pure projection.
  8. Process stderr has no size limit and is read entirely into memory on failure.
  9. The Node host ignores stdout backpressure, allowing message and session snapshots to accumulate during slow consumption.
- Review state ownership, dependency direction, context sharing, immutable state, request identity, cancellation, shutdown, resource release, and failure handling throughout the app.
- Exercise confirmed lifecycle and concurrency failures with deterministic tests. Run the required checks for the affected code and applicable verification skills.
