from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_file_length import MAX_LINES, check


class FileLengthTest(unittest.TestCase):
    def write_lines(self, root, relative_path, count, newline='\n'):
        source = root / relative_path
        source.parent.mkdir(parents=True, exist_ok=True)
        content = newline.join(f'val line{i} = {i}' for i in range(count)) + (newline if count else '')
        source.write_bytes(content.encode('utf-8'))

    def test_files_at_or_under_limit_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_lines(root, 'app/src/main/kotlin/Empty.kt', 0)
            self.write_lines(root, 'app/src/main/kotlin/ExactLimit.kt', MAX_LINES)
            self.write_lines(root, 'app/src/test/kotlin/ExactCrlf.kt', MAX_LINES, newline='\r\n')
            self.assertEqual([], check(root))

    def test_files_over_limit_fail_across_all_source_sets(self):
        for source_set in ('main', 'debug', 'release', 'test', 'androidTest'):
            with self.subTest(source_set=source_set):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    self.write_lines(root, f'app/src/{source_set}/kotlin/TooLong.kt', MAX_LINES + 1)
                    errors = check(root)
                    self.assertEqual(1, len(errors))
                    self.assertIn(f'{MAX_LINES + 1} lines', errors[0])
                    self.assertIn(f'maximum {MAX_LINES}', errors[0])
                    self.assertIn('Split cohesive', errors[0])

    def test_module_scoping_limits_checked_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_lines(root, 'first/src/main/kotlin/Ok.kt', 10)
            self.write_lines(root, 'second/src/main/kotlin/TooLong.kt', MAX_LINES + 1)
            self.assertEqual([], check(root, module='first'))
            self.assertEqual(1, len(check(root, module='second')))


if __name__ == '__main__':
    unittest.main()
