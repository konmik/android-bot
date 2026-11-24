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
HOME_VIEW_MODEL = APP / "ui/home/HomeViewModel.kt"
HOME_SCREEN = APP / "ui/home/HomeScreen.kt"
MODEL = "PiVersionStartup"
TLC_URL = "https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
TLC_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
VERSION_DECODE = "val ready = appJson.decodeFromString<PiReady>(line)"
VERSION_CHECK = (
    VERSION_DECODE + "\n"
    '                if (ready.version.isBlank()) return@runInterruptible Result.Failure("Pi returned an invalid version.")\n\n'
)
REPLY_CHECK = """                val reply = generateSequence(output::readLine)
                    .map { appJson.decodeFromString<PiRpcReply>(it) }
                    .firstOrNull { it.type == "response" && it.id == STARTUP_REQUEST_ID }
                if (reply?.success == true) Result.Success(ready)
                else Result.Failure(reply?.error ?: "Pi did not confirm it was ready.")"""
REPLY_MATCH = '.firstOrNull { it.type == "response" && it.id == STARTUP_REQUEST_ID }'
REPLY_SUCCESS = "if (reply?.success == true) Result.Success(ready)"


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
        "WaitForInstall", GATEWAY, "PiRuntimeState.Installing -> null",
        'PiRuntimeState.Installing -> Result.Failure("The Pi runtime is still installing.")',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "WaitForGateway", GATEWAY, "PiState.Starting -> null",
        'PiState.Starting -> Result.Failure("Pi is still starting.")',
        "UnavailableFollowsFailure",
    ),
    SourceRule(
        "RequireNonblankVersion", GATEWAY, VERSION_CHECK,
        VERSION_DECODE + "\n\n",
        "VersionWaitsForPi",
    ),
    SourceRule(
        "RequireStartupReply", GATEWAY, REPLY_CHECK,
        "                Result.Success(ready)",
        "VersionWaitsForPi", "val reply = generateSequence(output::readLine)",
    ),
    SourceRule(
        "MatchStartupId", GATEWAY, REPLY_MATCH,
        '.firstOrNull { it.type == "response" }',
        "VersionWaitsForPi", "it.id == STARTUP_REQUEST_ID",
    ),
    SourceRule(
        "MatchResponseType", GATEWAY, REPLY_MATCH,
        ".firstOrNull { it.id == STARTUP_REQUEST_ID }",
        "VersionWaitsForPi", 'it.type == "response"',
    ),
    SourceRule(
        "RequireSuccessfulReply", GATEWAY, REPLY_SUCCESS,
        "if (reply != null) Result.Success(ready)",
        "VersionWaitsForPi",
    ),
    SourceRule(
        "PublishGatewayReady", GATEWAY, "mutableState.update { PiState.Ready(ready.version) }",
        "check(ready.version.isNotBlank())",
        "CompletedStartupLeadsToVersion",
    ),
    SourceRule(
        "PublishVersion", HOME_VIEW_MODEL, "is Result.Success -> HomeState.Ready(version.value)",
        "is Result.Success -> HomeState.Loading",
        "CompletedStartupLeadsToVersion",
    ),
    SourceRule(
        "RenderVersion", HOME_SCREEN, "is HomeState.Ready -> stringResource(R.string.pi_version, current.piVersion)",
        "is HomeState.Ready -> stringResource(R.string.pi_version_loading)",
        "CompletedStartupLeadsToVersion",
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
    reply_rules = {"MatchStartupId", "MatchResponseType", "RequireSuccessfulReply"}
    flags = {}
    for rule in RULES:
        reply_bypassed = rule.flag in reply_rules and not flags["RequireStartupReply"]
        flags[rule.flag] = reply_bypassed or rule.enabled(sources[rule.file])
    return flags


def run_model(sources, scratch, temporal_check=None):
    scratch = Path(tempfile.mkdtemp(prefix="tlc-", dir=scratch))
    flags = source_flags(sources)
    config = (SKILL / f"{MODEL}.cfg").read_text(encoding="utf-8")
    if temporal_check:
        directives = (line.split() for line in config.splitlines())
        properties = [parts for parts in directives if parts and parts[0] in {"PROPERTY", "PROPERTIES"}]
        if properties != [["PROPERTY", temporal_check]]:
            raise SystemExit(f"The mutation run must check {temporal_check} as its sole temporal property.")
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
    temporal = rule.property == "CompletedStartupLeadsToVersion"
    result = run_model(
        {**sources, rule.file: mutated.read_text(encoding="utf-8")},
        scratch,
        temporal_check=rule.property if temporal else None,
    )
    if temporal:
        exit_code, diagnostic = 13, "Error: Temporal properties were violated."
    else:
        exit_code, diagnostic = 12, f"Error: Invariant {rule.property} is violated."
    if result.returncode != exit_code or diagnostic not in result.stdout.splitlines():
        print(result.stdout, end="")
        raise SystemExit(f"{rule.flag}: expected a {rule.property} violation.")
    print(f"{rule.flag} = FALSE: detected {rule.property} violation.")


def main():
    parser = argparse.ArgumentParser(description="Check when the home screen may show Pi's version.")
    parser.add_argument("--mutate", action="store_true", help="Check scratch mutations of Kotlin source.")
    options = parser.parse_args()
    sources = {rule.file: rule.file.read_text(encoding="utf-8") for rule in RULES}
    with tempfile.TemporaryDirectory(prefix="pi-version-startup-") as directory:
        scratch = Path(directory)
        if options.mutate:
            for rule in RULES:
                check_mutation(rule, sources, scratch)
        result = run_model(sources, scratch)
        print(result.stdout, end="")
        return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
