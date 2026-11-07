from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


root = Path(__file__).resolve().parents[2]
source = root / "androidApp/src/main/kotlin/com/zoffl/mybot/stateful/chat/ConversationState.kt"
report = root / "androidApp/build/test-results/testDebugUnitTest/TEST-com.zoffl.mybot.chat.ConversationStateVerificationTest.xml"
command = [str(root / "gradlew.bat"), ":androidApp:testDebugUnitTest", "--tests",
           "com.zoffl.mybot.chat.ConversationStateVerificationTest", "--console=plain"]


def check(expected_failure=None):
    result = subprocess.run(command, cwd=root, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if not report.is_file():
        raise AssertionError(result.stdout + result.stderr)
    suite = ET.parse(report).getroot()
    failures = {case.attrib["name"] for case in suite.findall("testcase") if case.find("failure") is not None}
    if expected_failure is None:
        if result.returncode != 0 or failures:
            raise AssertionError(result.stdout + result.stderr)
        print(f"PASS: {suite.attrib['tests']} state verification tests", flush=True)
        for output in suite.findall("system-out"):
            if output.text:
                print(output.text.strip(), flush=True)
    elif result.returncode == 0 or expected_failure not in failures:
        raise AssertionError(f"Mutation did not fail {expected_failure}\n{result.stdout}{result.stderr}")


def main():
    original = source.read_bytes()
    text = original.decode("utf-8").replace("\r\n", "\n")
    mutations = [
        ("terminal state revival", 'if (terminal) return ConversationTransition(this)\n        if (event.type == "fatal")',
         'if (false) return ConversationTransition(this)\n        if (event.type == "fatal")',
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
        ("stale cleanup acceptance", "releasing == null || releasing.id != id", "releasing == null",
         "controlCompletionRequiresItsReplyAndMatchingCleanup"),
        ("obsolete control timeout", "waiting == id", "waiting != null",
         "obsoleteControlTimeoutCannotFailAReplacementRequest"),
        ("premature startup completion", 'event.command == "get_messages" && event.success',
         'event.command in setOf("get_state", "get_messages") && event.success',
         "successfulStateResponseAloneDoesNotAdmitPrompts"),
        ("duplicate device release", "ConversationAction.CloseCommands, ConversationAction.ReleaseDevice.takeIf { deviceRegistered }",
         "ConversationAction.CloseCommands, ConversationAction.ReleaseDevice",
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
        ("counter changes after termination", "if (terminal) this else copy(nextCommandId = nextCommandId + 1)",
         "copy(nextCommandId = nextCommandId + 1)",
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
        ("diagnostics change after termination", "if (terminal) this else copy(diagnosticTail", "copy(diagnosticTail",
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
        ("lost command reservation", "copy(control = ConversationControl(id, action), chat =",
         "copy(nextCommandId = 1, control = ConversationControl(id, action), chat =",
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
        ("lost diagnostic text", "copy(control = ConversationControl(id, action), chat =",
         'copy(diagnosticTail = "", control = ConversationControl(id, action), chat =',
         "boundedEventOrdersPreserveTerminalStateAndControlOwnership"),
    ]
    for name, before, _, _ in mutations:
        if text.count(before) != 1:
            raise AssertionError(f"Review mutation target for {name}")
    check()
    try:
        for name, before, after, expected in mutations:
            source.write_bytes(text.replace(before, after).encode("utf-8"))
            check(expected)
            print(f"CAUGHT: {name}", flush=True)
    finally:
        source.write_bytes(original)
    if source.read_bytes() != original:
        raise AssertionError("Original state bytes were not restored")
    check()


if __name__ == "__main__":
    main()
