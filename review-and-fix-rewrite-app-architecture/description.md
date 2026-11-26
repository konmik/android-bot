# Task name
Review and fix rewrite app architecture

## Task description
Review the rewrite app against the Android architecture docs, flag all issues, and fix the confirmed issues.

## Details
- Review the full `rewrite` app against `android-app-strategy/rules.md` and the linked architecture documents.
- Limit findings and fixes to violations of explicit requirements in the architecture docs.
- Validate the following findings against the current implementation and fix confirmed violations:
  1. The Node host disposes sessions on input closure without awaiting active prompts or cancellation. `architecture/state-and-concurrency.md`, Completion and cancellation, requires distinguishing a shutdown request from completion of owned work and resource release.
  2. Forced process termination is requested without awaiting exit before temporary files are removed. `architecture/state-and-concurrency.md`, Completion and cancellation, requires waiting for owned work and resource release to finish.
  3. Published runtime installation state exposes a filesystem object instead of plain application data. `architecture/component-graph.md`, State composition, requires state to contain only plain immutable data and excludes references to non-data objects.
  4. Chat state initialization and dependency updates bypass the required composition pattern and shared pure projection. `architecture/stateful-components.md`, State updates and dependency composition, requires `combine` and one pure function shared by initial state and subsequent dependency updates.
  5. Process stderr has no size limit and is read entirely into memory on failure. `architecture/state-and-concurrency.md`, Resource and failure handling, explicitly requires bounded diagnostic buffers.
- Review state ownership, dependency direction, context sharing, immutable state, request identity, cancellation, shutdown, resource release, and failure handling throughout the app.
- Exercise confirmed lifecycle and concurrency failures with deterministic tests. Run the required checks for the affected code and applicable verification skills.
