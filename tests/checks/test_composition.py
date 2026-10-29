import importlib.util
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location('check_composition', Path(__file__).resolve().parents[2] / 'scripts/check_composition.py')
COMPOSITION = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COMPOSITION)


class CompositionTest(unittest.TestCase):
    def check_source(self, source, suffix='.kt'):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'app/src/main/kotlin/Example'
            path.parent.mkdir(parents=True)
            path.with_suffix(suffix).write_text(source, encoding='utf-8')
            return COMPOSITION.check(root)

    def test_rejects_inheritable_kotlin_classes(self):
        for source in (
            'val text = $$"""$${run { open class Parent; Parent() }}"""',
            'open class Parent',
            'abstract class Parent',
            'public open class Parent',
            'open public class Parent',
            'open\nclass Parent',
            'open /* outer /* nested */ comment */ class Parent',
            'open @Deprecated("old") class Parent',
            '@Deprecated("old") open class Parent',
            'open @example.Marker(value = Other::class) public class Parent',
            'class Container { open class Parent }',
            'fun example() { open class Parent }',
            'open class `Parent name`',
            'sealed class Root { open class Branch : Root() }',
            'sealed class Root { abstract class Branch : Root() }',
            'val text = "${run { open class Parent; class Child : Parent(); Child() }}"',
            'val text = """${run { abstract class Parent; object : Parent() {} }}"""',
            'val text = "${run { open @Deprecated("old") class Parent; Parent() }}"',
            'val text = "${"${run { open class Parent; Parent() }}"}"',
        ):
            with self.subTest(source=source):
                errors = self.check_source(source)
                self.assertEqual(1, len(errors))
                self.assertIn('use composition or interfaces', errors[0])

    def test_allows_final_classes_interfaces_and_framework_bases(self):
        for source in (
            'val text = $$"""literal ${open class Parent}"""',
            'class Example',
            'data class Example(val value: Int)',
            'sealed class Example { data class Value(val value: String) : Example(); data object Missing : Example() }',
            'sealed class Example { sealed class Nested : Example() { data object Value : Nested() } }',
            'sealed abstract class Example',
            'class Example : ViewModel()',
            'class Example : java.io.InputStream() { override fun read() = -1 }',
            'interface Parent\nclass Example : Parent',
            'sealed interface Parent\ndata object Example : Parent',
            'interface Parent { fun example() }\nclass Example(parent: Parent) : Parent by parent',
            'enum class Example { FIRST, SECOND }',
            'annotation class Example',
            'val example = object : ViewModel() {}',
            'fun `open`() {}\nclass Example',
            'val example = "open class Parent"',
            'val example = """abstract class Parent"""',
            '/* open class Parent */ class Example',
            '// sealed class Parent\nclass Example',
            'interface Parent { open fun example() {} }\nclass Example',
            'val example = Example::class',
            'val text = "${run { class Example; Example() }}"',
            'val text = "\\${open class Parent}"',
            'val text = "${"open class Parent"}"',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.check_source(source))

    def test_reports_source_line(self):
        errors = self.check_source('package example\n\nopen\nclass Parent')
        self.assertIn('Example.kt:4:', errors[0])

    def test_java_classes_must_be_final_or_sealed(self):
        for source in ('class Parent {}', 'public abstract class Parent {}', 'non-sealed class Parent {}', 'public non-sealed abstract class Parent {}'):
            with self.subTest(source=source):
                self.assertEqual(1, len(self.check_source(source, '.java')))
        for source in (
            'public final class Example {}',
            'sealed class Example permits Value {} final class Value extends Example {}',
            'abstract sealed class Example permits Value {} final class Value extends Example {}',
            '@Deprecated public final class Example {}',
            'interface Parent {}',
            'enum Example { FIRST }',
            'record Example(int value) {}',
            'final class Example { Class<?> type = Example.class; }',
            'final class Example { String text = "${open class Parent}"; }',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.check_source(source, '.java'))


if __name__ == '__main__':
    unittest.main()
