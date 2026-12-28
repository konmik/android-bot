from concurrent.futures import ProcessPoolExecutor
import faulthandler
import io
import os
from pathlib import Path
import sys
import unittest


def make_timed_result(timeout_seconds):
    class TimedResult(unittest.TextTestResult):
        def startTest(self, test):
            super().startTest(test)
            faulthandler.dump_traceback_later(timeout_seconds, exit=True)

        def stopTest(self, test):
            faulthandler.cancel_dump_traceback_later()
            super().stopTest(test)

    return TimedResult


def run_module(args):
    timeout_seconds, root, pattern = args
    checks_dir = Path(root).resolve().parent / "checks"
    if checks_dir.is_dir() and str(checks_dir) not in sys.path:
        sys.path.insert(0, str(checks_dir))
    suite = unittest.defaultTestLoader.discover(root, pattern=pattern)
    stream = io.StringIO()
    result = unittest.TextTestRunner(
        stream=stream,
        resultclass=make_timed_result(timeout_seconds),
        verbosity=0,
    ).run(suite)
    return pattern, result.testsRun, result.wasSuccessful(), stream.getvalue()


if __name__ == "__main__":
    timeout_seconds = int(sys.argv[1])
    roots = sys.argv[2:]
    jobs = []
    for root in roots:
        for path in sorted(Path(root).glob("test_*.py")):
            jobs.append((timeout_seconds, root, path.name))
    workers = min(len(jobs) or 1, os.cpu_count() or 1)
    total_tests = 0
    failed = False
    with ProcessPoolExecutor(max_workers=workers) as executor:
        for _, count, ok, output in executor.map(run_module, jobs):
            total_tests += count
            if not ok:
                failed = True
                if output:
                    sys.stderr.write(output)
    print(f"Ran {total_tests} tests across {len(jobs)} modules")
    sys.exit(1 if failed else 0)
