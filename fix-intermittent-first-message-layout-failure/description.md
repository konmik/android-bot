# Task name
Fix intermittent first-message layout failure

## Task description
Fix the intermittent failure where the first submitted message appears too low in the chat.

## Details
- The affected test is `ChatLayoutTest.sendingFirstMessageReservesReplySpace`.
- The assertion fails with "The first submitted message must start in the middle of the chat".
- The failure occurs during the full chat-layout test run, while the isolated test can pass.
- The expected position is the middle between the header and the composer, within the test's existing tolerance.
- Check the initial message position and its stability when the submitted message is replaced by the saved conversation message.
- The full chat-layout suite and the isolated test must pass consistently on the personal emulator.
