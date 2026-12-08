# Android app chat screen architecture

This diagram isolates `ChatScreen` in `:androidApp` and its runtime dependencies down through view models, stateful components, gateways, the PRoot Node.js worker, storage, and external services. Unrelated screens and background subsystems are omitted; cross-cutting stateful boundaries (`SetupReadiness`, `StoredWebSearch`, and `AndroidDeviceControl`) include the app navigation gate that controls chat access.

## Component graph

The graph contains each component and screen in the chat flow. It contains state and control flows as arrows. State flow is represented with dashed labeled arrows; control is represented with solid plain arrows. Creation and destruction are outside the scope.

Components inside the Android app process are classified into `UI`, `ViewModels`, `Stateful`, and `Gateways`, with `Gateways` placed below `Stateful`.

Labels name observed state or state updates, including updates carried through flows, callbacks, and stdout. Calls, command arguments, command acknowledgments, model requests and responses, and file access use solid plain arrows. State consumers must be placed above their state sources.

```daisymaid
---
theme: dark
---
daisymaid column
    subgraph AppProcess["Android app process"]
        subgraph UILayer["UI"]
            AppNav["App navigation"]
            ChatUI["ChatScreen"]
        end

        subgraph VMLayer["ViewModels"] row align=start
            AppVM["AppViewModel"]
            ChatVM["ChatViewModel"]
        end

        subgraph StatefulLayer["Stateful"]
            column align=start
                row align=start
                    column
                        Readiness["SetupReadiness"]
                        WebSearch["StoredWebSearch"]
                    end

                    column
                        ProjectChats["ProjectChats"]
                        SessionReg["ProjectSessionRegistry"]
                    end

                    Dictation["DictationSession"]
                end

                row align=start
                    column
                        ProjectRepo["StoredProjectRepository"]
                    end

                    column
                        ProjSession["ProjectSession"]
                        ConvSession["ConversationSession"]
                        column align=start
                            ConvLease["ConversationDeviceLease"]
                            DeviceCtrl["AndroidDeviceControl"]
                        end
                    end
                end
            end
        end

        subgraph GatewaysLayer["Gateways"]
            row align=start
                column
                    SearchCat["SearchEngineCatalogue"]
                    ProjectStoreNode["ProjectStore"]
                    ChatIdentity["ChatIdentityStore"]
                    FolderIds["FolderSessionIds"]
                end

                column
                    PiGateway["PiSessionGateway"]
                    AgentHost["AgentHostGateway"]

                    row align=start
                        LinuxProc["LinuxProcesses"]
                        Installer["AgentInstaller"]
                    end

                    row align=start
                        ProcGroups["AndroidProcessGroups"]
                        AgentStorageNode["AgentStorage"]
                    end
                end

                column
                    row align=start
                        MicPerm["AndroidMicrophonePermission"]
                        DictationRec["AndroidDictationRecognizer"]
                    end

                    row align=start
                        Camera["CameraCaptures"]
                        ChatImages["StoredChatImages"]
                        Attachments["ChatAttachmentStore"]
                    end
                end
            end
        end
    end

    subgraph Linux["PRoot Linux processes"]
        HostMjs["host.mjs (Node.js)"]
        ConvWorker["worker.mjs"]
        PiDurable["Pi durable session"]
    end

    row align=start
        subgraph Storage["App-private storage"]
            row align=start
                LinuxEnv["linux/environments (PRoot rootfs)"]
                LinuxData["linux/data (/projects, /workspace, /sessions, /root, /tmp)"]
                CredData["pi/agent (/credentials)"]
                DeviceDir["device-control (control.sock, screenshots)"]
                NoBackupDir["noBackupFilesDir"]
                CacheDir["cacheDir"]
                SharedPrefs["SharedPreferences"]
            end
        end

        subgraph External["Android system and remote services"]
            row align=start
                RemoteApis["Remote AI and web-search APIs"]
                TargetApps["Android system, displays, and target apps"]
            end
        end
    end

    AppNav --> AppVM
    AppVM -.->|"SetupStatus"| AppNav
    AppVM --> Readiness
    Readiness -.->|"SetupStatus"| AppVM
    AppVM --> WebSearch
    AppNav --> ChatUI
    ChatUI --> AppNav
    ChatUI --> ChatVM
    ChatVM -.->|"ChatUiState"| ChatUI
    ChatUI --> Attachments
    ChatUI --> TargetApps
    ProjectChats -.->|"ProjectChatsState"| ChatVM
    ChatVM --> ProjectChats
    ProjSession -.->|"ProjectSessionState"| ChatVM
    ChatVM --> ProjSession
    ChatVM --> ProjectStoreNode
    ChatVM --> MicPerm
    MicPerm --> TargetApps
    ChatVM --> Dictation
    Dictation -.->|"DictationState / DictationTranscript"| ChatVM
    Dictation --> DictationRec
    DictationRec -.->|"RecognitionListener callbacks"| Dictation
    DictationRec --> TargetApps
    ChatVM --> Camera
    Camera --> CacheDir

    WebSearch -.->|"SearchState"| Readiness
    DeviceCtrl -.->|"DeviceState"| Readiness
    WebSearch --> SearchCat
    WebSearch --> NoBackupDir

    ProjectRepo --> SessionReg
    ProjectRepo --> ProjectStoreNode
    ProjectRepo --> ChatIdentity
    ProjectRepo --> FolderIds
    ProjectRepo -.->|"ProjectsState"| ProjectChats
    ProjectStoreNode --> AgentStorageNode
    ProjectStoreNode --> LinuxData
    ProjectStoreNode --> SharedPrefs
    ChatIdentity --> SharedPrefs
    FolderIds --> LinuxData

    ProjectChats --> ProjectRepo
    ProjectChats --> SessionReg
    ProjectChats --> ProjSession
    SessionReg -.->|"ProjectSessionRegistryState"| ProjectChats
    SessionReg --> ProjSession
    ProjSession -.->|"ProjectSessionState"| SessionReg
    ProjSession --> ConvSession
    ConvSession -.->|"ConversationState"| ProjSession
    ProjSession --> ChatImages
    ChatImages --> Attachments
    ChatImages --> CacheDir
    Attachments --> LinuxData
    Attachments --> CacheDir

    ConvSession --> PiGateway
    PiGateway -.->|"SessionEvent"| ConvSession
    ConvSession --> ConvLease
    ConvLease -.->|"ConversationDeviceLeaseState"| ConvSession
    ConvLease --> DeviceCtrl
    DeviceCtrl -.->|"DeviceState"| ConvLease
    PiGateway --> AgentHost
    AgentHost -.->|"SessionEvent"| PiGateway

    AgentHost --> DeviceCtrl
    AgentHost --> LinuxProc
    AgentHost --> AgentStorageNode
    LinuxProc -.->|"HostEnvelope JSON"| AgentHost
    LinuxProc --> Installer
    LinuxProc --> AgentStorageNode
    LinuxProc --> ProcGroups
    ProcGroups -.->|"HostEnvelope JSON"| LinuxProc
    LinuxProc --> DeviceCtrl
    LinuxProc --> LinuxEnv
    LinuxProc --> LinuxData
    LinuxProc --> CredData
    LinuxProc --> DeviceDir
    LinuxProc --> CacheDir
    Installer --> AgentStorageNode
    Installer --> LinuxEnv
    AgentStorageNode --> LinuxData

    ProcGroups --> HostMjs
    HostMjs -.->|"HostEnvelope JSON"| ProcGroups
    HostMjs --> LinuxData
    HostMjs --> ConvWorker
    ConvWorker -.->|"SessionEvent JSON"| HostMjs
    ConvWorker --> PiDurable
    ConvWorker --> LinuxData
    ConvWorker --> CredData
    PiDurable -.->|"Durable session events"| ConvWorker
    PiDurable --> RemoteApis
    PiDurable --> LinuxData
    PiDurable --> CredData
    PiDurable --> DeviceDir

    legend
        --> Control flow
        -.-> State flow
    end
```

## Component responsibilities

| Component | Layer | Responsibility |
| --- | --- | --- |
| `App` navigation | UI | Checks setup readiness for chat entry, notification requests, and restored destinations. Returns to Home if readiness is lost. |
| `AppViewModel` | ViewModel | Loads web search settings and exposes setup readiness to app navigation. |
| `ChatScreen` | UI | Renders chat history, empty-bot details, prompt composer, dictation controls, camera/photo picker launchers, and attachment/tool images via Coil and `ChatAttachmentStore`. |
| `ChatViewModel` | ViewModel | Selects the project, restores its retained draft, and combines `ProjectSession`, `ProjectChats`, and `DictationSession` into `ChatUiState`. Handles submit, steer, stop, clear, history, dictation, and camera captures; serializes draft commands with its own mutex. |
| `DictationSession` | Stateful | Manages offline speech-recognition lifecycle and publishes `DictationState` and `DictationTranscript` to `ChatViewModel`. |
| `SetupReadiness` / `StoredWebSearch` / `AndroidDeviceControl` | Stateful | Setup readiness for app navigation, search configuration initialized by `AppViewModel`, and device control used by conversation leases. |
| `StoredProjectRepository` / `ProjectChats` / `ProjectSessionRegistry` / `ProjectSession` | Stateful | Tracks project metadata and session IDs, selected chat, active sessions, drafts, idle unload, image import coordination, and aggregate session state. |
| `ConversationSession` / `ConversationDeviceLease` | Stateful | Drives a single conversation turn lifecycle over `PiSessionGateway` and tracks per-conversation device control ownership and access state. |
| `ProjectStore` / `ChatIdentityStore` / `FolderSessionIds` / `SearchEngineCatalogue` | Gateway | Reads project list and `AGENTS.md`, open-chat session UUID, folder-to-session mapping, and bundled search engine definitions. |
| `AndroidMicrophonePermission` / `AndroidDictationRecognizer` | Gateway | Checks `RECORD_AUDIO` permission and wraps Android's on-device `SpeechRecognizer`. |
| `CameraCaptures` / `StoredChatImages` / `ChatAttachmentStore` | Gateway | Stages temporary camera JPEGs in `cacheDir`, decodes and imports images, and stores/resolves content-addressed `ChatImage` files. |
| `PiSessionGateway` / `AgentHostGateway` / `LinuxProcesses` / `AndroidProcessGroups` / `AgentInstaller` / `AgentStorage` | Gateway | Installs PRoot rootfs, prepares `filesDir/linux/data` under `installation.lock`, launches and supervises `host.mjs`, and multiplexes JSON-line session events. |
| `host.mjs` / `worker.mjs` / `Pi durable session` | Runtime | Node.js host inside PRoot multiplexing `worker.mjs` threads that run `@earendil-works/pi-durable` sessions against remote AI APIs and mounted storage. |

## Source entry points

- [App navigation](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/App.kt)
- [App view model](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/AppViewModel.kt)
- [Chat screen](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/ChatScreen.kt)
- [Chat view models](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/ChatViewModel.kt)
- [Dictation session](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/chat/DictationSession.kt)
- [Chat and project stateful layer](../androidApp/src/main/kotlin/com/zoffl/mybot/stateful/)
- [Chat and runtime gateways](../androidApp/src/main/kotlin/com/zoffl/mybot/gateway/)
- [Node host and conversation worker](../scripts/runtime/environment/)
