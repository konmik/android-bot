import argparse
from dataclasses import dataclass
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
from urllib.request import urlretrieve


SKILL = Path(__file__).resolve().parent
REPO = SKILL.parents[2]
APP = REPO / "rewrite/src/main/kotlin/com/zoffl/mybot/app"
GATEWAY = APP / "gateway/PiGateway.kt"
PI_HOST = APP / "gateway/PiHost.kt"
RPC_CONNECTION = APP / "gateway/PiRpcConnection.kt"
HOME_VIEW_MODEL = APP / "ui/home/HomeViewModel.kt"
HOME_SCREEN = APP / "ui/home/HomeScreen.kt"
HOST = REPO / "rewrite/src/main/runtime/pi-host.mjs"
MODEL = "PiSessionStartup"
COMPLETION = "CompletedStartupLeadsToSession"
HOST_EXIT = "HostUnavailableClearsHome"
TEMPORAL_PROPERTIES = {COMPLETION, HOST_EXIT}
TLC_URL = "https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
TLC_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
REPLY_MATCH = 'if (reply.type != "response" || reply.id != requestId) continue'
REPLY_DECODE = "appJson.decodeFromString(PiRpcPayload.serializer(responseSerializer), line).data"
TIMEOUT_RESULT = (
    'return withTimeoutOrNull(RESPONSE_TIMEOUT) { sendAndReadReply(requestId, request) }\n'
    '            ?: Result.Failure("Pi did not reply in time.")'
)
SESSION_DISPLAY = """is HomeState.Ready -> stringResource(
                        R.string.pi_session_details,
                        current.session.sessionId,
                        current.session.sessionName ?: stringResource(R.string.pi_session_unnamed),
                        current.session.sessionFile ?: stringResource(R.string.pi_session_in_memory),
                    )"""
SOURCE_ANCHORS = (
    (RPC_CONNECTION, "exchange(method)"),
    (RPC_CONNECTION, "val requestId = UUID.randomUUID().toString()"),
    (RPC_CONNECTION, "host.writeLine(request).getOrElse { return Result.Failure(it) }"),
    (RPC_CONNECTION, REPLY_DECODE),
    (PI_HOST, "stdin.flush()"),
    (PI_HOST, "mutableState.update { PiHostState.Unavailable(error) }"),
    (GATEWAY, 'rpc.request<PiSessionState>("get_state")'),
    (HOST, "await runRpcMode(runtime);"),
    (HOME_VIEW_MODEL, "val session = pi.getSessionState()"),
    (HOME_VIEW_MODEL, "combine(host.state, queryState, ::homeState)"),
)


@dataclass(frozen=True)
class SourceRule:
    flag: str
    file: Path
    original: str
    mutation: str
    property: str
    retained: str | None = None

    def enabled(self, source):
        baseline = source.count(self.retained or self.original)
        mutated = source.count(self.mutation)
        if (baseline, mutated) in {(1, 0), (0, 1)}:
            return baseline == 1
        raise SystemExit(f"Review {self.file.relative_to(REPO)} and update the {self.flag} model rule.")


RULES = (
    SourceRule(
        "WaitForInstall", PI_HOST, "PiRuntimeState.Installing -> null",
        'PiRuntimeState.Installing -> Result.Failure("The Pi runtime is still installing.")',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "WaitForHostState", RPC_CONNECTION, "val running = host.state.first { it != PiHostState.Starting }",
        'val running = host.state.value.also {\n'
        '            if (it == PiHostState.Starting) return Result.Failure("Pi is still starting.")\n'
        '        }',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "SkipNonRpcOutput", RPC_CONNECTION, "val reply = decodeReply(line) ?: continue",
        'val reply = decodeReply(line) ?: return Result.Failure("Invalid Pi RPC output.")',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "MatchRequestId", RPC_CONNECTION, REPLY_MATCH,
        'if (reply.type != "response") continue',
        "LateRepliesAreIgnored", "reply.id != requestId",
    ),
    SourceRule(
        "MatchResponseType", RPC_CONNECTION, REPLY_MATCH,
        "if (reply.id != requestId) continue",
        "SessionWaitsForPi", 'reply.type != "response"',
    ),
    SourceRule(
        "RequireSuccessfulReply", RPC_CONNECTION, "if (!reply.success)",
        "if (false)",
        "SessionWaitsForPi",
    ),
    SourceRule(
        "KeepHostOnTimeout", RPC_CONNECTION, TIMEOUT_RESULT,
        'return withTimeoutOrNull(RESPONSE_TIMEOUT) { sendAndReadReply(requestId, request) }\n'
        '            ?: run {\n'
        '                host.stop()\n'
        '                Result.Failure("Pi did not reply in time.")\n'
        '            }',
        "TimeoutKeepsPiAlive",
    ),
    SourceRule(
        "PublishHostRunning", PI_HOST, "mutableState.update { PiHostState.Running }",
        "mutableState.update { PiHostState.Starting }",
        COMPLETION,
    ),
    SourceRule(
        "PublishSession", HOME_VIEW_MODEL, "is Result.Success -> HomeState.Ready(session.value)",
        "is Result.Success -> HomeState.Loading",
        COMPLETION,
    ),
    SourceRule(
        "ObserveHostUnavailable", HOME_VIEW_MODEL,
        "): HomeState =\n    if (hostState is PiHostState.Unavailable) HomeState.Unavailable else queryState",
        "): HomeState =\n    queryState",
        HOST_EXIT,
    ),
    SourceRule(
        "RenderSession", HOME_SCREEN, SESSION_DISPLAY,
        "is HomeState.Ready -> stringResource(R.string.pi_session_loading)",
        COMPLETION,
    ),
)


def tlc_jar():
    jar = Path(tempfile.gettempdir()) / "myprivatebot-tla2tools-1.7.4.jar"
    if jar.is_file() and hashlib.sha256(jar.read_bytes()).hexdigest() == TLC_SHA256:
        return jar
    with tempfile.TemporaryDirectory(dir=jar.parent) as directory:
        download = Path(directory) / "tla2tools.jar"
        urlretrieve(TLC_URL, download)
        if hashlib.sha256(download.read_bytes()).hexdigest() != TLC_SHA256:
            raise SystemExit("TLC download failed the SHA-256 check.")
        download.replace(jar)
    return jar


def source_flags(sources):
    for file, expression in SOURCE_ANCHORS:
        if sources[file].count(expression) != 1:
            raise SystemExit(f"Review {file.relative_to(REPO)} and update the startup model.")
    return {rule.flag: rule.enabled(sources[rule.file]) for rule in RULES}


def run_model(sources, scratch, property_name=None):
    scratch = Path(tempfile.mkdtemp(prefix="tlc-", dir=scratch))
    flags = source_flags(sources)
    config = (SKILL / f"{MODEL}.cfg").read_text(encoding="utf-8")
    if property_name:
        directive = "PROPERTY" if property_name in TEMPORAL_PROPERTIES else "INVARIANT"
        target = f"{directive} {property_name}"
        lines = config.splitlines(keepends=True)
        if sum(line.strip() == target for line in lines) != 1:
            raise SystemExit(f"Set {target} exactly once in the checked-in model config.")
        config = "".join(
            line for line in lines
            if not line.lstrip().startswith(("INVARIANT ", "PROPERTY ")) or line.strip() == target
        )
    for flag, enabled in flags.items():
        assignment = f"{flag} = TRUE"
        if config.count(assignment) != 1:
            raise SystemExit(f"Set {assignment} exactly once in the checked-in model config.")
        if not enabled:
            config = config.replace(assignment, f"{flag} = FALSE")
    (scratch / f"{MODEL}.cfg").write_text(config, encoding="utf-8")
    shutil.copyfile(SKILL / f"{MODEL}.tla", scratch / f"{MODEL}.tla")
    return subprocess.run(
        ["java", "-XX:+UseParallelGC", "-jar", str(tlc_jar()), "-workers", "1", MODEL],
        cwd=scratch,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        check=False,
    )


def check_mutation(rule, sources, scratch):
    if sources[rule.file].count(rule.original) != 1:
        raise SystemExit(f"The {rule.flag} mutation needs exactly one matching source block.")
    mutated = scratch / rule.file.name
    mutated.write_text(sources[rule.file].replace(rule.original, rule.mutation), encoding="utf-8")
    result = run_model(
        {**sources, rule.file: mutated.read_text(encoding="utf-8")},
        scratch,
        property_name=rule.property,
    )
    if rule.property in TEMPORAL_PROPERTIES:
        exit_code, diagnostic = 13, "Error: Temporal properties were violated."
    else:
        exit_code, diagnostic = 12, f"Error: Invariant {rule.property} is violated."
    if result.returncode != exit_code or diagnostic not in result.stdout.splitlines():
        print(result.stdout, end="")
        raise SystemExit(f"{rule.flag}: expected a {rule.property} violation.")
    print(f"{rule.flag} = FALSE: detected {rule.property} violation.")


def main():
    parser = argparse.ArgumentParser(description="Check when Home shows the Pi startup session.")
    parser.add_argument("--mutate", action="store_true", help="Check scratch mutations of Kotlin source.")
    options = parser.parse_args()
    files = {file for file, _ in SOURCE_ANCHORS} | {rule.file for rule in RULES}
    sources = {file: file.read_text(encoding="utf-8") for file in files}
    with tempfile.TemporaryDirectory(prefix="pi-session-startup-") as directory:
        scratch = Path(directory)
        if options.mutate:
            for rule in RULES:
                check_mutation(rule, sources, scratch)
        result = run_model(sources, scratch)
        print(result.stdout, end="")
        return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
