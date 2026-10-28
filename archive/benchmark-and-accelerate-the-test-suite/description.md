# Task name
Benchmark and accelerate the test suite

## Task description
Benchmark the test suite and make it run fast. Rewrite on-device tests as local tests when it makes sense. Install Robolectric and add Robolectric tests to the project.

Prioritize test acceleration in this order: Kotlin-only tests, Robolectric tests, then on-device tests. Add a concise rule to AGENTS.md reflecting this priority for new tests.

Remove delays using mock time whenever possible. All off-device tests MUST use mock time only.

## Details
