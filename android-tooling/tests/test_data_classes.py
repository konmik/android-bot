from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_data_classes import check


class DataClassesTest(unittest.TestCase):
    def check_sources(self, sources, *, module=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for relative, text in sources.items():
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root, module=module)

    def check_source(self, source, relative='app/src/main/kotlin/Example.kt'):
        return self.check_sources({relative: source})

    def test_allows_pure_data_classes_and_non_data_classes(self):
        for source in (
            'data class Pure(val id: String, val count: Int = 0)',
            'data class Trailing(val id: String, val tags: List<String> = emptyList(),)',
            '@Serializable\ndata class Wire(@SerialName("id") val id: String, val label: String? = null)',
            'data @Serializable class Reordered(val value: Int)',
            'sealed interface UiState {\n    data class Ready(val text: String) : UiState\n    data object Loading : UiState\n}',
            'data class Box<out T>(val value: T?, val empty: Boolean = false)',
            'data class Bounded<T>(val value: T) where T : Comparable<T>',
            'data object Singleton {\n    fun helper() = 1\n    val computed: Int get() = 2\n}',
            'interface Base { val id: String }\nclass Regular(override val id: String, val onClick: () -> Unit) : Base {\n    val doubled get() = id + id\n    fun run() = onClick()\n}',
            'data class WithClassRef(val type: KClass<*> = String::class, val javaClass: Class<*> = String::class.java)',
            'data class WithComparisonDefault(val ok: Boolean = 1 < 2, val map: Map<String, Int> = emptyMap<String, Int>(), val name: String = "a", val label: String = "${1 + 2}")',
            'data class WithBuilderDefaults(val items: List<Int> = buildList { add(1) }, val trimmed: List<String> = listOf(" a ").map(String::trim))',
            'data class ParenthesizedType(val name: (String), val other: ((Int))? = null)',
            'val text = "data class Fake(val x: Int) { fun bad() {} }"\n/* data class Commented(val x: Int) { fun bad() {} } */\n// data class LineCommented(val x: Int) { fun bad() {} }',
            'val data = String::class\nclass Plain(val x: Int) {\n    fun ok() = x\n}',
            'val ref = String::class\nval javaRef = String.class',
            'typealias CycleA = CycleB\ntypealias CycleB = CycleA\ndata class Cyclic(val value: CycleA)',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.check_source(source))

    def test_rejects_functions_in_data_class_body(self):
        for body, expected in (
            ('fun toSnapshot() = x', 'function toSnapshot'),
            ('private fun helper(a: Int): Int { val local = a + 1; return local }', 'function helper'),
            ('operator fun plus(other: Int) = copy(x = x + other)', 'function plus'),
            ('override fun toString() = "$x"', 'override function toString'),
        ):
            with self.subTest(body=body):
                errors = self.check_source(f'data class Example(val x: Int) {{\n    {body}\n}}')
                self.assertEqual(1, len(errors))
                self.assertIn(expected, errors[0])

    def test_rejects_body_and_calculated_properties(self):
        for body, expected in (
            ('val doubled: Int get() = x * 2', 'body property doubled'),
            ('val doubled: Int\n        get() {\n            val tmp = x\n            return tmp * 2\n        }', 'body property doubled'),
            ('val cached by lazy { x + 1 }', 'body property cached'),
            ('val stored = x + 1', 'body property stored'),
            ('var mutable = 0\n        private set(value) { field = value }', 'body property mutable'),
            ('override val id: String = "a"', 'override property id'),
            ('override val id: String get() = "a"', 'override property id'),
        ):
            with self.subTest(body=body):
                errors = self.check_source(f'data class Example(val x: Int) {{\n    {body}\n}}')
                self.assertEqual(1, len(errors))
                self.assertIn(expected, errors[0])

    def test_rejects_override_in_primary_constructor(self):
        for source in (
            'interface HasId { val id: String }\ndata class Example(override val id: String) : HasId',
            'interface HasId { val id: String }\ndata class Example(@SerialName("id") override val id: String) : HasId',
            'interface HasId { val id: String }\ndata class Example(override @SerialName("id") val id: String) : HasId',
            'interface HasId { var count: Int }\ndata class Example(override var count: Int = 0) : HasId',
        ):
            with self.subTest(source=source):
                errors = self.check_source(source)
                self.assertEqual(1, len(errors))
                self.assertIn('override property', errors[0])

    def test_rejects_function_types_in_primary_constructor(self):
        for type_expr in (
            '() -> Unit',
            '(Int) -> String',
            '(name: String) -> Unit',
            '(() -> Unit)?',
            '((Int) -> String)?',
            '(String.(Int) -> Unit)?',
            '(@Composable () -> Unit)?',
            'suspend () -> Unit',
            '(suspend () -> Unit)?',
            'String.() -> Unit',
            'List<String>.(Int) -> Unit',
            'String?.() -> Unit',
            'suspend String.(Int) -> Unit',
            '@Composable () -> Unit',
            '@Composable (name: String) -> Unit',
            '@Composable (() -> Unit)?',
            '@Suppress("unused") () -> Unit',
            'List<@Composable () -> Unit>',
            'context(Scope) () -> Unit',
            'context(Scope) suspend String.(Int) -> Unit',
            'List<() -> Unit>',
            'List<out () -> Unit>',
            'Map<String, (() -> Unit)?>',
            'Map<String, List<(() -> Unit)?>>',
        ):
            with self.subTest(type_expr=type_expr):
                errors = self.check_source(f'class Scope\ndata class Example(val callback: {type_expr})')
                self.assertEqual(1, len(errors), errors)
                self.assertIn('function pointer', errors[0])

    def test_rejects_callable_interfaces_in_primary_constructor(self):
        for type_expr in (
            'Runnable',
            'Callable<Int>',
            'KCallable<Unit>',
            'Function<Int, String>',
            'Function0<Unit>',
            'Function1<Int, Int>',
            'KFunction0<Unit>',
            'KFunction2<Int, String, Unit>',
            'SuspendFunction1<Int, Unit>',
            'KSuspendFunction0<Unit>',
            'Consumer<String>',
            'BiConsumer<String, Int>',
            'Supplier<String>',
            'Predicate<Int>',
            'BiPredicate<Int, Int>',
            'BiFunction<Int, Int, Int>',
            'UnaryOperator<Int>',
            'BinaryOperator<Int>',
            'IntFunction<String>',
            'ToIntFunction<String>',
            'IntConsumer',
            'IntSupplier',
            'IntPredicate',
            'IntUnaryOperator',
            'IntBinaryOperator',
            'LongFunction<String>',
            'DoublePredicate',
            'BooleanSupplier',
            'ObjIntConsumer<String>',
        ):
            with self.subTest(type_expr=type_expr):
                errors = self.check_source(f'data class Example(val handler: {type_expr})')
                self.assertEqual(1, len(errors), errors)
                self.assertIn('function pointer', errors[0])

    def test_rejects_fun_interfaces_and_typealiases(self):
        self.assertEqual(1, len(self.check_source(
            'fun interface Action { fun invoke() }\ndata class State(val action: Action)'
        )))
        self.assertEqual(1, len(self.check_source(
            'class Outer {\n    fun interface Callback { fun run() }\n    data class State(val cb: Callback)\n}'
        )))
        self.assertEqual(1, len(self.check_source(
            'typealias Action = () -> Unit\ndata class State(val action: Action?)'
        )))
        self.assertEqual(1, len(self.check_source(
            'typealias Transform<T> = T.() -> T\n'
            'typealias Update<T> = (transform: Transform<T>) -> Unit\n'
            'data class State(val update: Update<Int>)'
        )))
        self.assertEqual(1, len(self.check_source(
            'typealias Box<T> = List<T>\n'
            'data class State(val handlers: Box<() -> Unit>)'
        )))
        self.assertEqual(1, len(self.check_sources({
            'app/src/main/kotlin/other/Action.kt': 'package other\ntypealias Action = () -> Unit',
            'app/src/main/kotlin/app/State.kt': 'package app\nimport other.Action as MyAction\ndata class State(val action: MyAction)',
        })))
        self.assertEqual(1, len(self.check_sources({
            'app/src/main/kotlin/other/Callback.kt': 'package other\nfun interface Callback { fun invoke() }',
            'app/src/main/kotlin/app/State.kt': 'package app\nimport other.*\ndata class State(val cb: Callback)',
        })))
        self.assertEqual(1, len(self.check_sources({
            'app/src/main/kotlin/pkg/b/Action.kt': 'package pkg.b\nfun interface Action { fun run() }',
            'app/src/main/kotlin/pkg/a/Alias.kt': 'package pkg.a\nimport pkg.b.Action as InternalAction\ntypealias PublicAction = InternalAction',
            'app/src/main/kotlin/pkg/c/State.kt': 'package pkg.c\nimport pkg.a.PublicAction\ndata class State(val action: PublicAction)',
        })))

    def test_rejects_callable_default_values(self):
        for source in (
            'data class Example(val x: Any = {})',
            'data class Example(val x: Any = { a: Int -> a + 1 })',
            'data class Example(val x: Any = ({}))',
            'data class Example(val x: Any = label@{})',
            'data class Example(val x: Any = fun() {})',
            'fun helper() {}\ndata class Example(val x: Any = ::helper)',
            'object Owner { fun bar() {} }\ndata class Example(val x: Any = Owner::bar)',
            'object Owner { fun bar() {} }\ndata class Example(val x: Any = (Owner::bar))',
        ):
            with self.subTest(source=source):
                errors = self.check_source(source)
                self.assertEqual(1, len(errors), errors)
                self.assertIn('function pointer', errors[0])

    def test_rejects_init_secondary_constructors_nested_decls_empty_body_and_delegation(self):
        cases = (
            ('data class Example(val x: Int) {\n    init { require(x >= 0) }\n}', 'init block'),
            ('data class Example(val x: Int) {\n    constructor() : this(0)\n}', 'secondary constructor'),
            ('data class Example(val x: Int) {\n    companion object { val EMPTY = Example(0) }\n}', 'nested companion object'),
            ('data class Example(val x: Int) {\n    object Nested\n}', 'nested object'),
            ('data class Example(val x: Int) {\n    class Nested\n}', 'nested class'),
            ('data class Example(val x: Int) {\n    interface Nested\n}', 'nested interface'),
            ('data class Example(val x: Int) {\n    fun interface Nested { fun run() }\n}', 'nested interface'),
            ('data class Example(val x: Int) {\n    typealias Alias = String\n}', 'nested typealias'),
            ('data class Example(val x: Int) {}', 'class body'),
            ('data class Example(val x: Int) { ; }', 'class body'),
            ('interface Base\ndata class Example(val base: Base) : Base by base', 'interface delegation'),
        )
        for source, expected in cases:
            with self.subTest(expected=expected, source=source):
                errors = self.check_source(source)
                self.assertEqual(1, len(errors), errors)
                self.assertIn(expected, errors[0])

    def test_reports_multiple_members_and_nested_data_classes(self):
        source = (
            'data class Example(val x: Int) {\n'
            '    val doubled get() = x * 2\n'
            '    fun show() = "$x"\n'
            '    init { require(x >= 0) }\n'
            '    constructor() : this(0)\n'
            '    companion object { fun zero() = Example(0) }\n'
            '}\n'
        )
        errors = self.check_source(source)
        self.assertEqual(5, len(errors), errors)
        nested_source = (
            'fun local() {\n'
            '    data @Suppress("unused") class Local(val x: Int) {\n'
            '        fun bad() = x\n'
            '    }\n'
            '}\n'
        )
        nested_errors = self.check_source(nested_source)
        self.assertEqual(1, len(nested_errors), nested_errors)
        self.assertIn('Example.kt:3:', nested_errors[0])

    def test_checks_test_sources_and_module_scoping(self):
        sources = {
            'app/src/main/kotlin/Good.kt': 'data class Good(val x: Int)',
            'app/src/test/kotlin/UnitBad.kt': 'data class UnitBad(val x: Int) { fun bad() = x }',
            'app/src/androidTest/kotlin/UiBad.kt': 'data class UiBad(val cb: () -> Unit)',
            'other/src/main/kotlin/OtherBad.kt': 'data class OtherBad(val x: Int) {}',
        }
        all_errors = self.check_sources(sources)
        self.assertEqual(3, len(all_errors), all_errors)
        app_errors = self.check_sources(sources, module='app')
        self.assertEqual(2, len(app_errors), app_errors)
        self.assertTrue(any('UnitBad.kt' in error for error in app_errors))
        self.assertTrue(any('UiBad.kt' in error for error in app_errors))
        other_errors = self.check_sources(sources, module='other')
        self.assertEqual(1, len(other_errors), other_errors)
        self.assertIn('OtherBad.kt', other_errors[0])


if __name__ == '__main__':
    unittest.main()
