from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


root = Path(__file__).resolve().parents[2]
session = "androidApp/src/main/kotlin/com/zoffl/mybot/stateful/chat/ConversationSession.kt"
state = "androidApp/src/main/kotlin/com/zoffl/mybot/stateful/chat/ConversationState.kt"
gateway = "androidApp/src/main/kotlin/com/zoffl/mybot/gateway/runtime/PiSessionGateway.kt"
state_test = "com.zoffl.mybot.chat.ConversationStateVerificationTest"
transition_test = "com.zoffl.mybot.chat.ConversationSessionTransitionsTest"
selectors = [
    state_test,
    transition_test,
    "com.zoffl.mybot.chat.ConversationCommandsTest",
    "com.zoffl.mybot.chat.ConversationProtocolFailureTest",
    "com.zoffl.mybot.chat.ConversationStartupFailureTest",
    "com.zoffl.mybot.runtime.PromptSubmissionTest",
    "com.zoffl.mybot.runtime.PromptTest",
]


def check(selected, expected_failure=None):
    command = [str(root / "gradlew.bat"), ":androidApp:testDebugUnitTest", "--console=plain"]
    reports = []
    for selector in selected:
        command.extend(["--tests", selector])
        report = root / f"androidApp/build/test-results/testDebugUnitTest/TEST-{selector}.xml"
        report.unlink(missing_ok=True)
        reports.append(report)
    result = subprocess.run(command, cwd=root, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if not all(report.is_file() for report in reports):
        raise AssertionError(result.stdout + result.stderr)
    suites = [ET.parse(report).getroot() for report in reports]
    failures = {case.attrib["name"] for suite in suites for case in suite.findall("testcase")
                if case.find("failure") is not None or case.find("error") is not None}
    if expected_failure is not None:
        if result.returncode == 0 or expected_failure not in failures:
            raise AssertionError(f"Mutation did not fail {expected_failure}\n{result.stdout}{result.stderr}")
    else:
        if result.returncode != 0 or failures:
            raise AssertionError(result.stdout + result.stderr)
        print(f"PASS: {sum(int(suite.attrib['tests']) for suite in suites)} conversation contract tests", flush=True)


def main():
    mutations = [
        ("premature startup admission", session, 'event.command == "get_messages" && event.success',
         'event.command in setOf("get_state", "get_messages") && event.success', state_test,
         "successfulStateResponseAloneDoesNotAdmitPrompts"),
        ("missing device cleanup", session,
         "if (current.chat.phase == ChatPhase.Responding && displayed.phase == ChatPhase.Ready) device.finish()",
         "if (current.chat.phase == ChatPhase.Responding && displayed.phase == ChatPhase.Ready) Unit", state_test,
         "closeDefeatsDelayedCleanupCompletion"),
        ("late cleanup publishes after closure", session,
         "        if (state.value.terminal) return\n        update {\n            copy(",
         "        update {\n            copy(", state_test,
         "closeDefeatsDelayedCleanupCompletion"),
        ("initial dependency state ignored", session,
         "ConversationState().withDeviceLease(device.state.value)", "ConversationState()", state_test,
         "deviceAccessUsesTheSameInitialAndObservedProjection"),
        ("terminal dependency update revives device access", state,
         "!terminal && device.requiresAccess", "device.requiresAccess", state_test,
         "terminalFailureRejectsLaterNativeAndDependencyEvents"),
        ("admission failure loses its error", session,
         "val request = gateway.prompt(prompt).getOrElse { fail(it); return false }",
         "val request = gateway.prompt(prompt).getOrElse { return false }", state_test,
         "failedAdmissionDoesNotPublishSubmittedState"),
        ("reply completion bypasses native delivery", gateway,
         "        current.receive?.invoke(event)\n",
         "        resources.scope.launch { current.receive?.invoke(event) }\n", transition_test,
         "stopWaitsForDeviceCleanupAndCloseDefeatsItsLateCompletion"),
    ]
    originals = {path: (root / path).read_bytes() for path in {item[1] for item in mutations}}
    sources = {path: content.decode("utf-8").replace("\r\n", "\n") for path, content in originals.items()}
    for name, path, before, _, _, _ in mutations:
        if sources[path].count(before) != 1:
            raise AssertionError(f"Review mutation target for {name}")
    check(selectors)
    try:
        for name, path, before, after, selector, expected in mutations:
            (root / path).write_bytes(sources[path].replace(before, after).encode("utf-8"))
            try:
                check([selector], expected)
                print(f"CAUGHT: {name}", flush=True)
            finally:
                (root / path).write_bytes(originals[path])
    finally:
        for path, content in originals.items():
            (root / path).write_bytes(content)
    check(selectors)


if __name__ == "__main__":
    main()
