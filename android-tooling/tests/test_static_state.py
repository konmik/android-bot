from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_static_state import check


class StaticStateTest(unittest.TestCase):
    def errors(self, body, source_set='main', extra=''):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'app/src' / source_set / 'kotlin/Example.kt'
            path.parent.mkdir(parents=True)
            path.write_text('package example\n' + body, encoding='utf-8')
            if extra:
                path.with_name('Other.kt').write_text(extra, encoding='utf-8')
            return check(root)

    def test_static_vars_are_rejected(self):
        for body in ('var value = 0', 'object Example { private var value = 0 }', 'class Example { companion object { var value: String? = null } }'):
            with self.subTest(body=body):
                self.assertTrue(self.errors(body))

    def test_singletons_cannot_inherit_mutable_state(self):
        self.assertTrue(self.errors('object Cache : HashMap<String, Int>()'))
        self.assertTrue(self.errors('class Cache { var count = 0 }; object Shared : Cache()'))
        self.assertTrue(self.errors('enum class Cache { Shared; var count = 0 }'))
        self.assertEqual([], self.errors('enum class Value(val label: String) { One("one") }'))

    def test_static_mutable_values_are_rejected(self):
        for value in ('mutableMapOf<String, Int>()', 'ArrayList<String>()', 'ByteArray(3)', 'MutableStateFlow(0)', 'Mutex()', 'Any()', 'CoroutineScope(Job())', 'AtomicBoolean()', 'Executors.newSingleThreadExecutor()', 'module { }'):
            for body in (f'val value = {value}', f'object Example {{ val value = {value} }}'):
                with self.subTest(body=body):
                    self.assertTrue(self.errors(body))
        self.assertTrue(self.errors('val values: List<String> = mutableListOf()'))
        self.assertTrue(self.errors('fun values(): List<String> = mutableListOf(); val stored = values()'))
        self.assertTrue(self.errors('class Values { val list: List<String> = mutableListOf() }; val values = Values()'))

    def test_immutable_values_and_local_state_are_allowed(self):
        self.assertEqual([], self.errors('const val limit = 1\nval name = "sample"\nval ready = true\nval names = listOf("one", "two")\nobject Example { fun run() { var value = 0; val cache = mutableMapOf<String, Int>() } }'))
        self.assertEqual([], self.errors('class Example(var value: Int) { val cache = mutableMapOf<String, Int>() }'))

    def test_computed_getters_do_not_store_state(self):
        self.assertEqual([], self.errors('val value: MutableList<String> get() = mutableListOf()\nval String.label: String get() = this\nobject Example { val list get() = mutableListOf<String>() }'))
        self.assertTrue(self.errors('object Example { val value = mutableListOf<String>(); val copy get() = value }'))

    def test_transitive_mutability_is_rejected(self):
        self.assertTrue(self.errors('class Cache { private val values = mutableMapOf<String, Int>() }; class Owner(val cache: Cache); object Example { val owner = Owner(Cache()) }'))
        self.assertTrue(self.errors('class Value(var text: String); val values = listOf(Value(""))'))
        self.assertEqual([], self.errors('data class Value(val text: String); val value = Value("")'))
        self.assertTrue(self.errors('val values = listOf(mutableListOf<String>())'))
        self.assertTrue(self.errors('val owner = object { private var count = 0 }'))
        self.assertEqual([], self.errors('val owner = object { fun values() = mutableListOf<String>() }'))

    def test_computed_members_do_not_make_an_immutable_instance_mutable(self):
        self.assertEqual([], self.errors('class Values { val list: MutableList<String> get() = mutableListOf() }; val values = Values()'))

    def test_factory_return_values_are_checked(self):
        self.assertTrue(self.errors('class Owner { var count = 0 }; fun makeOwner(): Owner = Owner(); val owner = makeOwner()'))
        self.assertTrue(self.errors('class Owner { var count = 0 }; fun makeOwner() = Owner(); object Example { val owner = makeOwner() }'))
        self.assertTrue(self.errors('import example.factory as makeOwner\nval owner = makeOwner()', extra='package example\nclass Owner { var count = 0 }; fun factory(): Owner = Owner()'))
        self.assertEqual([], self.errors('data class Owner(val count: Int); fun makeOwner() = Owner(0); val owner = makeOwner()'))

    def test_aliases_and_cross_file_properties_are_followed(self):
        self.assertTrue(self.errors('import example.Value as Entry\nval value = Entry()', extra='package example\nclass Value { private var count = 0 }'))
        self.assertTrue(self.errors('typealias Counter = AtomicInteger\nobject Example { val counter: Counter = Counter() }'))

    def test_test_source_static_state_is_checked(self):
        for source_set in ('test', 'androidTest'):
            with self.subTest(source_set=source_set):
                self.assertTrue(self.errors('object Fixture { val cache = mutableListOf<String>() }', source_set))

    def test_mutable_delegates_and_readonly_flow_are_rejected(self):
        self.assertTrue(self.errors('object Example { var count by mutableStateOf(0) }'))
        self.assertTrue(self.errors('object Example { val state: StateFlow<Int> = source }'))
        self.assertTrue(self.errors('object Example { val state by lazy { "value" } }'))

    def test_configuration_and_stateless_objects_are_allowed(self):
        self.assertEqual([], self.errors('val json = Json { ignoreUnknownKeys = true }; val configuration = SavedStateConfiguration { }; object Utility { fun value() = 1 }; val utility = Utility'))


if __name__ == '__main__':
    unittest.main()
