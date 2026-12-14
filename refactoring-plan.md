# AndroidApp Architecture Refactoring Plan

| Step | Refactoring | Components | Change | Justification |
| --- | --- | --- | --- | --- |
| 36 | Reclassify | Screen input, dialog, and navigation state in remaining view models | Move text inputs, search filters, dialog flags, busy flags, permission launcher flow, and one-shot navigation flags out of view models into the UI, and move search catalogue background loading into its gateway. | The UI owns short-lived input, dialog, and button state; view models should expose screen state and simple suspending actions. |
