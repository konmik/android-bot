# Task name
Add stop and clear buttons in chats

## Task description
Add Stop and Clear buttons in chats. The Clear button was present before and its disappearance is a regression. Investigate why it is gone.

## Details
Commit 14fcd6e912cd8ab215b0593c57504d25828a2bc2, "Keep chat sessions loaded and remove chat reset", removed the chat top bar's reset button, its callback, the session reset logic, and related tests. The removed button displayed "New" and invoked the clear action.

Restore the ability to clear a chat and add a button to stop an active response. Cover both actions with behavior tests.
