# Android app architecture

The `:androidApp` module is an Android Compose application whose Android components (`MainActivity`, foreground services, broadcast receivers, `InputMethodService`, and `ContentProvider`s) all run in a single Android app process wired with Koin and `AndroidComponentFactory`. A shared Node.js host runs inside a bundled PRoot Linux environment and multiplexes durable Pi conversation workers and a provider settings worker over stdin/stdout JSON lines. Scheduled shell actions also run directly under PRoot. A separate `HiddenAppServer` helper runs under `com.android.shell` (UID 2000) via wireless ADB `app_process` to control virtual and physical displays.

## Component graph

The graph contains each component and screen. It contains state and control flows as arrows. State flow is represented with dashed labeled arrows; control is represented with solid plain arrows. Creation and destruction are outside the scope.

Components inside Android processes are classified into `UI`, `ViewModels`, `Services`, `Stateful`, and `Gateways`, with `Gateways` placed below `Stateful`.

Labels name observed state or state updates, including updates carried through flows, IPC, sockets, and stdout. Calls, command arguments, command acknowledgments, model requests and responses, and file access use solid plain arrows.

```daisymaid
---
theme: dark
---
daisymaid column
    subgraph AppProcess["Android app process"]
        row align=start
            column
                subgraph UILayer["UI"]
                    Activity["MainActivity"]
                    AppNav["App navigation"]
                    row align=start
                        MainUI["MainScreen"]
                        NewProjectUI["NewProjectDialog"]
                        ChatUI["ChatScreen"]
                        column
                            SettingsNav["Settings navigation"]
                            row align=start
                                ProvidersUI["ProvidersScreen"]
                                column
                                    ProviderMethodsUI["ProviderMethodsDialog"]
                                    ProviderSetupUI["ProviderSetupDialog"]
                                end
                                DefaultModelUI["DefaultModelScreen"]
                                ProviderSelUI["ProviderSelectionScreen"]
                                ProviderEdUI["ProviderEditorScreen"]
                                ProviderAuthUI["ProviderAuthScreen"]
                                SearchUI["SearchScreen"]
                                SearchCatUI["SearchCatalogueScreen"]
                                SearchEngUI["SearchEngineScreen"]
                                SettingsHomeUI["SettingsHomeScreen"]
                                BackupConnUI["BackupConnectionScreen"]
                                AppInfoUI["AppInformationScreen"]
                                ScreenCredUI["ScreenCredentialScreen"]
                                DevCtrlUI["DeviceControlScreen"]
                            end
                        end
                        AdbSetupUI["AdbSetupScreen"]
                    end
                end

                subgraph VMLayer["ViewModels"] row align=start
                    MainVM["MainViewModel"]
                    NewProjectVM["NewProjectViewModel"]
                    ChatRouteVM["ChatRouteViewModel"]
                    ChatVM["ChatViewModel"]
                    ProvidersVM["ProvidersViewModel"]
                    ProviderDialogVM["ProviderDialogViewModel"]
                    DefaultModelVM["DefaultModelViewModel"]
                    ProviderSelVM["ProviderSelectionViewModel"]
                    ProviderEdVM["ProviderEditorViewModel"]
                    ProviderAuthVM["ProviderAuthViewModel"]
                    SearchVM["SearchViewModel"]
                    SearchCatVM["SearchCatalogueViewModel"]
                    SearchEngVM["SearchEngineViewModel"]
                    SettingsHomeVM["SettingsHomeViewModel"]
                    BackupConnVM["BackupConnectionViewModel"]
                    AppInfoVM["AppInformationViewModel"]
                    ScreenCredVM["ScreenCredentialViewModel"]
                    DevCtrlVM["DeviceControlViewModel"]
                    AdbSetupVM["AdbSetupViewModel"]
                end
            end

            subgraph ServicesLayer["Services"]
                row align=start
                    column
                        SessionSvc["SessionService"]
                        ScheduleRecv["ScheduleReceiver"]
                        ScheduleSvc["ScheduleService"]
                        ProjCmds["ProjectCommands"]
                    end
                    column
                        SocketSrv["DeviceSocketServer"]
                        CmdRouter["DeviceCommandRouter"]
                        RecoveryRecv["DeviceControlRecoveryReceiver"]
                        PairingSvc["AdbPairingService"]
                        InputProvider["AdbInputProvider"]
                        InputMethod["AdbInputMethod"]
                    end
                end
            end
        end

        subgraph StatefulLayer["Stateful"]
            row align=start
                column
                    CreateProj["CreateProject"]
                    ProjectMgr["ProjectManager"]
                    ProjectRepo["StoredProjectRepository"]
                    Schedule["ScheduleTasks"]
                end

                column
                    row align=start
                        column
                            ChatRouteReg["ChatRouteRegistry"]
                            DefaultRoute["DefaultChatRoute"]
                            Dictation["DictationSession"]
                        end
                        column
                            ProjectChats["ProjectChats"]
                            SessionReg["ProjectSessionRegistry"]
                        end
                        column
                            ProjSession["ProjectSession"]
                            ConvSession["ConversationSession"]
                            ConvLease["ConversationDeviceLease"]
                        end
                    end
                end

                column
                    Providers["ProviderModelsClient"]
                    row align=start
                        ProviderCatalog["ProviderCatalogRepository"]
                        ProviderCmds["ProviderCatalogCommands"]
                    end
                    ProviderWorker["ProviderWorker"]
                end

                column
                    WebSearch["StoredWebSearch"]
                    Readiness["SetupReadiness"]
                    AppPerms["AppPermissions"]
                end

                column
                    BackupCfg["BackupSettings"]
                    ScreenCreds["ScreenCredentials"]
                end

                column
                    row align=start
                        AdbPairing["AdbPairing"]
                        AdbSetup["AndroidAdbSetup"]
                    end
                    row align=start
                        DeviceCtrl["AndroidDeviceControl"]
                        OwnerPolicies["DeviceOwnerPolicies"]
                    end
                    row align=start
                        AdbConn["AdbConnection"]
                        InputSession["AdbInputSession"]
                    end
                end
            end
        end

        subgraph GatewaysLayer["Gateways"]
            row align=start
                column
                    row align=start
                        ProjectStoreNode["ProjectStore"]
                        ChatIdentity["ChatIdentityStore"]
                        FolderIds["FolderSessionIds"]
                    end
                    Alarms["AndroidScheduleAlarms"]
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
                        ProviderInteract["AndroidProviderInteraction"]
                        ProviderTimeout["ProviderIdleTimeout"]
                    end
                    row align=start
                        SearchCat["SearchEngineCatalogue"]
                        UserNotif["UserNotifications"]
                    end
                end

                column
                    Backup["ProjectBackup"]
                    row align=start
                        BackupFilesNode["BackupFiles"]
                        BackupArch["BackupArchive"]
                        BackupSftpNode["BackupSftp"]
                    end
                    row align=start
                        AppVer["AndroidAppVersion"]
                        SysMonitor["DeviceSystemMonitor"]
                    end
                    row align=start
                        ProcMon["ProcessMonitor"]
                        DiskMon["DiskMonitor"]
                    end
                end

                column
                    row align=start
                        AdbDisc["AdbDiscovery"]
                        AdbIdentity["AdbIdentityStore"]
                    end
                    row align=start
                        AdbBackend["DeviceAdbBackend"]
                        Frames["ScreenshotFrames"]
                    end
                    row align=start
                        ScreenUnlock["ScreenUnlockService"]
                        ScreenStatusNode["ScreenStatus"]
                    end
                    row align=start
                        HiddenAppsNode["HiddenApps"]
                        InputLeases["AdbInputLeases"]
                    end
                end
            end
        end
    end

    row align=start
        subgraph Linux["PRoot Linux processes"]
            HostMjs["host.mjs (Node.js)"]
            row align=start
                ShellProc["Scheduled bash shell"]
                column
                    ConvWorker["worker.mjs"]
                    PiDurable["Pi durable session"]
                end
                column
                    SettingsWorker["settings-worker.mjs"]
                    ModelRuntimeNode["ModelRuntime"]
                end
            end
        end

        subgraph ShellHelper["ADB shell process (UID 2000)"]
            subgraph ShellServices["Services"]
                HiddenServer["HiddenAppServer"]
            end

            subgraph ShellStateful["Stateful"] row align=start
                HiddenPool["HiddenDisplayPool"]
                HiddenTargetNode["HiddenTarget"]
            end

            subgraph ShellGateways["Gateways"]
                row align=start
                    column
                        HiddenDisplayCtrl["HiddenDisplayController"]
                        HiddenTasksNode["HiddenTasks"]
                    end
                    column
                        HiddenCaptureNode["HiddenCapture"]
                        HiddenInputCtrl["HiddenInputController"]
                    end
                    column
                        ScreenUnlockHelper["ScreenUnlock"]
                        Keyguard["AndroidKeyguard"]
                        InstalledAppsNode["InstalledApps"]
                    end
                end
            end
        end
    end

    row align=start
        subgraph Storage["App-private storage"]
            row align=start
                LinuxEnv["linux/environments (PRoot rootfs)"]
                LinuxData["linux/data (/projects, /workspace, /sessions, /root, /tmp)"]
                CredData["pi/agent (/credentials)"]
                DeviceDir["device-control (control.sock, screenshots)"]
                SchedFile["filesDir/scheduled-tasks.json"]
                NoBackupDir["noBackupFilesDir"]
                CacheDir["cacheDir"]
                SharedPrefs["SharedPreferences"]
            end
        end

        subgraph External["Android system and remote services"]
            row align=start
                RemoteApis["Remote AI and web-search APIs"]
                RemoteSftp["Remote SFTP server"]
                TargetApps["Android system, displays, and target apps"]
            end
        end
    end

    Activity --> AppNav
    Activity -.->|"navigationRequests"| AppNav
    Activity --> AdbSetupVM
    AdbSetupVM --> Activity
    Activity --> PairingSvc
    Activity --> Providers
    Activity --> Schedule
    Activity --> SessionSvc
    UserNotif --> Activity
    SessionSvc --> Activity

    AppNav --> MainUI
    MainUI --> AppNav
    AppNav --> NewProjectUI
    NewProjectUI --> AppNav
    AppNav --> ChatUI
    ChatUI --> AppNav
    AppNav --> SettingsNav
    SettingsNav --> AppNav
    AppNav --> AdbSetupUI
    AdbSetupUI --> AppNav

    MainUI --> MainVM
    MainUI --> TargetApps
    MainVM -.->|"MainUiState"| MainUI
    MainVM --> AppPerms
    MainVM --> WebSearch
    ProjectRepo -.->|"ProjectsState"| MainVM
    Readiness -.->|"SetupStatus"| MainVM

    NewProjectUI --> NewProjectVM
    NewProjectVM -.->|"NewProjectUiState"| NewProjectUI
    NewProjectVM --> CreateProj
    CreateProj --> ProjectMgr
    Readiness -.->|"SetupStatus"| NewProjectVM

    ChatRouteVM -.->|"ChatRouteState"| ChatUI
    ChatRouteVM --> ChatRouteReg
    ChatVM --> ChatRouteReg
    DefaultRoute -.->|"ChatRouteState"| ChatRouteVM
    DefaultRoute --> WebSearch
    DefaultRoute --> Readiness
    Readiness -.->|"SetupStatus"| DefaultRoute
    DefaultRoute --> ProjectChats
    ChatUI --> ChatVM
    ChatVM -.->|"ChatUiState"| ChatUI
    ChatUI --> Attachments
    ChatUI --> TargetApps
    DefaultRoute -.->|"ChatRouteState"| ChatVM
    ChatVM --> DefaultRoute
    Readiness -.->|"SetupStatus"| ChatVM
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
    ProjSession --> ChatImages
    ChatImages --> Attachments
    ChatImages --> CacheDir
    Attachments --> LinuxData
    Attachments --> CacheDir

    SettingsNav --> SettingsHomeUI
    SettingsHomeUI --> SettingsNav
    SettingsNav --> ProvidersUI
    ProvidersUI --> SettingsNav
    SettingsNav --> ProviderMethodsUI
    ProviderMethodsUI --> SettingsNav
    SettingsNav --> ProviderSetupUI
    ProviderSetupUI --> SettingsNav
    SettingsNav --> ProviderSelUI
    ProviderSelUI --> SettingsNav
    SettingsNav --> ProviderEdUI
    ProviderEdUI --> SettingsNav
    SettingsNav --> ProviderAuthUI
    ProviderAuthUI --> SettingsNav
    SettingsNav --> DefaultModelUI
    DefaultModelUI --> SettingsNav
    SettingsNav --> DevCtrlUI
    DevCtrlUI --> SettingsNav
    SettingsNav --> SearchUI
    SearchUI --> SettingsNav
    SettingsNav --> SearchCatUI
    SearchCatUI --> SettingsNav
    SettingsNav --> SearchEngUI
    SearchEngUI --> SettingsNav
    SettingsNav --> ScreenCredUI
    ScreenCredUI --> SettingsNav
    SettingsNav --> BackupConnUI
    BackupConnUI --> SettingsNav
    SettingsNav --> AppInfoUI
    AppInfoUI --> SettingsNav

    SettingsHomeUI --> SettingsHomeVM
    SettingsHomeVM -.->|"SettingsHomeUiState"| SettingsHomeUI
    Providers -.->|"ProviderState"| SettingsHomeVM
    DeviceCtrl -.->|"DeviceState"| SettingsHomeVM
    SettingsHomeVM --> BackupCfg
    BackupCfg -.->|"BackupSettingsState"| SettingsHomeVM
    SettingsHomeVM --> Backup

    ProvidersUI --> ProvidersVM
    ProvidersVM -.->|"ProvidersUiState"| ProvidersUI
    ProvidersVM --> Providers
    Providers -.->|"ProviderState"| ProvidersVM

    ProviderDialogVM -.->|"ProviderState"| ProviderMethodsUI
    ProviderDialogVM -.->|"ProviderState"| ProviderSetupUI
    Providers -.->|"ProviderState"| ProviderDialogVM

    ProviderSelUI --> ProviderSelVM
    ProviderSelVM -.->|"ProviderSelectionUiState"| ProviderSelUI
    ProviderSelVM --> Providers

    ProviderEdUI --> ProviderEdVM
    ProviderEdVM -.->|"ProviderEditorUiState"| ProviderEdUI
    ProviderEdVM --> Providers
    Providers -.->|"ProviderState"| ProviderEdVM
    ProviderWorker -.->|"ProviderAuthState / AuthPrompt"| ProviderEdVM

    ProviderAuthUI --> ProviderAuthVM
    ProviderAuthVM -.->|"ProviderAuthUiState"| ProviderAuthUI
    ProviderAuthVM --> Providers
    ProviderWorker -.->|"ProviderAuthState / AuthPrompt"| ProviderAuthVM
    ProviderAuthVM --> ProviderInteract
    ProviderInteract --> TargetApps

    DefaultModelUI --> DefaultModelVM
    DefaultModelVM -.->|"DefaultModelUiState"| DefaultModelUI
    DefaultModelVM --> Providers
    Providers -.->|"ProviderState"| DefaultModelVM

    DevCtrlVM -.->|"DeviceState"| DevCtrlUI
    DeviceCtrl -.->|"DeviceState"| DevCtrlVM

    SearchVM -.->|"SearchScreenState"| SearchUI
    SearchVM --> WebSearch
    WebSearch -.->|"SearchState"| SearchVM

    SearchCatUI --> SearchCatVM
    SearchCatVM -.->|"SearchCatalogueUiState"| SearchCatUI
    SearchCatVM --> WebSearch
    WebSearch -.->|"SearchState"| SearchCatVM
    SearchCatVM --> SearchCat

    SearchEngUI --> SearchEngVM
    SearchEngVM -.->|"SearchEngineUiState"| SearchEngUI
    SearchEngVM --> WebSearch
    WebSearch -.->|"SearchState"| SearchEngVM

    ScreenCredUI --> ScreenCredVM
    ScreenCredVM -.->|"ScreenCredentialUiState"| ScreenCredUI
    ScreenCredVM --> ScreenCreds
    ScreenCreds -.->|"CredentialStatus"| ScreenCredVM

    BackupConnUI --> BackupConnVM
    BackupConnVM -.->|"BackupConnectionUiState"| BackupConnUI
    BackupConnVM --> BackupCfg

    AppInfoUI --> AppInfoVM
    AppInfoVM -.->|"AppInformationUiState"| AppInfoUI
    AppInfoVM --> AppVer
    AppInfoVM --> SysMonitor
    SysMonitor --> ProcMon
    SysMonitor --> DiskMon
    ProcMon --> TargetApps
    DiskMon --> LinuxEnv
    DiskMon --> LinuxData
    DiskMon --> CredData
    DiskMon --> DeviceDir
    DiskMon --> SchedFile
    DiskMon --> NoBackupDir
    DiskMon --> CacheDir
    DiskMon --> SharedPrefs
    DiskMon --> TargetApps

    AdbSetupUI --> AdbSetupVM
    AdbSetupUI --> TargetApps
    AdbSetupVM -.->|"AdbSetupUiState"| AdbSetupUI
    DeviceCtrl -.->|"DeviceState"| AdbSetupVM
    AdbSetup -.->|"AdbSetupState"| AdbSetupVM
    AdbPairing -.->|"PairingStatus"| AdbSetupVM

    AppPerms -.->|"AppPermissionState"| Readiness
    Providers -.->|"ProviderState"| Readiness
    WebSearch -.->|"SearchState"| Readiness
    ScreenCreds -.->|"CredentialStatus"| Readiness
    DeviceCtrl -.->|"DeviceState"| Readiness
    WebSearch --> SearchCat

    ProjectMgr --> ProjectRepo
    ProjectMgr --> SessionReg
    ProjectMgr --> Schedule
    ProjectMgr --> ProjectChats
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

    ConvSession --> PiGateway
    PiGateway -.->|"SessionEvent"| ConvSession
    ConvSession --> ConvLease
    ConvLease -.->|"ConversationDeviceLeaseState"| ConvSession
    ConvLease --> DeviceCtrl
    DeviceCtrl -.->|"DeviceState"| ConvLease
    PiGateway --> AgentHost
    AgentHost -.->|"SessionEvent"| PiGateway

    Providers --> ProviderCmds
    ProviderCmds --> ProviderWorker
    Providers --> ProviderWorker
    ProviderWorker --> ProviderTimeout
    ProviderWorker -.->|"ProviderWorkState"| Providers
    ProviderCatalog -.->|"ProviderCatalogData"| Providers
    ProviderCatalog -.->|"ProviderCatalogData"| ProviderWorker
    ProviderWorker --> ProviderCatalog
    ProviderWorker --> ProjectChats
    ProviderWorker --> SessionReg
    ProviderWorker --> DeviceCtrl
    ProviderWorker --> AgentHost
    AgentHost -.->|"ProviderEvent"| ProviderWorker

    BackupCfg --> NoBackupDir
    Backup --> BackupCfg
    Backup --> SessionReg
    Backup --> BackupFilesNode
    Backup --> BackupArch
    Backup --> BackupSftpNode
    BackupFilesNode --> CacheDir
    BackupArch --> AgentStorageNode
    BackupArch --> ProjectStoreNode
    BackupArch --> ChatIdentity
    BackupArch --> LinuxData
    BackupArch --> CacheDir
    BackupSftpNode --> CacheDir
    BackupSftpNode --> NoBackupDir
    BackupSftpNode --> RemoteSftp

    RecoveryRecv --> AdbSetup
    RecoveryRecv --> SessionSvc
    SessionSvc --> AgentHost
    SessionSvc --> ProjectChats
    SessionSvc --> Providers
    SessionSvc --> ScreenCreds
    SessionSvc --> DeviceCtrl
    ProjectChats -.->|"ProjectChatsState"| SessionSvc
    Providers -.->|"ProviderState"| SessionSvc
    DeviceCtrl -.->|"DeviceState"| SessionSvc
    AdbSetup -.->|"AdbSetupState"| SessionSvc

    ScheduleRecv --> ScheduleSvc
    ScheduleRecv --> Schedule
    ScheduleRecv --> Installer
    ScheduleSvc --> Schedule
    ScheduleSvc --> AdbSetup
    Schedule --> Alarms
    Alarms --> ScheduleRecv
    Schedule --> ProjectRepo
    Schedule --> SessionReg
    Schedule --> ProjSession
    Schedule --> LinuxProc
    Schedule --> DeviceCtrl
    Schedule --> SchedFile

    PairingSvc --> AdbSetup
    PairingSvc --> AdbPairing
    PairingSvc --> TargetApps
    AdbPairing -.->|"PairingStatus"| PairingSvc
    AdbPairing --> AdbSetup
    AdbSetup -.->|"AdbSetupState"| AdbPairing
    AdbConn -.->|"AdbConnectionState"| AdbPairing
    AdbSetup --> AdbDisc
    AdbDisc -.->|"Discovery endpoints"| AdbSetup
    AdbDisc --> TargetApps
    AdbSetup --> AdbConn
    AdbSetup --> TargetApps
    AdbConn -.->|"AdbConnectionState"| AdbSetup
    AdbSetup --> SharedPrefs
    AdbSetup --> AdbIdentity
    AdbSetup -.->|"AdbSetupState"| DeviceCtrl
    AdbConn -.->|"AdbConnectionState"| DeviceCtrl
    DeviceCtrl --> OwnerPolicies
    DeviceCtrl --> AdbBackend
    DeviceCtrl --> HiddenAppsNode
    AdbBackend --> OwnerPolicies
    AdbBackend --> Frames
    AdbBackend --> ScreenUnlock
    AdbBackend --> HiddenAppsNode
    AdbBackend --> InputLeases
    AdbBackend --> DeviceDir
    ScreenUnlock --> ScreenCreds
    ScreenUnlock --> ScreenStatusNode
    ScreenStatusNode --> TargetApps
    ScreenUnlock --> HiddenAppsNode
    HiddenAppsNode --> OwnerPolicies
    HiddenAppsNode --> AdbConn
    AdbConn --> InputLeases
    AdbConn --> AdbIdentity
    AdbIdentity --> NoBackupDir
    InputProvider --> InputSession
    InputProvider --> InputLeases
    InputProvider --> SharedPrefs
    InputSession --> InputLeases
    InputSession --> InputMethod
    InputMethod --> InputSession
    InputMethod --> TargetApps

    AgentHost --> DeviceCtrl
    AgentHost --> LinuxProc
    AgentHost --> AgentStorageNode
    LinuxProc -.->|"HostEnvelope JSON"| AgentHost
    LinuxProc --> Installer
    LinuxProc --> AgentStorageNode
    LinuxProc --> ProcGroups
    ProcGroups -.->|"HostEnvelope JSON"| LinuxProc
    LinuxProc --> DeviceCtrl
    LinuxProc --> SocketSrv
    LinuxProc --> LinuxEnv
    LinuxProc --> LinuxData
    LinuxProc --> CredData
    LinuxProc --> DeviceDir
    LinuxProc --> CacheDir
    Installer --> AgentStorageNode
    Installer --> LinuxEnv
    AgentStorageNode --> LinuxData

    SocketSrv --> DeviceDir
    SocketSrv --> CmdRouter
    CmdRouter --> DeviceCtrl
    CmdRouter --> HiddenAppsNode
    CmdRouter --> WebSearch
    CmdRouter --> UserNotif
    CmdRouter --> ProjCmds
    CmdRouter --> Schedule
    ProjCmds --> ProjectMgr
    UserNotif --> ProjectStoreNode

    AppPerms --> SharedPrefs
    AppPerms --> TargetApps
    TargetApps -.->|"AppOpsManager callbacks"| AppPerms
    WebSearch --> NoBackupDir
    ScreenCreds --> NoBackupDir

    ProcGroups --> HostMjs
    HostMjs -.->|"HostEnvelope JSON"| ProcGroups
    ProcGroups --> ShellProc
    HostMjs --> LinuxData
    HostMjs --> ConvWorker
    ConvWorker -.->|"SessionEvent JSON"| HostMjs
    ConvWorker --> PiDurable
    ConvWorker --> LinuxData
    ConvWorker --> CredData
    PiDurable -.->|"Durable session events"| ConvWorker
    HostMjs --> SettingsWorker
    SettingsWorker -.->|"ProviderEvent JSON"| HostMjs
    SettingsWorker --> ModelRuntimeNode
    SettingsWorker --> LinuxData
    SettingsWorker --> CredData
    ModelRuntimeNode -.->|"Auth callbacks"| SettingsWorker
    PiDurable --> RemoteApis
    ModelRuntimeNode --> RemoteApis
    ShellProc --> RemoteApis
    PiDurable --> SocketSrv
    ShellProc --> SocketSrv
    PiDurable --> LinuxData
    PiDurable --> CredData
    PiDurable --> DeviceDir
    ModelRuntimeNode --> CredData
    ShellProc --> LinuxData
    ShellProc --> DeviceDir

    AdbConn --> HiddenServer
    HiddenServer -.->|"ready / failed / takeover events"| AdbConn
    HiddenServer --> HiddenDisplayCtrl
    HiddenDisplayCtrl -.->|"takeover events"| HiddenServer
    HiddenServer --> HiddenTasksNode
    HiddenServer --> HiddenCaptureNode
    HiddenServer --> HiddenInputCtrl
    HiddenServer --> ScreenUnlockHelper
    HiddenServer --> InstalledAppsNode
    HiddenServer --> TargetApps
    HiddenDisplayCtrl --> HiddenPool
    HiddenDisplayCtrl --> HiddenTargetNode
    HiddenDisplayCtrl --> HiddenTasksNode
    HiddenDisplayCtrl --> TargetApps
    HiddenTargetNode --> TargetApps
    HiddenTasksNode --> TargetApps
    HiddenCaptureNode --> HiddenDisplayCtrl
    HiddenCaptureNode --> HiddenTargetNode
    HiddenCaptureNode --> TargetApps
    HiddenInputCtrl --> HiddenTasksNode
    HiddenInputCtrl --> HiddenDisplayCtrl
    HiddenInputCtrl --> InputProvider
    HiddenInputCtrl --> TargetApps
    ScreenUnlockHelper --> Keyguard
    Keyguard --> TargetApps
    InstalledAppsNode --> TargetApps

    legend
        --> Control flow
        -.-> State flow
    end
```

## Component responsibilities

| Component | Layer | Responsibility |
| --- | --- | --- |
| `MainActivity` / `App` navigation | UI | Hosts the top-level Compose `NavDisplay` back stack, forwards notification chat intents as `navigationRequests`, binds `AdbSetupViewModel` permission checks and `AdbPairingService` launch actions, toggles provider UI visibility, resumes scheduled alarms, and starts `SessionService`. |
| `MainScreen` / `NewProjectDialog` / `ChatScreen` / `AdbSetupScreen` | UI | Top-level Compose screens and dialog rendered by `App` navigation. |
| `Settings` navigation (`SettingsScreen`) | UI | Nested Compose `NavDisplay` routing across the 15 settings screens and dialogs (`SettingsHomeScreen`, `ProvidersScreen`, `ProviderMethodsDialog`, `ProviderSetupDialog`, `ProviderSelectionScreen`, `ProviderEditorScreen`, `ProviderAuthScreen`, `DefaultModelScreen`, `DeviceControlScreen`, `SearchScreen`, `SearchCatalogueScreen`, `SearchEngineScreen`, `ScreenCredentialScreen`, `BackupConnectionScreen`, `AppInformationScreen`). |
| `MainViewModel` / `NewProjectViewModel` / `ChatRouteViewModel` / `ChatViewModel` / `AdbSetupViewModel` | ViewModel | Per-screen ViewModels combining stateful dependencies into screen UI state and forwarding user actions. |
| `SettingsHomeViewModel` / `ProvidersViewModel` / `ProviderDialogViewModel` / `ProviderSelectionViewModel` / `ProviderEditorViewModel` / `ProviderAuthViewModel` / `DefaultModelViewModel` / `DeviceControlViewModel` / `SearchViewModel` / `SearchCatalogueViewModel` / `SearchEngineViewModel` / `ScreenCredentialViewModel` / `BackupConnectionViewModel` / `AppInformationViewModel` | ViewModel | Per-screen settings ViewModels exposing settings UI state and issuing commands to stateful components and gateways. |
| `SessionService` | Service | Foreground service that retains `AgentHostGateway`, restores/unloads `ProjectChats`, loads provider settings, initializes `ScreenCredentials`, updates the ongoing status notification, and handles notification stop actions for device control. |
| `ScheduleReceiver` / `ScheduleService` | Service | BroadcastReceiver and foreground service that restore alarms, refresh PRoot timezones via `AgentInstaller`, await `AndroidAdbSetup` for scheduled intents, and execute scheduled Pi turns, PRoot bash shells, or virtual-display Android intents under a WakeLock. |
| `DeviceControlRecoveryReceiver` / `AdbPairingService` | Service | Recovers wireless ADB auto-connect after boot or app update and drives wireless ADB pairing via a RemoteInput notification and Developer options. |
| `DeviceSocketServer` / `DeviceCommandRouter` / `ProjectCommands` | Service | Serves Unix domain socket `filesDir/device-control/control.sock` for PRoot processes (enforcing same-UID peer credentials) and routes `apps`, `search-config`, `notification`, `projects`, `schedule`, and device control commands. |
| `AdbInputProvider` / `AdbInputMethod` | Service | Exported `ContentProvider` (`AdbInputProvider`, UID 2000 gated) and `InputMethodService` (`AdbInputMethod`) for focused-app text entry. |
| `CreateProject` / `ProjectManager` / `StoredProjectRepository` | Stateful | Manages project creation, selection, deletion, and folder-to-session ID mapping, publishing `ProjectsState`. |
| `ChatRouteRegistry` / `DefaultChatRoute` / `DictationSession` | Stateful | Coordinates active chat route readiness, project selection, draft-command locking (`ChatRouteState`), and offline dictation lifecycle (`DictationState` and `DictationTranscript`). |
| `ProjectChats` / `ProjectSessionRegistry` / `ProjectSession` / `ConversationSession` / `ConversationDeviceLease` | Stateful | Tracks selected and active project sessions, backup and project-change reservations, drafts, idle unload, scheduled turns, conversation state, and per-conversation device leases. |
| `ScheduleTasks` | Stateful | Persists one-shot and cron tasks in `filesDir/scheduled-tasks.json`, tracks scheduled run state, and schedules execution. |
| `SetupReadiness` / `AppPermissions` / `StoredWebSearch` / `ScreenCredentials` / `BackupSettings` | Stateful | Publishes setup readiness (`SetupStatus`), Android permission state (`AppPermissionState`), web search configuration (`SearchState`), encrypted screen lock status (`CredentialStatus`), and SFTP backup configuration (`BackupSettingsState`). |
| `ProviderModelsClient` / `ProviderCatalogRepository` / `ProviderCatalogCommands` / `ProviderWorker` | Stateful | Orchestrates provider catalog queries, refreshes, default model/effort updates, and interactive OAuth/API-key sign-in flows, publishing `ProviderState`, `ProviderCatalogData`, `ProviderWorkState`, and `ProviderAuthState` / `AuthPrompt` callbacks. |
| `AdbPairing` / `AndroidAdbSetup` / `AndroidDeviceControl` / `DeviceOwnerPolicies` / `AdbConnection` / `AdbInputSession` | Stateful | Manages wireless ADB pairing status, auto-connect state, single-owner device control leases, owner display policies, wireless ADB helper connection state, and IME session generation. |
| `ProjectStore` / `ChatIdentityStore` / `FolderSessionIds` / `AndroidScheduleAlarms` | Gateway | Persists project metadata and `AGENTS.md` files, open-chat UUIDs, folder-to-session mappings, and `AlarmManager` exact alarms. |
| `AndroidMicrophonePermission` / `AndroidDictationRecognizer` / `CameraCaptures` / `StoredChatImages` / `ChatAttachmentStore` | Gateway | Wraps Android microphone permission checks, on-device `SpeechRecognizer`, temporary camera JPEGs, image decoding/import, and content-addressed attachment file storage. |
| `PiSessionGateway` / `AgentHostGateway` / `LinuxProcesses` / `AndroidProcessGroups` / `AgentInstaller` / `AgentStorage` | Gateway | Extracts and verifies PRoot environments, manages `filesDir/linux/data` and `installation.lock`, builds PRoot invocations, supervises OS process groups and stdio streams, and multiplexes worker JSON-line RPCs. |
| `AndroidProviderInteraction` / `ProviderIdleTimeout` / `SearchEngineCatalogue` / `UserNotifications` | Gateway | Opens browser URLs and writes clipboard text for provider auth, schedules provider worker idle disconnect, loads bundled search engine assets, and posts Android notifications. |
| `ProjectBackup` / `BackupFiles` / `BackupArchive` / `BackupSftp` | Gateway | Allocates temporary archive files in `cacheDir`, builds WAL-checkpointed zip archives excluding credential files, and uploads them via SFTP with TOFU host-key verification. |
| `AndroidAppVersion` / `DeviceSystemMonitor` / `ProcessMonitor` / `DiskMonitor` | Gateway | Reads build version, `/proc/<pid>` RSS snapshots, and app storage/APK disk breakdown. |
| `AdbDiscovery` / `AdbIdentityStore` / `DeviceAdbBackend` / `ScreenshotFrames` / `ScreenUnlockService` / `ScreenStatus` / `HiddenApps` / `AdbInputLeases` | Gateway | Discovers mDNS wireless ADB endpoints, loads PKCS12 TLS keys, runs screenshot capture and coordinate mapping, checks keyguard/display state and performs physical unlock, manages virtual/physical display RPCs, and tracks IME input leases. |
| `HiddenAppServer` | Service (UID 2000) | Shell-process TCP JSON RPC server under `/data/local/tmp/mybot-device-control-<userId>.lock` dispatching display, capture, input, unlock, and app-list commands. |
| `HiddenDisplayPool` / `HiddenTarget` | Stateful (UID 2000) | Tracks virtual display ownership/generation (`HiddenDisplayPool`) and per-display task, frame, and takeover state (`HiddenTarget`). |
| `HiddenDisplayController` / `HiddenTasks` / `HiddenCapture` / `HiddenInputController` / `ScreenUnlock` / `AndroidKeyguard` / `InstalledApps` | Gateway (UID 2000) | Controls Android `VirtualDisplay` surfaces, `ActivityTaskManager` tasks, screenshot capture, gesture/key injection and `AdbInputProvider` Binder calls, keyguard unlocking, and `PackageManager` queries. |
| `host.mjs` / `worker.mjs` / `Pi durable session` / `settings-worker.mjs` / `ModelRuntime` | Runtime | Node.js host inside PRoot initializing `/workspace/AGENTS.md` and multiplexing durable Pi conversation workers (`@earendil-works/pi-durable`, coding tools, extensions, skills) and provider settings workers (`ModelRuntime`, `SettingsManager`). |

## Main flows

1. **Startup and readiness:** `AndroidAdbSetup` starts auto-connect and `DeviceSocketServer` binds its Unix domain socket when the process launches. `MainActivity` starts `SessionService`, marks provider UI visible, and resumes `ScheduleTasks`. `SessionService` retains `AgentHostGateway`, restores the selected chat, loads provider catalogs, and initializes `ScreenCredentials`. `MainViewModel` loads `StoredWebSearch`. `SetupReadiness` aggregates permissions, provider, device control, screen credential, and search states to unlock `MainScreen` and chat routes.
2. **Interactive chat and streaming:** Opening open chat or a project routes through `App` -> `ChatScreen` -> `ChatRouteViewModel` -> `ChatRouteRegistry` / `DefaultChatRoute` -> `ProjectChats` -> `ProjectSessionRegistry` -> `ProjectSession` -> `ConversationSession` -> `PiSessionGateway` -> `AgentHostGateway` -> `LinuxProcesses` -> `AndroidProcessGroups` -> `host.mjs` -> `worker.mjs` -> `Pi durable session`. Prompt submit/steer/stop/clear actions flow from `ChatScreen` -> `ChatViewModel` (acquiring `DefaultChatRoute`'s draft lock, and integrating `DictationSession`, `CameraCaptures`, and `StoredChatImages`) -> `ProjectSession` -> `ConversationSession` -> `PiSessionGateway` -> `AgentHostGateway` -> `LinuxProcesses` -> `AndroidProcessGroups` -> `host.mjs` -> `worker.mjs` -> `Pi durable session`, while durable snapshots and streaming updates flow back as `HostEnvelope` / `SessionEvent` / `ConversationState` / `ProjectSessionState` / `ChatUiState`. `ChatScreen` renders attachment and tool screenshot images via Coil and `ChatAttachmentStore`.
3. **Agent skills and phone control:** `Pi durable session` (via its `phone` tool extension and skill scripts) and scheduled bash shells send JSON requests over `/device-control/control.sock` to `DeviceSocketServer` -> `DeviceCommandRouter`. Project (`ProjectCommands`), schedule, notification, and `search-config` requests execute inside the Android process (with `search.mjs` then calling remote web-search APIs from PRoot); `apps` validates `AndroidDeviceControl.displayPolicy` and routes through `HiddenApps` -> `AdbConnection` -> `HiddenAppServer` -> `InstalledApps`; `status` is answered directly by `AndroidDeviceControl`; `release` clears ownership via `HiddenApps.release` and `DeviceAdbBackend.forget`; other phone actions pass through `AndroidDeviceControl` -> `DeviceAdbBackend` (calling `ScreenUnlockService` for physical display access and `AdbInputLeases` for text entry) -> `HiddenApps` -> `AdbConnection` -> `HiddenAppServer` (`HiddenDisplayController`, `HiddenCapture`, `HiddenInputController`, `ScreenUnlock`). For text entry, `HiddenInputController` calls `AdbInputProvider`, which delegates through `AdbInputSession` and `AdbInputLeases` to `AdbInputMethod`.
4. **Provider configuration and authentication:** Provider settings screens (`ProvidersScreen`, `ProviderMethodsDialog`, `ProviderSetupDialog`, `ProviderSelectionScreen`, `ProviderEditorScreen`, `ProviderAuthScreen`, `DefaultModelScreen`) and their ViewModels call `ProviderModelsClient` -> `ProviderCatalogCommands` -> `ProviderWorker`, which opens a `settings = true` worker thread (`settings-worker.mjs` -> `ModelRuntime`) in `AgentHostGateway`. Interactive OAuth and API-key prompts stream `ProviderAuthState` and `AuthPrompt` callbacks directly from `ProviderWorker` through `AuthenticationInteraction` to `ProviderEditorViewModel` and `ProviderAuthViewModel`, returning user answers, updating `/credentials`, and publishing refreshed `ProviderCatalogData` via `ProviderCatalogRepository`.
5. **Scheduled tasks:** Agents register tasks through `DeviceCommandRouter` -> `ScheduleTasks`, which persists `scheduled-tasks.json` and arms `AndroidScheduleAlarms`. When an alarm fires, `ScheduleReceiver` launches `ScheduleService`, which claims and runs the task as a scheduled Pi turn (`ProjectSession.runScheduled`), a PRoot bash shell (`LinuxProcesses.prepareShell`), or a virtual-display intent (`AndroidAdbSetup.awaitConnection` then `AndroidDeviceControl.scheduledIntent`). On timezone changes, `ScheduleReceiver` refreshes PRoot timezones via `AgentInstaller.refreshTimezones()` and restores alarms.
6. **Wireless ADB pairing and recovery:** `AdbSetupScreen` triggers `AdbSetupViewModel`, which invokes the `MainActivity`-bound callback to start `AdbPairingService`; the service opens Developer options and collects the 6-digit code via notification RemoteInput. `AdbPairing` uses `AndroidAdbSetup` (`AdbDiscovery` and `AdbIdentityStore`) to discover, pair, and connect `AdbConnection`, bootstrapping `HiddenAppServer`. On reboot or app update, `DeviceControlRecoveryReceiver` starts `AndroidAdbSetup` and, when auto-connect is enabled, launches `SessionService` (`RECOVER_DEVICE_CONTROL`) to keep the process alive while reconnecting.
7. **SFTP backup:** From `SettingsHomeScreen`, `SettingsHomeViewModel` invokes `ProjectBackup`, which loads `BackupSettings`, allocates a temporary file in `cacheDir` via `BackupFiles`, reserves idle sessions through `ProjectSessionRegistry`, archives `projects.json` (from `ProjectStore` and `ChatIdentityStore`), `sessions`, `projects`, and `workspace` via `BackupArchive` (checkpointing SQLite WAL databases and stripping credential-named files under `sessions/`), and uploads the archive via `BackupSftp` to the configured SFTP host using TOFU-pinned host keys in `noBackupFilesDir/backup-known-hosts`.

## Persistent data

| Location | Purpose |
| --- | --- |
| `filesDir/linux/environments/<id>-<abi>` | Extracted and verified PRoot Linux rootfs installed and timezone-synced by `AgentInstaller`. |
| `filesDir/linux/installation.lock` | File lock coordinating `AgentStorage`, `AgentInstaller`, and `ProjectStore` storage preparation. |
| `filesDir/linux/data` (`projects`, `workspace`, `sessions`, `home`, `tmp`; mounted as `/projects`, `/workspace`, `/sessions`, `/root`, `/tmp`) | Project folders, open-chat workspace, per-conversation SQLite durable sessions, `sessions/folders.json` (`FolderSessionIds`), `sessions/<id>/attachments/` (`ChatAttachmentStore`), Linux home, and temp dir. |
| `filesDir/pi/agent` (`/credentials`) | Pi `auth.json`, `models.json`, `models-store.json`, and `settings.json` used by `Pi durable session` and `ModelRuntime`. |
| `filesDir/device-control` (`/device-control`) | Unix domain socket `control.sock` and temporary captured PNG screenshots (`screenshots/capture-*.png`). |
| `filesDir/scheduled-tasks.json` | Scheduled task definitions, schedules, and run history managed by `ScheduleTasks`. |
| `noBackupFilesDir/screen-credential` | AES-GCM encrypted screen lock credential (key stored in `AndroidKeyStore`) managed by `ScreenCredentials`. |
| `noBackupFilesDir/search.json` | Configured web search engines, default selection, and API keys managed by `StoredWebSearch`. |
| `noBackupFilesDir/adb-identity.p12` | Self-signed RSA PKCS12 keypair used for wireless ADB pairing and TLS connections (`AdbIdentityStore`). |
| `noBackupFilesDir/backup-connection.json` & `backup-known-hosts` | SFTP backup server configuration and TOFU host key store. |
| `SharedPreferences` (`linux-projects`, `agent-environment`, `adb`, `permission-requests`, `adb-input-recovery`) | Project index and selection, default open-chat session ID, ADB auto-connect toggle, requested permission history, and IME/focus recovery state. |
| `cacheDir` (`camera-*.jpg`, `image-import-*.tmp`, `image-encode-*.tmp`, `run-images/`, `backup-*.zip`, `backup-stage-*`, `PROOT_TMP_DIR`) | Transient camera captures (shared via `FileProvider`), image import staging, run-image lookup, backup archive staging, and PRoot temp files. |

## Source entry points

- [Manifest](../androidApp/src/main/AndroidManifest.xml)
- [Application](../androidApp/src/main/kotlin/com/zoffl/mybot/MyBotApplication.kt)
- [DI modules](../androidApp/src/main/kotlin/com/zoffl/mybot/di/)
- [Activity](../androidApp/src/main/kotlin/com/zoffl/mybot/MainActivity.kt)
- [Compose UI and navigation](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/App.kt)
- [Settings navigation and screens](../androidApp/src/main/kotlin/com/zoffl/mybot/ui/settings/SettingsScreen.kt)
- [Stateful domain layer](../androidApp/src/main/kotlin/com/zoffl/mybot/stateful/)
- [Services and servers](../androidApp/src/main/kotlin/com/zoffl/mybot/service/)
- [Gateways](../androidApp/src/main/kotlin/com/zoffl/mybot/gateway/)
- [Node runtime host and workers](../scripts/runtime/environment/)
- [Agent skills](../agent/.agents/skills/)
