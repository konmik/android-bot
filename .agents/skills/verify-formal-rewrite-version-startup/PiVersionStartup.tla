--------------------------- MODULE PiVersionStartup ---------------------------
CONSTANTS WaitForInstall, WaitForGateway, RequireNonblankVersion,
          RequireStartupReply, MatchStartupId, MatchResponseType,
          RequireSuccessfulReply, PublishGatewayReady, PublishVersion, RenderVersion
VARIABLE state

Init ==
    state = [installation |-> "Installing",
             startup |-> "WaitingForInstall",
             validVersion |-> FALSE,
             replyConfirmed |-> FALSE,
             actualFailure |-> FALSE,
             gateway |-> "Starting",
             versionResult |-> "Waiting",
             viewModel |-> "Loading",
             collectedHome |-> "Loading",
             screen |-> "Loading"]

InstallReady ==
    /\ state.installation = "Installing"
    /\ state' = [state EXCEPT !.installation = "Ready"]

InstallFailed ==
    /\ state.installation = "Installing"
    /\ state' = [state EXCEPT !.installation = "Failed", !.actualFailure = TRUE]

ReadInstalledRuntime ==
    /\ state.startup = "WaitingForInstall"
    /\ state.installation = "Ready"
    /\ state' = [state EXCEPT !.startup = "Launching"]

ReadInstallFailure ==
    /\ state.startup = "WaitingForInstall"
    /\ state.installation = "Failed"
    /\ state' = [state EXCEPT !.startup = "Finished"]

RejectPendingInstall ==
    /\ state.startup = "WaitingForInstall"
    /\ state.installation = "Installing"
    /\ ~WaitForInstall
    /\ state' = [state EXCEPT !.startup = "Finished"]

StartPiProcess ==
    /\ state.startup = "Launching"
    /\ state' = [state EXCEPT !.startup = "SendingRequest"]

SendStartupRequest ==
    /\ state.startup = "SendingRequest"
    /\ state' = [state EXCEPT !.startup = "WaitingForVersion"]

ReadVersionLine ==
    /\ state.startup = "WaitingForVersion"
    /\ state' = [state EXCEPT !.startup = "VersionLineRead", !.validVersion = TRUE]

ReadBlankVersion ==
    /\ state.startup = "WaitingForVersion"
    /\ state' = [state EXCEPT
                    !.startup = IF RequireNonblankVersion THEN "Finished" ELSE "VersionLineRead",
                    !.actualFailure = RequireNonblankVersion]

ReturnVersionWithoutStartupReply ==
    /\ state.startup = "VersionLineRead"
    /\ ~RequireStartupReply
    /\ state' = [state EXCEPT !.startup = "StartupSucceeded"]

ReadSuccessfulStartupReply ==
    /\ state.startup = "VersionLineRead"
    /\ RequireStartupReply
    /\ state' = [state EXCEPT !.startup = "StartupSucceeded", !.replyConfirmed = TRUE]

ReadRejectedStartupReply ==
    /\ state.startup = "VersionLineRead"
    /\ RequireStartupReply
    /\ state' = [state EXCEPT
                    !.startup = IF RequireSuccessfulReply THEN "Finished" ELSE "StartupSucceeded",
                    !.actualFailure = TRUE]

ReadWrongIdReply ==
    /\ state.startup = "VersionLineRead"
    /\ RequireStartupReply
    /\ IF MatchStartupId THEN UNCHANGED state
                        ELSE state' = [state EXCEPT !.startup = "StartupSucceeded"]

ReadWrongTypeReply ==
    /\ state.startup = "VersionLineRead"
    /\ RequireStartupReply
    /\ IF MatchResponseType THEN UNCHANGED state
                           ELSE state' = [state EXCEPT !.startup = "StartupSucceeded"]

StartupFailed ==
    /\ \/ state.startup \in {"Launching", "SendingRequest", "WaitingForVersion"}
       \/ state.startup = "VersionLineRead" /\ RequireStartupReply
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PublishPiReady ==
    /\ state.startup = "StartupSucceeded"
    /\ state' = [state EXCEPT
                    !.startup = "Draining",
                    !.gateway = IF PublishGatewayReady THEN "Ready" ELSE state.gateway]

OutputEnded ==
    /\ state.startup = "Draining"
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PublishPiUnavailable ==
    /\ state.startup = "Finished"
    /\ state.gateway # "Unavailable"
    /\ state' = [state EXCEPT !.gateway = "Unavailable"]

ReadGateway ==
    /\ state.versionResult = "Waiting"
    /\ state.gateway # "Starting"
    /\ state' = [state EXCEPT !.versionResult = state.gateway]

RejectPendingGateway ==
    /\ state.versionResult = "Waiting"
    /\ state.gateway = "Starting"
    /\ ~WaitForGateway
    /\ state' = [state EXCEPT !.versionResult = "Unavailable"]

PublishHome ==
    /\ state.viewModel = "Loading"
    /\ state.versionResult \in {"Ready", "Unavailable"}
    /\ state' = [state EXCEPT
                    !.versionResult = "Read",
                    !.viewModel = IF state.versionResult = "Ready" /\ ~PublishVersion
                                  THEN "Loading"
                                  ELSE state.versionResult]

CollectHome ==
    /\ state.collectedHome # state.viewModel
    /\ state' = [state EXCEPT !.collectedHome = state.viewModel]

HomeLabel ==
    IF state.collectedHome = "Ready" /\ ~RenderVersion
    THEN "Loading"
    ELSE state.collectedHome

ShowHome ==
    /\ state.screen # HomeLabel
    /\ state' = [state EXCEPT !.screen = HomeLabel]

Done ==
    /\ state.gateway = "Unavailable"
    /\ state.versionResult = "Read"
    /\ state.collectedHome = state.viewModel
    /\ state.screen = HomeLabel
    /\ UNCHANGED state

Next ==
    \/ InstallReady
    \/ InstallFailed
    \/ ReadInstalledRuntime
    \/ ReadInstallFailure
    \/ RejectPendingInstall
    \/ StartPiProcess
    \/ SendStartupRequest
    \/ ReadVersionLine
    \/ ReadBlankVersion
    \/ ReturnVersionWithoutStartupReply
    \/ ReadSuccessfulStartupReply
    \/ ReadRejectedStartupReply
    \/ ReadWrongIdReply
    \/ ReadWrongTypeReply
    \/ StartupFailed
    \/ PublishPiReady
    \/ OutputEnded
    \/ PublishPiUnavailable
    \/ ReadGateway
    \/ RejectPendingGateway
    \/ PublishHome
    \/ CollectHome
    \/ ShowHome
    \/ Done

ScheduledSteps ==
    /\ WF_state(PublishPiReady)
    /\ WF_state(ReadGateway)
    /\ WF_state(PublishHome)
    /\ WF_state(CollectHome)
    /\ WF_state(ShowHome)

VersionWaitsForPi ==
    state.screen = "Ready" =>
        /\ state.installation = "Ready"
        /\ state.validVersion
        /\ state.replyConfirmed

UnavailableFollowsFailure ==
    state.screen = "Unavailable" => state.actualFailure

CompletedStartupLeadsToVersion ==
    (ScheduledSteps /\ <>(state.validVersion /\ state.replyConfirmed) /\ []~state.actualFailure)
        => <> (state.screen = "Ready")
=============================================================================
