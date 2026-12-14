# AndroidApp Architecture Refactoring Plan

| Step | Refactoring | Components | Change | Justification |
| --- | --- | --- | --- | --- |
| 34 | Reclassify | ADB setup view model actions | Replace activity callback bindings with direct gateway and stateful dependencies. | View models must not store or invoke callbacks from activities. |
| 35 | Split | App information view model | Move periodic memory polling into the device monitor gateway as a stream and expose ready-to-display usage rows in screen state. | Polling loops and display formatting do not belong in view model helper methods. |
| 36 | Reclassify | Screen input, dialog, and navigation state in remaining view models | Move text inputs, search filters, dialog flags, busy flags, permission launcher flow, and one-shot navigation flags out of view models into the UI, and move search catalogue background loading into its gateway. | The UI owns short-lived input, dialog, and button state; view models should expose screen state and simple suspending actions. |
