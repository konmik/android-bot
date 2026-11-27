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
PI_HOST = APP / "gateway/PiHost.kt"
GATEWAY = APP / "gateway/PiGateway.kt"
CHAT = APP / "ui/chat/ChatViewModel.kt"
HOST = REPO / "rewrite/src/main/runtime/pi-host.mjs"
MODEL = "PiSessionStartup"
COMPLETION = "CompletedStartupLeadsToSession"
HOST_EXIT = "HostUnavailableClearsSession"
STARTUP_END = "StartupEnds"
TEMPORAL_PROPERTIES = {COMPLETION, HOST_EXIT, STARTUP_END}
TLC_URL = "https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
TLC_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
REPLY_MATCH = (
    'private fun routeReply(id: String, line: String) {\n'
    '        pending.update { current ->\n'
    '            if (id !in current.requests || current.requests[id] != null) current'
)
REPLY_TYPE = "when (header.type)"
REPLY_DECODE = "appJson.decodeFromString<PiRpcFrame<T>>(line)"
TIMEOUT_RESULT = (
    '}.first()\n'
    '        } ?: Result.Failure("Pi did not reply in time.")'
)
SOURCE_ANCHORS = (
    (GATEWAY, "host.awaitRunning().getOrElse { return Result.Failure(it) }"),
    (GATEWAY, ".flatMap { decodeReply<PiSessionState>(it) }"),
    (GATEWAY, 'frame.data?.let { Result.Success(it) }'),
    (GATEWAY, 'val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.GetState, cwd)'),
    (GATEWAY, 'withTimeoutOrNull(RPC_TIMEOUT) { host.writeLine(appJson.encodeToString(command)) }'),
    (GATEWAY, REPLY_DECODE),
    (PI_HOST, "stdin.flush()"),
    (PI_HOST, "if (current is PiHostState.Unavailable) current else PiHostState.Unavailable(error)"),
    (PI_HOST, 'process.isAlive && failStartup("Pi closed its output before it was ready.")'),
    (HOST, "const entry = await getSession(sessions, cwd);"),
    (HOST, 'send({ type: "ready" });'),
    (CHAT, "pi.openSession(directory).map { directory }"),
    (CHAT, "pi.state.collect { sessions ->"),
)


@dataclass(frozen=True)
class SourceRule:
    flag: str
    file: Path
    original: str
    mutation: str
    property: str

    def enabled(self, source):
        baseline = source.count(self.original)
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
        "WaitForHostState", PI_HOST, "val current = state.first { it != PiHostState.Starting }",
        'val current = state.value.takeUnless { it == PiHostState.Starting }\n'
        '            ?: return Result.Failure("Pi is still starting.")',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "SkipNonRpcOutput", GATEWAY,
        "} catch (_: SerializationException) {\n                    continue\n                }",
        '} catch (_: SerializationException) {\n'
        '                    error = "Invalid Pi RPC output."\n'
        '                    return\n'
        '                }',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "MatchRequestId", GATEWAY, REPLY_MATCH,
        'private fun routeReply(receivedId: String, line: String) {\n'
        '        pending.update { current ->\n'
        '            val id = current.requests.entries.firstOrNull { it.value == null }?.key\n'
        '            if (id == null) current',
        "LateRepliesAreIgnored",
    ),
    SourceRule(
        "MatchResponseType", GATEWAY, REPLY_TYPE,
        "when (if (header.type == PiRpcMessageType.Session) PiRpcMessageType.Response else header.type)",
        "SessionWaitsForPi",
    ),
    SourceRule(
        "RequireSuccessfulReply", GATEWAY, "if (frame.success)",
        "if (true)",
        "SessionWaitsForPi",
    ),
    SourceRule(
        "KeepHostOnTimeout", GATEWAY, TIMEOUT_RESULT,
        '}.first()\n'
        '        } ?: run {\n'
        '            host.stop()\n'
        '            Result.Failure("Pi did not reply in time.")\n'
        '        }',
        "TimeoutKeepsPiAlive",
    ),
    SourceRule(
        "PublishHostRunning", PI_HOST, "if (state.value == PiHostState.Starting && isReady(line))",
        "if (false && isReady(line))",
        COMPLETION,
    ),
    SourceRule(
        "EnforceStartupDeadline", PI_HOST, "withTimeoutOrNull(STARTUP_TIMEOUT) { awaitRunning() } == null",
        "withTimeoutOrNull(Duration.INFINITE) { awaitRunning() } == null",
        STARTUP_END,
    ),
    SourceRule(
        "IgnoreLateReady", PI_HOST, "mutableState.compareAndSet(PiHostState.Starting, PiHostState.Running)",
        "mutableState.value = PiHostState.Running",
        "FailedStartupStaysUnavailable",
    ),
    SourceRule(
        "PublishSession", CHAT,
        "mutableState.update { current ->\n"
        "                    if (current is ChatState.Unavailable) current\n"
        "                    else chatState(directory, sessions, (current as? ChatState.Ready)?.commandError)\n"
        "                }",
        "mutableState.update { ChatState.Loading }",
        COMPLETION,
    ),
    SourceRule(
        "ObserveHostUnavailable", CHAT,
        "connectionError = sessions.error,",
        "connectionError = null,",
        HOST_EXIT,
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
    parser = argparse.ArgumentParser(description="Check the published Pi session state during startup.")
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
