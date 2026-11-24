--------------------------- MODULE PiSessionStartup ---------------------------
CONSTANTS WaitForInstall, WaitForGateway, RequireNonblankSessionId,
          MatchRequestId, MatchResponseType, RequireSuccessfulReply,
          PublishGatewayReady, PublishSession, RenderSession
VARIABLE state

Init ==
    state = [installation |-> "Installing",
             startup |-> "WaitingForInstall",
             hostReady |-> FALSE,
             validSessionId |-> FALSE,
             replyConfirmed |-> FALSE,
             actualFailure |-> FALSE,
             gateway |-> "Starting",
             sessionResult |-> "Waiting",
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
    /\ state' = [state EXCEPT !.startup = "WaitingForHost"]

ReadHostReady ==
    /\ state.startup = "WaitingForHost"
    /\ state' = [state EXCEPT !.startup = "HostReady", !.hostReady = TRUE]

StartupFailed ==
    /\ state.startup \in {"Launching", "WaitingForHost"}
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PublishPiReady ==
    /\ state.startup = "HostReady"
    /\ state' = [state EXCEPT
                    !.startup = "Running",
                    !.gateway = IF PublishGatewayReady THEN "Ready" ELSE state.gateway]

PiProcessExited ==
    /\ state.startup = "Running"
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PublishPiUnavailable ==
    /\ state.startup = "Finished"
    /\ state.gateway # "Unavailable"
    /\ state' = [state EXCEPT !.gateway = "Unavailable"]

RequestSession ==
    /\ state.sessionResult = "Waiting"
    /\ state.gateway = "Ready"
    /\ state.startup = "Running"
    /\ state' = [state EXCEPT !.sessionResult = "WaitingForReply"]

ReadGatewayFailure ==
    /\ state.sessionResult = "Waiting"
    /\ \/ state.gateway = "Unavailable"
       \/ state.gateway = "Ready" /\ state.startup = "Finished"
    /\ state' = [state EXCEPT !.sessionResult = "Unavailable"]

RejectPendingGateway ==
    /\ state.sessionResult = "Waiting"
    /\ state.gateway = "Starting"
    /\ ~WaitForGateway
    /\ state' = [state EXCEPT !.sessionResult = "Unavailable"]

FailSessionRequest ==
    state' = [state EXCEPT !.sessionResult = "Unavailable", !.actualFailure = TRUE]

AcceptSession(confirmed, validId) ==
    state' = [state EXCEPT
                !.sessionResult = "Ready",
                !.replyConfirmed = confirmed,
                !.validSessionId = validId]

ReadSessionData(confirmed) ==
    \/ AcceptSession(confirmed, TRUE)
    \/ /\ ~RequireNonblankSessionId
       /\ AcceptSession(confirmed, FALSE)
    \/ FailSessionRequest

ReadSuccessfulSessionReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ ReadSessionData(TRUE)

ReadRejectedSessionReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF RequireSuccessfulReply THEN FailSessionRequest ELSE ReadSessionData(FALSE)

ReadWrongIdReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF MatchRequestId THEN UNCHANGED state ELSE ReadSessionData(FALSE)

ReadWrongTypeReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF MatchResponseType THEN UNCHANGED state ELSE ReadSessionData(FALSE)

SessionRequestFailed ==
    /\ state.sessionResult = "WaitingForReply"
    /\ FailSessionRequest

PublishHome ==
    /\ state.viewModel = "Loading"
    /\ state.sessionResult \in {"Ready", "Unavailable"}
    /\ state' = [state EXCEPT
                    !.sessionResult = "Read",
                    !.viewModel = IF state.sessionResult = "Ready" /\ ~PublishSession
                                  THEN "Loading"
                                  ELSE state.sessionResult]

CollectHome ==
    /\ state.collectedHome # state.viewModel
    /\ state' = [state EXCEPT !.collectedHome = state.viewModel]

HomeLabel ==
    IF state.collectedHome = "Ready" /\ ~RenderSession
    THEN "Loading"
    ELSE state.collectedHome

ShowHome ==
    /\ state.screen # HomeLabel
    /\ state' = [state EXCEPT !.screen = HomeLabel]

Done ==
    /\ state.gateway = "Unavailable"
    /\ state.sessionResult = "Read"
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
    \/ ReadHostReady
    \/ StartupFailed
    \/ PublishPiReady
    \/ PiProcessExited
    \/ PublishPiUnavailable
    \/ RequestSession
    \/ ReadGatewayFailure
    \/ RejectPendingGateway
    \/ ReadSuccessfulSessionReply
    \/ ReadRejectedSessionReply
    \/ ReadWrongIdReply
    \/ ReadWrongTypeReply
    \/ SessionRequestFailed
    \/ PublishHome
    \/ CollectHome
    \/ ShowHome
    \/ Done

ScheduledSteps ==
    /\ WF_state(PublishPiReady)
    /\ WF_state(RequestSession)
    /\ WF_state(ReadSuccessfulSessionReply)
    /\ WF_state(PublishHome)
    /\ WF_state(CollectHome)
    /\ WF_state(ShowHome)

SessionWaitsForPi ==
    state.screen = "Ready" =>
        /\ state.installation = "Ready"
        /\ state.hostReady
        /\ state.validSessionId
        /\ state.replyConfirmed

UnavailableFollowsFailure ==
    state.screen = "Unavailable" => state.actualFailure

CompletedStartupLeadsToSession ==
    (ScheduledSteps /\ <>state.hostReady /\ []~state.actualFailure)
        => <> (state.screen = "Ready")
=============================================================================
