# External gateway rules

An external gateway encapsulates IO operations and requests to external APIs, including APIs that run locally. It can own private implementation state. Stateful components publish immutable application state.

## Rules

- Encapsulate one cohesive external capability.
- Keep session IDs, connections, request tracking, buffers, and caches private.
- Expose operations that return results or streams of external events.
- Keep implementation state out of the public API, including `StateFlow` and state getters.
- Translate external protocols and failures into values callers can use.
- Let the consuming ViewModel, service, or stateful component decide how results and events affect application state.
- ViewModels, services, and stateful components can call external gateways directly.
- Receive context through construction or method arguments. Consumers depend on external gateways.

## Candidates

| Candidate | What it encapsulates |
| --- | --- |
| `ChatGateway` | Pi conversation requests, history, cancellation, and streamed events |
| `SearchGateway` | Search engine catalogues and search requests |
| `RuntimeGateway` | Launching and communicating with the bundled Linux processes |
| Storage gateways | Reading and writing projects, settings, and attachments |
| `CredentialGateway` | Android Keystore and encrypted credential storage |
| `PhoneGateway` | ADB communication, input, screenshots, and app launches |
| `SpeechGateway` | Android speech recognition and recognition events |
| `NotificationGateway` | Posting and managing Android notifications |
| `AlarmGateway` | Registering and cancelling Android alarms |
| `BackupGateway` | Transferring backups through SFTP |
| `SystemGateway` | Reading memory, disk, and process information |

## Chat session example

One `ChatGateway` instance can represent one Pi session. It keeps the session ID private and uses it internally for requests. The chat component owns messages, progress, and errors derived from the gateway's results and events.
