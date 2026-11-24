--------------------------- MODULE PiSessionStartup ---------------------------
CONSTANTS WaitForInstall, WaitForHostState, SkipNonRpcOutput,
          MatchRequestId, MatchResponseType, RequireSuccessfulReply,
          KeepHostOnTimeout, PublishHostRunning, PublishSession,
          ObserveHostUnavailable, RenderSession
VARIABLE state

Init ==
    state = [installation |-> "Installing",
             startup |-> "WaitingForInstall",
             replyConfirmed |-> FALSE,
             actualFailure |-> FALSE,
             requestTimedOut |-> FALSE,
             timeoutRequestedStop |-> FALSE,
             lateReply |-> "None",
             nextRequest |-> "Idle",
             host |-> "Starting",
             sessionResult |-> "Waiting",
             sessionView |-> "Loading",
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
    /\ state' = [state EXCEPT !.startup = "Launched"]

PublishPiRunning ==
    /\ state.startup = "Launched"
    /\ state' = [state EXCEPT
                    !.startup = "Running",
                    !.host = IF PublishHostRunning THEN "Running" ELSE state.host]

ReadNonRpcOutput ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF SkipNonRpcOutput THEN UNCHANGED state
       ELSE state' = [state EXCEPT !.sessionResult = "Unavailable"]

StartupFailed ==
    /\ state.startup = "Launching"
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PiProcessExited ==
    /\ state.startup = "Running"
    /\ state' = [state EXCEPT !.startup = "Finished", !.actualFailure = TRUE]

PublishPiUnavailable ==
    /\ state.startup = "Finished"
    /\ state.host # "Unavailable"
    /\ state' = [state EXCEPT !.host = "Unavailable"]

RequestSession ==
    /\ state.sessionResult = "Waiting"
    /\ state.host = "Running"
    /\ state' = [state EXCEPT !.sessionResult = "Sending"]

WriteSessionRequest ==
    /\ state.sessionResult = "Sending"
    /\ state.startup = "Running"
    /\ state' = [state EXCEPT !.sessionResult = "WaitingForReply"]

ReadHostFailure ==
    /\ state.sessionResult = "Waiting"
    /\ state.host = "Unavailable"
    /\ state' = [state EXCEPT !.sessionResult = "Unavailable"]

RejectPendingHost ==
    /\ state.sessionResult = "Waiting"
    /\ state.host = "Starting"
    /\ ~WaitForHostState
    /\ state' = [state EXCEPT !.sessionResult = "Unavailable"]

FailSessionRequest ==
    state' = [state EXCEPT !.sessionResult = "Unavailable", !.actualFailure = TRUE]

AcceptReplyEnvelope(confirmed) ==
    state' = [state EXCEPT !.sessionResult = "Decoding", !.replyConfirmed = confirmed]

ReadSuccessfulSessionReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ AcceptReplyEnvelope(TRUE)

ReadRejectedSessionReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF RequireSuccessfulReply THEN FailSessionRequest ELSE AcceptReplyEnvelope(FALSE)

ReadWrongIdReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF MatchRequestId THEN UNCHANGED state ELSE AcceptReplyEnvelope(FALSE)

ReadWrongTypeReply ==
    /\ state.sessionResult = "WaitingForReply"
    /\ IF MatchResponseType THEN UNCHANGED state ELSE AcceptReplyEnvelope(FALSE)

SessionRequestFailed ==
    /\ state.sessionResult \in {"Sending", "WaitingForReply", "Decoding"}
    /\ FailSessionRequest

SessionRequestTimedOut ==
    /\ state.sessionResult \in {"Sending", "WaitingForReply"}
    /\ state' = [state EXCEPT
                    !.sessionResult = "Unavailable",
                    !.actualFailure = TRUE,
                    !.requestTimedOut = TRUE,
                    !.timeoutRequestedStop = ~KeepHostOnTimeout,
                    !.startup = IF ~KeepHostOnTimeout /\ state.startup = "Running"
                                THEN "Finished" ELSE state.startup,
                    !.lateReply = IF state.sessionResult = "WaitingForReply"
                                  THEN "Pending" ELSE "None"]

ArriveLateReply ==
    /\ state.lateReply = "Pending"
    /\ state' = [state EXCEPT !.lateReply = "Buffered"]

StartNextRequest ==
    /\ state.requestTimedOut
    /\ state.startup = "Running"
    /\ state.nextRequest = "Idle"
    /\ state' = [state EXCEPT !.nextRequest = "WaitingForReply"]

ReadLateReply ==
    /\ state.nextRequest = "WaitingForReply"
    /\ state.lateReply = "Buffered"
    /\ IF MatchRequestId
       THEN state' = [state EXCEPT !.lateReply = "Ignored"]
       ELSE state' = [state EXCEPT !.lateReply = "Accepted", !.nextRequest = "Ready"]

FinishNextRequest ==
    /\ state.nextRequest = "WaitingForReply"
    /\ \/ /\ state.startup = "Running"
          /\ state.lateReply # "Buffered"
          /\ state' = [state EXCEPT !.nextRequest = "Ready"]
       \/ state' = [state EXCEPT !.nextRequest = "Unavailable"]

DecodeSessionPayload ==
    /\ state.sessionResult = "Decoding"
    /\ state' = [state EXCEPT !.sessionResult = "Ready"]

PublishSessionResult ==
    /\ state.sessionResult \in {"Ready", "Unavailable"}
    /\ state' = [state EXCEPT
                    !.sessionResult = "Read",
                    !.sessionView = IF state.sessionResult = "Ready" /\ ~PublishSession
                                    THEN "Loading"
                                    ELSE state.sessionResult]

HomeProjection ==
    IF ObserveHostUnavailable /\ state.host = "Unavailable"
    THEN "Unavailable"
    ELSE state.sessionView

PublishHome ==
    /\ state.viewModel # HomeProjection
    /\ state' = [state EXCEPT !.viewModel = HomeProjection]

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
    /\ state.host = "Unavailable"
    /\ state.sessionResult = "Read"
    /\ state.viewModel = HomeProjection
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
    \/ PublishPiRunning
    \/ ReadNonRpcOutput
    \/ StartupFailed
    \/ PiProcessExited
    \/ PublishPiUnavailable
    \/ RequestSession
    \/ WriteSessionRequest
    \/ ReadHostFailure
    \/ RejectPendingHost
    \/ ReadSuccessfulSessionReply
    \/ ReadRejectedSessionReply
    \/ ReadWrongIdReply
    \/ ReadWrongTypeReply
    \/ SessionRequestFailed
    \/ SessionRequestTimedOut
    \/ ArriveLateReply
    \/ StartNextRequest
    \/ ReadLateReply
    \/ FinishNextRequest
    \/ DecodeSessionPayload
    \/ PublishSessionResult
    \/ PublishHome
    \/ CollectHome
    \/ ShowHome
    \/ Done

ScheduledSteps ==
    /\ WF_state(PublishPiRunning)
    /\ WF_state(RequestSession)
    /\ WF_state(WriteSessionRequest)
    /\ WF_state(ReadSuccessfulSessionReply)
    /\ WF_state(DecodeSessionPayload)
    /\ WF_state(PublishSessionResult)
    /\ WF_state(PublishHome)
    /\ WF_state(CollectHome)
    /\ WF_state(ShowHome)

SessionWaitsForPi ==
    state.screen = "Ready" =>
        /\ state.installation = "Ready"
        /\ state.replyConfirmed

UnavailableFollowsFailure ==
    state.screen = "Unavailable" => state.actualFailure

TimeoutKeepsPiAlive == ~state.timeoutRequestedStop

LateRepliesAreIgnored ==
    /\ state.lateReply # "Accepted"
    /\ state.requestTimedOut =>
        /\ state.sessionResult \in {"Unavailable", "Read"}
        /\ state.sessionView # "Ready"
        /\ state.screen # "Ready"

CompletedStartupLeadsToSession ==
    (ScheduledSteps /\ <>(state.startup = "Launched") /\ []~state.actualFailure)
        => <> (state.screen = "Ready")

HostUnavailableClearsHome ==
    (WF_state(PublishHome) /\ WF_state(CollectHome) /\ WF_state(ShowHome))
        => ((state.host = "Unavailable") ~> ([](state.screen = "Unavailable")))
=============================================================================
