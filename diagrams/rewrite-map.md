# Rewrite app architecture

The `:rewrite` module is an independent Android Compose app. Its main process owns navigation and chat presentation. A separate `:pi` Android process runs `PiProcessService`, which owns a Node.js host inside PRoot. One host serves multiple project conversations through Pi's public APIs.

## Component graph

The graph contains each component and screen. It contains state and control flows as arrows. State flow is represented with dashed labeled arrows; control is represented with solid plain arrows. Creation and destruction are outside the scope.

Components inside Android processes are classified into `UI`, `ViewModels`, `Services`, `Stateful`, and `Gateways`, with `Gateways` placed below `Stateful`.

Labels name observed state or state updates, including updates carried through IPC and stdout. Calls, command arguments, command acknowledgments, model requests and responses, and file access use solid plain arrows. State consumers must be placed above their state sources.

```daisymaid
---
theme: dark
---
daisymaid column
    subgraph Main["Android main process"]
        subgraph MainUI["UI"]
            Activity["MainActivity"]
            Navigation["AppNavigation"]
            row align=start
                ProjectsUI["ProjectsScreen"]
                ChatUI["ChatScreen"]
            end
        end

        subgraph MainVMs["ViewModels"] row align=start
            ProjectsVM["ProjectsViewModel"]
            ChatVM["ChatViewModel"]
        end

        subgraph MainStateful["Stateful"] row align=start
            Projects["ProjectStore"]
            SessionRepo["ChatSessionRepository"]
            Session["ChatSession"]
        end

        subgraph MainGateways["Gateways"]
            row align=start
                column
                    row align=start
                        Watcher["watchSubfolders"]
                        MainInstaller["PiRuntimeInstaller"]
                    end
                end
                column
                    Gateway["PiGateway"]
                    Commands["PiCommandClient"]
                    Connection["PiServiceConnection"]
                end
            end
        end
    end

    row align=start
        subgraph ServiceProcess["Android :pi process"]
            subgraph PiServices["Services"]
                Service["PiProcessService"]
            end

            subgraph PiStateful["Stateful"] column align=start
                Tracker["PiProcessNotificationTracker"]
                Status["PiHostStatusStore"]
            end

            subgraph PiGateways["Gateways"] row align=start
                Host["PiHostProcess"]
                ServiceInstaller["PiRuntimeInstaller"]
            end
        end

        subgraph SystemUI["Android system"]
            Notification["Foreground notification"]
        end
    end

    row align=start
        subgraph Linux["PRoot Linux process"]
            Node["pi-host.mjs (Node.js)"]
            AgentSession["Pi agent session"]
        end

        subgraph External["Remote services"]
            Models["Remote AI providers"]
        end
    end

    subgraph Storage["App-private storage"]
        row
            RuntimeDir["PRoot runtime (filesDir/pi-runtime)"]
            Folders["Project files /projects"]
            Home["Conversation storage /root"]
            CacheDir["Temp storage cacheDir"]
        end
    end

    Activity --> Navigation
    Navigation --> ProjectsUI
    Navigation --> ChatUI
    ProjectsUI --> Navigation
    ChatUI --> Navigation
    ProjectsUI --> ProjectsVM
    ChatUI --> ChatVM
    ProjectsVM --> Projects
    Projects --> Watcher
    Projects --> MainInstaller
    Projects --> Folders
    Watcher -.->|"Folder snapshots / error"| Projects
    Projects -.->|"ProjectsState"| ProjectsVM
    ProjectsVM -.->|"ProjectsState"| ProjectsUI

    ChatVM --> SessionRepo
    ChatVM --> Session
    Session --> SessionRepo
    Session --> Gateway
    Gateway --> Commands
    Commands --> Connection
    Connection -.->|"JSON session & message updates"| Commands
    Commands -.->|"PiHostUpdate"| Gateway
    Gateway -.->|"PiSessionEvent"| Session
    Session -.->|"ChatSessionState"| ChatVM
    ChatVM -.->|"ChatState"| ChatUI

    Service --> Host
    Service --> Status
    Service --> Tracker
    Status -.->|"PiHostActivityState"| Tracker
    Tracker -.->|"PiNotificationState"| Service
    Service --> Notification
    Notification --> Activity
    Host -.->|"Host readiness / JSON session & message updates"| Service
    Host --> ServiceInstaller

    Connection --> Service
    Service -.->|"Session updates / availability"| Connection

    Node --> AgentSession
    AgentSession -.->|"Agent state updates"| Node
    AgentSession --> Models

    Host --> Node
    Node -.->|"JSON ready / session / message updates"| Host
    Host --> RuntimeDir
    Host --> Folders
    Host --> Home
    Host --> CacheDir

    MainInstaller --> RuntimeDir
    MainInstaller --> Folders
    MainInstaller --> Home
    ServiceInstaller --> RuntimeDir
    ServiceInstaller --> Folders
    ServiceInstaller --> Home

    Watcher --> Folders
    AgentSession --> Folders
    AgentSession --> Home

    legend
        --> Control flow
        -.-> State flow
    end
```

## Component responsibilities

| Component | Layer | Responsibility |
| --- | --- | --- |
| `MainActivity` / `AppNavigation` | UI | Renders the Compose UI and routes between project and chat screens. |
| `ProjectsScreen` | UI | Presents project state, creates project folders through `ProjectsViewModel`, and routes project selection to a chat destination. |
| `ChatScreen` | UI | Renders transcript, error banner, and prompt composer; submits and stops prompts; navigates back. |
| `ProjectsViewModel` | ViewModel | Exposes `ProjectsState` and delegates project creation to `ProjectStore`. |
| `ChatViewModel` | ViewModel | Converts `ChatSessionState` into `ChatState` and forwards submit and stop commands to `ChatSession`. |
| `ProjectStore` | Stateful | Ensures the runtime root via `PiRuntimeInstaller`, creates project folders, observes project folder snapshots and errors, and exposes sorted names as `ProjectsState`. |
| `ChatSessionRepository` | Stateful | Registry tracking active collector counts per project and scheduling idle shutdown of `ChatSession` instances. |
| `ChatSession` | Stateful | Observes gateway events and tracks command errors and prompt completion. |
| `watchSubfolders` | Gateway | Watches `filesDir/linux/data/projects` and emits folder snapshots or errors. |
| `PiRuntimeInstaller` | Gateway | Extracts and verifies the bundled PRoot runtime into `filesDir/pi-runtime` under a file lock and ensures `/projects` and `/root` directories exist (registered in both the main process and the `:pi` process). |
| `PiGateway` | Gateway | Combines session snapshots, streaming messages, and host disconnection updates (`PiHostUpdate`) into public session events. Routes prompt and cancellation commands by working directory. |
| `PiCommandClient` | Gateway | Encodes commands, correlates responses by request ID, applies RPC timeouts, and decodes session, streaming message, and disconnection updates. |
| `PiServiceConnection` | Gateway | Exchanges commands, replies, availability, and chunked line messages through Android `Messenger`. |
| `PiProcessService` | Service | Bridges IPC to host streams, records host activity, runs `PiProcessNotificationTracker`, and controls the foreground notification (which opens `MainActivity` on tap). |
| `PiHostStatusStore` / `PiProcessNotificationTracker` | Stateful | Tracks host phase, failures, busy directories, and activity. Derives notification visibility. |
| `PiHostProcess` | Gateway | Ensures the PRoot runtime via `PiRuntimeInstaller`, stages `PROOT_TMP_DIR` (`/tmp`) and `stderr` capture in `cacheDir`, launches `pi-host.mjs` under PRoot, writes command lines to stdin, and reads readiness, replies, and updates from stdout. |
| `pi-host.mjs` | Runtime | Handles JSON commands through Pi's public session APIs, publishes readiness, session snapshots, and streaming updates, and handles prompt cancellation. |
| Pi agent session | Runtime | Runs prompts, exchanges requests and responses with remote AI providers, uses project files and shell tools, and persists conversation data through `SessionManager`. |

## Main flows

1. **Project list:** `ProjectsScreen` collects `ProjectsViewModel.state`. `ProjectStore` ensures the runtime root through `PiRuntimeInstaller`, observes project folder names and changes via `watchSubfolders`, creates new project directories on request, and supplies the sorted list.
2. **Chat state:** The selected project identifies `/projects/<project>`. `ChatViewModel` obtains `ChatSession` from `ChatSessionRepository`, which tracks collector activity for idle shutdown. `ChatSession` observes that directory through `PiGateway`. Session snapshots and streaming messages become transcript, error, and composer state in `ChatViewModel`.
3. **Prompt and streaming:** Prompt text passes from the screen through the view model, session, gateway, command client, IPC connection, service, and host. Pi runs the prompt and emits session snapshots and message updates. Those updates travel back to Compose through `Flow` and `StateFlow`.
4. **Prompt cancellation:** The stop action follows the same command path. The gateway supplies the active prompt ID; the Node host matches that ID and calls Pi's abort API.
5. **Host failure:** The service reports unavailability to the client. The command client fails pending work, the gateway emits disconnected state, and the chat retains its last available transcript with sending disabled.
6. **Notification state:** The service records host phase, busy directories, and activity. The tracker derives notification visibility and sends that state back to the service. Tapping the foreground notification opens `MainActivity`.

## Persistent data

| Location | Purpose |
| --- | --- |
| App `filesDir/pi-runtime/<id>-<abi>` | Extracted and verified PRoot runtime rootfs installed by `PiRuntimeInstaller` under `.install.lock`. |
| App `filesDir/linux/data/projects`, available as `/projects` | Project folders observed by `ProjectStore` and file contents used by agent tools. |
| App `filesDir/linux/data/home`, available as `/root` | Persistent Linux home; Pi reads and writes conversation data through its public session API. |
| App `cacheDir/pi-host-*` | Temporary per-run `PROOT_TMP_DIR` (`/tmp`) and `stderr` capture created by `PiHostProcess`. |

## Source entry points

- [Navigation](../rewrite/src/main/kotlin/com/zoffl/mybot/app/ui/AppNavigation.kt)
- [Project and chat state](../rewrite/src/main/kotlin/com/zoffl/mybot/app/stateful/)
- [Runtime installer](../rewrite/src/main/kotlin/com/zoffl/mybot/app/gateway/PiRuntimeInstaller.kt)
- [Gateway, IPC, and service](../rewrite/src/main/kotlin/com/zoffl/mybot/app/gateway/pi/)
- [Node host](../rewrite/src/main/runtime/pi-host.mjs)
