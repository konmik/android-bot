from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
from check_visibility import check


class VisibilityTest(unittest.TestCase):
    def check_source(self, text, source_set='main', fix=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'app/src' / source_set / 'kotlin/Example.kt'
            source.parent.mkdir(parents=True)
            source.write_text(text, encoding='utf-8')
            errors = check(root, fix=fix)
            return errors, source.read_text(encoding='utf-8')

    def test_internal_declarations_are_rejected(self):
        for source in (
            'internal class Example',
            'internal data class Example(val value: Int)',
            'internal fun interface Example',
            'internal suspend fun example() {}',
            'class Example internal constructor()',
            'class Example<T> internal constructor()',
            'internal val example = 1',
            'internal var example = 1',
            'var example = 1\ninternal set',
            'internal typealias Example = String',
            'internal\n@Deprecated("old")\nclass Example',
            'internal /* outer /* nested */ comment */ fun example() {}',
            'val text = "${run { internal class Example }}"',
            'val text = "literal"\ninternal fun example() {}',
            "val char = 'a'\ninternal class Example",
        ):
            with self.subTest(source=source):
                self.assertEqual(1, len(self.check_source(source)[0]))

    def test_literals_comments_and_identifiers_are_not_modifiers(self):
        for source in (
            'val text = "internal class Example"',
            'val text = """internal fun example() {}"""',
            '// internal class Example\nclass Example',
            '/* internal class Example */ class Example',
            'package internal\nclass Example',
            'import example.internal.Type\nclass Example',
            'import example.Type as internal\nclass Example',
            'fun internal() {}',
            'val internal = 1\nval value = internal',
            'val `internal` = 1',
            'fun example() = value.internal()',
            'fun internal() {}\nval callback = ::internal\nfun next() {}',
            'val internal = 1\nval value = 1 + internal\nfun next() {}',
            'val internal = IllegalStateException()\nfun fail() { throw internal\nfun next() {} }',
            'val text = $$"""literal ${internal class Example}"""',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.check_source(source)[0])
                self.assertEqual(([], source), self.check_source(source, fix=True))

    def test_all_source_sets_are_checked(self):
        for source_set in ('main', 'debug', 'release', 'test', 'androidTest'):
            with self.subTest(source_set=source_set):
                self.assertEqual(1, len(self.check_source('internal class Example', source_set)[0]))

    def test_headers_do_not_hide_following_modifiers(self):
        for header in (
            'package example\nimport example.*\n',
            'import example.*; ',
            'import example.Type as internal\n',
            'package internal; import example.internal.*; ',
        ):
            for declaration in ('internal class Example', 'internal fun interface Example'):
                source = header + declaration
                with self.subTest(source=source):
                    self.assertEqual(1, len(self.check_source(source)[0]))
                    self.assertEqual(([], header + declaration.removeprefix('internal ')), self.check_source(source, fix=True))

    def test_fix_only_removes_modifiers_and_preserves_other_text(self):
        source = 'internal class Example {\n    val text = "internal class Literal"\n    internal fun value() = text\n}\n'
        errors, changed = self.check_source(source, fix=True)
        self.assertEqual([], errors)
        self.assertEqual('class Example {\n    val text = "internal class Literal"\n    fun value() = text\n}\n', changed)
        self.assertEqual(([], changed), self.check_source(changed, fix=True))

    def test_fix_preserves_line_endings(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'app/src/main/kotlin/Example.kt'
            source.parent.mkdir(parents=True)
            source.write_bytes(b'internal class Example\r\n')
            self.assertEqual([], check(root, fix=True))
            self.assertEqual(b'class Example\r\n', source.read_bytes())


if __name__ == '__main__':
    unittest.main()
