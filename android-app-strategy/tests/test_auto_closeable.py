from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_auto_closeable import check


class AutoCloseableTest(unittest.TestCase):
    def check_sources(self, sources):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, text in sources.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root)

    def test_direct_references_across_source_sets_and_build_scripts(self):
        sources = {
            'app/src/main/kotlin/build/Resource.kt': (2, '\nclass Resource : AutoCloseable'),
            'app/src/test/kotlin/Fixture.kt': (1, 'import kotlin.AutoCloseable as Cleanup'),
            'app/src/androidTest/java/Fixture.java': (2, '\nclass Fixture implements java.lang.AutoCloseable {}'),
            'build.gradle': (1, 'def cleanup = (AutoCloseable) value'),
            'gradle/settings.gradle.kts': (1, 'val cleanup = value as `AutoCloseable`'),
            'buildSrc/src/test/groovy/Fixture.groovy': (2, '\nclass Fixture implements AutoCloseable {}'),
            'buildSrc/src/main/kotlin/template.kts': (1, 'val name = "${AutoCloseable::class.simpleName}"'),
        }
        expected = [
            f'{Path(name)}:{line}: Remove the direct AutoCloseable reference.'
            for name, (line, _) in sources.items()
        ]
        self.assertCountEqual(expected, self.check_sources({name: text for name, (_, text) in sources.items()}))

    def test_comments_strings_and_longer_identifiers_are_ignored(self):
        self.assertEqual([], self.check_sources({
            'app/src/main/kotlin/Example.kt': '\n'.join((
                '// AutoCloseable',
                '/* comment /* AutoCloseable */ */',
                'val name = "AutoCloseable"',
                'val other = """AutoCloseable"""',
                'class ExampleAutoCloseable : java.io.Closeable',
            )),
            'app/src/test/java/Fixture.java': 'String name = "${AutoCloseable}";',
            'build.gradle': '\n'.join((
                "def name = 'AutoCloseable'",
                "def multiline = ''' Groovy's literal AutoCloseable '''",
                r'def regex = /escaped \/ AutoCloseable/',
                'def dollarSlashy = $/ escaped $/$$ AutoCloseable /$',
            )),
        }))

    def test_groovy_interpolation_and_division_keep_references(self):
        sources = {
            'build.gradle': '\n'.join((
                'def type = / ${AutoCloseable.name} /',
                'def other = $/ ${AutoCloseable.name} /$',
                'def quotient = a / (value as AutoCloseable) / b',
                'def shifted = a++ / (value as AutoCloseable) / b',
            )),
        }
        self.assertEqual([
            f'build.gradle:{line}: Remove the direct AutoCloseable reference.'
            for line in (1, 2, 3, 4)
        ], self.check_sources(sources))

    def test_java_and_groovy_block_comments_end_at_the_first_closer(self):
        source = '/* word /* another word */\nclass Resource implements AutoCloseable {}'
        self.assertCountEqual([
            f'{Path(name)}:2: Remove the direct AutoCloseable reference.'
            for name in ('app/src/main/java/Resource.java', 'build.gradle')
        ], self.check_sources({
            'app/src/main/java/Resource.java': source,
            'build.gradle': source,
        }))

    def test_generated_files_and_other_checkouts_are_ignored(self):
        self.assertEqual([], self.check_sources({
            'app/build/generated/main/Generated.kt': 'class Generated : AutoCloseable',
            'app/.gradle/Fake.gradle': 'class Generated implements AutoCloseable {}',
            'linked-checkout/.git': 'gitdir: elsewhere',
            'linked-checkout/build.gradle.kts': 'val cleanup: AutoCloseable',
        }))


if __name__ == '__main__':
    unittest.main()
