from pathlib import Path
from contextlib import redirect_stdout
import io
import json
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch


CHECKS = Path(__file__).resolve().parents[1] / 'checks'
sys.path.insert(0, str(CHECKS))
import check_inspections


class InspectionCacheTest(unittest.TestCase):
    def scan(self, root, common, module=None):
        root.mkdir(parents=True, exist_ok=True)
        arguments = ['check_inspections.py', '--root', str(root)]
        if module is not None:
            (root / module).mkdir(exist_ok=True)
            arguments.extend(['--module', module])
        with patch.object(sys, 'argv', arguments), \
                patch.object(check_inspections, 'run', return_value=subprocess.CompletedProcess([], 0, stdout=str(common))), \
                patch.object(check_inspections, 'acquire_podman', return_value='podman'), \
                patch.object(check_inspections, 'podman_machine_lock'), \
                patch.object(check_inspections, 'prepare_podman', return_value=('podman', '--connection', 'qodana')), \
                patch.object(check_inspections, 'prepare_image', return_value='inspection-image'), \
                patch.object(check_inspections, 'inspect', return_value=0) as inspection:
            self.assertEqual(0, check_inspections.main())
        return inspection.call_args_list

    def test_root_and_module_scans_do_not_share_writable_caches(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'repository'
            common = root / '.git'
            root_calls = self.scan(root, common)
            module_calls = self.scan(root, common, 'feature')
            self.assertNotEqual(root_calls[0].args[4], module_calls[0].args[4])

    def test_sibling_checkouts_do_not_share_writable_caches(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            common = root / 'repository' / '.git'
            first = self.scan(root / 'first', common, 'feature')
            second = self.scan(root / 'second', common, 'feature')
            self.assertNotEqual(first[0].args[4], second[0].args[4])

    def test_repeated_scans_and_both_passes_reuse_their_scope_cache(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'repository'
            common = root / '.git'
            first = self.scan(root, common, 'feature')
            second = self.scan(root, common, 'feature')
            self.assertEqual(2, len(first))
            self.assertEqual(first[0].args[4], first[1].args[4])
            self.assertEqual(first[0].args[4], second[0].args[4])
            self.assertEqual({'include_tests': True}, first[0].kwargs)
            self.assertEqual({'include_tests': False}, first[1].kwargs)


class InspectionExecutionTest(unittest.TestCase):
    def test_machine_owner_covers_preparation_and_both_passes(self):
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(sys, 'argv', ['check_inspections.py', '--root', directory]), \
                patch.object(check_inspections, 'acquire_podman', return_value='podman'), \
                patch.object(check_inspections, 'podman_machine_lock') as owner, \
                patch.object(check_inspections, 'prepare_podman', return_value=('podman',)) as prepare, \
                patch.object(check_inspections, 'prepare_image', return_value='image') as image, \
                patch.object(check_inspections, 'inspect', return_value=0) as inspection:
            operations = Mock()
            for name, operation in [('owner', owner), ('prepare', prepare), ('image', image), ('inspect', inspection)]:
                operations.attach_mock(operation, name)
            self.assertEqual(0, check_inspections.main())
            self.assertEqual(
                ['owner', 'owner().__enter__', 'prepare', 'image', 'inspect', 'inspect', 'owner().__exit__'],
                [operation[0] for operation in operations.mock_calls],
            )

    def test_scan_failure_releases_the_machine_owner(self):
        failure = RuntimeError('Scan failed')
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(sys, 'argv', ['check_inspections.py', '--root', directory]), \
                patch.object(check_inspections, 'acquire_podman', return_value='podman'), \
                patch.object(check_inspections, 'podman_machine_lock') as owner, \
                patch.object(check_inspections, 'prepare_podman', return_value=('podman',)), \
                patch.object(check_inspections, 'prepare_image', return_value='image'), \
                patch.object(check_inspections, 'inspect', side_effect=failure) as inspection:
            with self.assertRaisesRegex(RuntimeError, 'Scan failed'):
                check_inspections.main()
            self.assertGreaterEqual(inspection.call_count, 1)
            owner.return_value.__exit__.assert_called_once()
            self.assertIs(failure, owner.return_value.__exit__.call_args.args[1])

    def test_machine_owner_waits_until_the_current_scan_finishes(self):
        kernel = Mock()
        kernel.CreateMutexW.return_value = 123
        kernel.WaitForSingleObject.return_value = 0
        kernel.ReleaseMutex.return_value = True
        with patch.object(check_inspections.ctypes, 'WinDLL', return_value=kernel, create=True):
            with check_inspections.podman_machine_lock():
                kernel.WaitForSingleObject.assert_called_once_with(123, 0xFFFFFFFF)
        kernel.ReleaseMutex.assert_called_once_with(123)
        kernel.CloseHandle.assert_called_once_with(123)

    def test_unreachable_running_machine_is_restarted_without_stale_socket(self):
        with tempfile.TemporaryDirectory() as directory:
            socket = Path(directory) / 'qodana-api.sock'
            socket.write_text('')
            inspect_payload = json.dumps([{
                'Name': 'qodana',
                'State': 'running',
                'ConnectionInfo': {'PodmanSocket': {'Path': str(socket)}},
            }])
            list_payload = json.dumps([{'Name': 'qodana'}])
            calls = []

            def fake_run(*args, **kwargs):
                calls.append(args)
                if args[1:3] == ('machine', 'list'):
                    return subprocess.CompletedProcess(args, 0, stdout=list_payload)
                if args[1:3] == ('machine', 'inspect'):
                    return subprocess.CompletedProcess(args, 0, stdout=inspect_payload)
                return subprocess.CompletedProcess(args, 0)

            with patch.object(check_inspections.subprocess, 'run', return_value=subprocess.CompletedProcess([], 125)), \
                    patch.object(check_inspections, 'run', side_effect=fake_run):
                check_inspections.prepare_podman('podman')

            self.assertFalse(socket.exists())
            self.assertEqual([
                ('podman', 'machine', 'list', '--format', 'json'),
                ('podman', 'machine', 'inspect', 'qodana'),
                ('podman', 'machine', 'stop', 'qodana'),
                ('podman', 'machine', 'start', '--update-connection=false', 'qodana'),
                ('podman', '--connection', 'qodana', 'info', '--format', 'json'),
            ], calls)

    def test_stopped_machine_removes_stale_socket_before_starting(self):
        with tempfile.TemporaryDirectory() as directory:
            socket = Path(directory) / 'qodana-api.sock'
            socket.write_text('')
            inspect_payload = json.dumps([{
                'Name': 'qodana',
                'State': 'stopped',
                'ConnectionInfo': {'PodmanSocket': {'Path': str(socket)}},
            }])
            list_payload = json.dumps([{'Name': 'qodana'}])
            calls = []

            def fake_run(*args, **kwargs):
                calls.append(args)
                if args[1:3] == ('machine', 'list'):
                    return subprocess.CompletedProcess(args, 0, stdout=list_payload)
                if args[1:3] == ('machine', 'inspect'):
                    return subprocess.CompletedProcess(args, 0, stdout=inspect_payload)
                return subprocess.CompletedProcess(args, 0)

            with patch.object(check_inspections.subprocess, 'run', return_value=subprocess.CompletedProcess([], 125)), \
                    patch.object(check_inspections, 'run', side_effect=fake_run):
                check_inspections.prepare_podman('podman')

            self.assertFalse(socket.exists())
            self.assertEqual([
                ('podman', 'machine', 'list', '--format', 'json'),
                ('podman', 'machine', 'inspect', 'qodana'),
                ('podman', 'machine', 'start', '--update-connection=false', 'qodana'),
                ('podman', '--connection', 'qodana', 'info', '--format', 'json'),
            ], calls)


class InspectionResultTest(unittest.TestCase):
    def finding(self, level, message, rule_id='TestRule'):
        return {
            'ruleId': rule_id,
            'level': level,
            'message': {'text': message},
            'locations': [{'physicalLocation': {
                'artifactLocation': {'uri': 'androidApp/src/main/kotlin/com/zoffl/android/bot/gateway/runtime/SessionEvent.kt'},
                'region': {'startLine': 3},
            }}],
        }

    def inspect_report(self, results, sanity):
        report = {'version': '2.1.0', 'runs': [{
            'tool': {'driver': {'name': 'Qodana'}},
            'invocations': [{'executionSuccessful': True}],
            'results': results,
            'properties': {'qodana.sanity.results': sanity},
        }]}
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(check_inspections, 'run'), \
                patch.object(check_inspections, 'transfer_source'), \
                patch.object(check_inspections.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)), \
                patch.object(Path, 'read_text', return_value=json.dumps(report)), \
                redirect_stdout(output):
            status = check_inspections.inspect(('podman',), 'image', Path(directory), Path(directory), 'owner', None, include_tests=True)
        return status, output.getvalue()

    def test_sanity_errors_fail_a_completed_analysis(self):
        unresolved = self.finding('error', 'Unresolved reference com.zoffl.android.bot.BuildConfig')
        status, output = self.inspect_report([], [unresolved])
        self.assertEqual(1, status)
        self.assertIn('Unresolved reference com.zoffl.android.bot.BuildConfig', output)
        self.assertIn('Inspections (qodana.yaml): 1 errors, 0 warnings, 0 notes.', output)

    def test_warnings_and_notes_fail_and_print_details(self):
        warning = self.finding('warning', 'Declaration can be private', 'MemberVisibilityCanBePrivate')
        note = self.finding('note', 'Expression can be simplified', 'SimplifyBooleanExpression')
        status, output = self.inspect_report([warning, note], [])
        self.assertEqual(1, status)
        self.assertIn('[MemberVisibilityCanBePrivate] (warning) Declaration can be private', output)
        self.assertIn('[SimplifyBooleanExpression] (note) Expression can be simplified', output)
        self.assertIn('Inspections (qodana.yaml): 0 errors, 1 warnings, 1 notes.', output)

    def test_unchanged_baseline_findings_pass(self):
        unchanged = self.finding('error', 'Existing error')
        unchanged['baselineState'] = 'unchanged'
        status, output = self.inspect_report([unchanged], [unchanged])
        self.assertEqual(0, status)
        self.assertNotIn('Existing error', output)
        self.assertIn('Inspections (qodana.yaml): 0 errors, 0 warnings, 0 notes.', output)

    def test_scan_timeout_raises_runtime_error_and_cleans_up_container(self):
        calls = []

        def fake_subprocess_run(command, **kwargs):
            calls.append((command, kwargs))
            if len(calls) == 1:
                raise subprocess.TimeoutExpired(command, check_inspections.SCAN_TIMEOUT_SECONDS)
            return subprocess.CompletedProcess(command, 0)

        with tempfile.TemporaryDirectory() as directory, \
                patch.object(check_inspections, 'run'), \
                patch.object(check_inspections, 'transfer_source'), \
                patch.object(check_inspections.subprocess, 'run', side_effect=fake_subprocess_run):
            with self.assertRaisesRegex(RuntimeError, 'timed out'):
                check_inspections.inspect(('podman',), 'image', Path(directory), Path(directory), 'owner', None, include_tests=True)
        self.assertEqual(check_inspections.SCAN_TIMEOUT_SECONDS, calls[0][1].get('timeout'))
        self.assertEqual('rm', calls[1][0][1])
        self.assertEqual('volume', calls[2][0][1])


if __name__ == '__main__':
    unittest.main()
