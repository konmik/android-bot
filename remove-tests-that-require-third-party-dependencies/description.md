# Task name
Remove tests that require third-party dependencies

## Task description
Delete the phone screenshot integration test. Add a rule that tests must never require third-party dependencies. Find and delete all similar tests.

## Details
The test is in `tests/runtime/phone_durable.test.mjs`. It requires `MYBOT_DURABLE_SOURCE` and imports Pi runtime source and the third-party context package directly. It skips when the source path is not provided.

Search the test suite for similar external dependency requirements, including tests that skip when those dependencies are missing. Delete all matching tests and add the requested rule to the project instructions.
