from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_state_flows import check


class StateFlowsTest(unittest.TestCase):
    def errors(self, body='', sources=None):
        prelude = 'package example\nimport kotlinx.coroutines.flow.StateFlow\nimport kotlinx.coroutines.flow.MutableStateFlow\nimport kotlinx.coroutines.flow.asStateFlow\nimport kotlinx.coroutines.flow.stateIn\nimport androidx.lifecycle.ViewModel\ndata class Snapshot(val count: Int = 0)\n'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, text in (sources or {'main/kotlin/Example.kt': prelude + body}).items():
                path = root / 'app/src' / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root)

    def test_immutable_state_and_private_operational_fields(self):
        self.assertEqual([], self.errors('class Example : ViewModel() { private val mutable = MutableStateFlow(Snapshot()); val state = mutable.asStateFlow(); private var job: Job? = null; private var count = 0 }'))
        self.assertEqual([], self.errors('class Example { val state = MutableStateFlow(Snapshot()).asStateFlow() }'))

    def test_object_and_nonstandard_component_names(self):
        for kind in ('class', 'object', 'interface'):
            with self.subTest(kind=kind):
                self.assertEqual([], self.errors(f'{kind} Connection {{ val state: StateFlow<Snapshot> }}'))
                self.assertTrue(self.errors(f'{kind} Connection {{ val one: StateFlow<Snapshot>; val two: StateFlow<Snapshot> }}'))

    def test_public_mutable_flow_and_var_are_rejected(self):
        for publication in ('val state = MutableStateFlow(Snapshot())', 'val state: MutableStateFlow<Snapshot>', 'var state: StateFlow<Snapshot>', 'val state: SharedFlow<Snapshot>', 'val state: LiveData<Snapshot>', 'var state by mutableStateOf(Snapshot())'):
            with self.subTest(publication=publication):
                self.assertTrue(self.errors('class Example { ' + publication + ' }'))

    def test_scalar_collection_and_unknown_flow_payloads_are_rejected(self):
        for payload in ('Boolean', 'List<Snapshot>', 'Map<String, Snapshot>', 'Unknown', 'SnapshotCallback'):
            with self.subTest(payload=payload):
                self.assertTrue(self.errors(f'class Example {{ val state: StateFlow<{payload}> }}'))

    def test_nullable_state_is_checked(self):
        self.assertEqual([], self.errors('class Example { val state: StateFlow<Snapshot?> }'))
        self.assertTrue(self.errors('class Example { val state: StateFlow<MutableSnapshot?> }; data class MutableSnapshot(var count: Int)'))

    def test_nested_mutability_and_resources_are_rejected(self):
        for nested in ('var count: Int', 'val values: MutableList<String>', 'val values: List<MutableMap<String, Int>>', 'val secret: CharArray', 'val work: Job', 'val stream: InputStream'):
            with self.subTest(nested=nested):
                self.assertTrue(self.errors(f'data class Nested({nested}); data class State(val nested: Nested); class Example {{ val state: StateFlow<State> }}'))

    def test_published_state_requires_data_classes_or_sealed_states(self):
        self.assertTrue(self.errors('class State(val name: String); class Example { val state: StateFlow<State> }'))
        self.assertEqual([], self.errors('data class State(val name: String); class Example { val state: StateFlow<State> }'))

    def test_sealed_states_validate_every_variant(self):
        valid = 'sealed interface State; data object Idle : State; data class Ready(val snapshot: Snapshot) : State; class Example { val state: StateFlow<State> }'
        self.assertEqual([], self.errors(valid))
        self.assertTrue(self.errors(valid + '; data class Broken(var value: Int) : State'))

    def test_nested_sealed_variants_are_checked(self):
        self.assertTrue(self.errors('sealed class State { data object Idle : State(); data class Ready(val values: MutableList<String>) : State() }; class Example { val state: StateFlow<State> }'))

    def test_reports_each_constructor_and_body_property_in_a_nested_variant(self):
        errors = self.errors('''
            data class Entry(var size: Int) {
                val count: Int get() = size
                val name: String by lazy { "name" }
                private val receive: (Int) -> Unit = {}
                val socket: java.net.Socket? = null
            }
            sealed interface State {
                data object Idle : State
                data class Ready(val entry: Entry) : State
            }
            class Example { val state: StateFlow<State> }
        ''')
        for reason in (
            'Entry.size is mutable',
            'Entry.count has a custom getter',
            'Entry.name uses a property delegate',
            'Entry.receive: initializer result Function is an executable callback',
            'Entry.socket: Socket is a runtime handle',
        ):
            with self.subTest(reason=reason):
                self.assertTrue(any(f'Ready.entry: {reason}' in problem for problem in errors), errors)
        self.assertEqual(5, len(errors))

    def test_annotated_custom_getter_after_initializer_is_rejected(self):
        errors = self.errors('''
            data class State(val count: Int) {
                val next: Int = count
                    @Deprecated("Use count") get() { return field + 1 }
            }
            class Example { val state: StateFlow<State> }
        ''')
        self.assertTrue(any('State.next has a custom getter' in problem for problem in errors), errors)

    def test_generic_bounds_do_not_hide_class_body_properties(self):
        errors = self.errors('''
            data class State<T, U>(val value: T, val other: U) where T : CharSequence, U : Any {
                val count: Int get() = value.length
                private val lock = java.util.concurrent.locks.ReentrantLock()
            }
            class Example { val state: StateFlow<State<String, Int>> }
        ''')
        self.assertTrue(any('State.count has a custom getter' in problem for problem in errors), errors)
        self.assertTrue(any('State.lock: ReentrantLock is a runtime handle' in problem for problem in errors), errors)

    def test_mutable_initializers_cannot_hide_behind_read_only_interfaces(self):
        errors = self.errors('''
            data class State(val keys: List<String> = ArrayList<String>(), val size: Int = 0) {
                val values: Map<String, Int> = mutableMapOf<String, Int>()
                val copy: List<String> = keys.toMutableList()
            }
            class Example { val state: StateFlow<State> }
        ''')
        for reason in ('State.keys: initializer result ArrayList is mutable',
                       'State.values: initializer result MutableMap is mutable',
                       'State.copy: initializer result MutableList is mutable'):
            with self.subTest(reason=reason):
                self.assertTrue(any(reason in problem for problem in errors), errors)
        self.assertEqual(3, len(errors))

    def test_immutable_body_values_and_collection_copies_are_allowed(self):
        self.assertEqual([], self.errors('''
            fun get(value: () -> String): String = value()
            sealed interface State {
                val label: String
                data class Ready(val values: List<String> = mutableListOf<String>().toList()) : State {
                    override val label = "ready"
                    val computedOnce: String = { "stored" }()
                    val storedFromCall: String =
                        get() { "stored" }
                    val empty: String = values.getOrElse(0) { "none" }
                    val tags = mutableSetOf<String>().toSet()
                }
            }
            class Example { val state: StateFlow<State> }
        '''))

    def test_callback_aliases_and_nested_function_types_are_rejected(self):
        for callback in ('Completion', 'String.() -> Unit', 'List<(() -> Unit)?>', 'Function1<String, Unit>', 'KFunction0<Unit>'):
            with self.subTest(callback=callback):
                errors = self.errors(f'typealias Completion = suspend () -> Unit; data class State(val callback: {callback}); class Example {{ val state: StateFlow<State> }}')
                self.assertTrue(any('State.callback:' in problem and 'executable callback' in problem for problem in errors), errors)

    def test_inherited_contracts_are_counted_and_overrides_are_not_duplicates(self):
        prefix = 'interface Contract { val state: StateFlow<Snapshot> }; '
        self.assertEqual([], self.errors(prefix + 'class Example : Contract { override val state: StateFlow<Snapshot> }'))
        self.assertTrue(self.errors(prefix + 'class Example : Contract { val other: StateFlow<Snapshot> }'))

    def test_constructor_flow_properties_are_checked(self):
        self.assertEqual([], self.errors('class Example(val state: StateFlow<Snapshot>, private val scope: CoroutineScope)'))
        self.assertTrue(self.errors('class Example(val state: StateFlow<Snapshot>, val count: Int)'))
        self.assertTrue(self.errors('class Example(val state: StateFlow<Snapshot>, val other: StateFlow<Snapshot>)'))

    def test_additional_snapshot_getters_and_mutable_properties_are_rejected(self):
        for extra in ('val count get() = state.value.count', 'var version = 0; private set', 'val snapshot = Snapshot()'):
            with self.subTest(extra=extra):
                self.assertTrue(self.errors('class Example { val state: StateFlow<Snapshot>; ' + extra + ' }'))

    def test_private_nested_implementation_is_not_a_publication(self):
        self.assertEqual([], self.errors('class Outer { private class Entry { val state: StateFlow<Snapshot>; var version = 0 } }'))

    def test_viewmodel_requires_state_but_command_only_adapters_do_not(self):
        self.assertTrue(self.errors('class Example : ViewModel()'))
        self.assertEqual([], self.errors('class Store { suspend fun save(value: String) {} }; class Worker { private var count = 0; fun run() { count++ } }'))

    def test_mutable_publishers_require_flow_without_component_name_conventions(self):
        for declaration in ('class Cache { var complete = false; private set }', 'object Holder { var enabled = false }', 'class Counter { private var count = 0; val current get() = count }'):
            with self.subTest(declaration=declaration):
                self.assertTrue(self.errors(declaration))

    def test_mutable_values_are_state_publications_without_var(self):
        for value in ('mutableMapOf<String, Int>()', 'mutableListOf<String>()', 'HashMap<String, Int>()', 'AtomicLong()', 'ArrayDeque<String>()'):
            with self.subTest(value=value):
                self.assertTrue(self.errors(f'class Cache {{ val values = {value} }}'))

    def test_nested_mutable_interfaces_and_external_values_are_rejected(self):
        for value in ('MutableCollection<String>', 'MutableIterable<String>', 'MutableIterator<String>', 'AtomicReference<String>', 'ArrayDeque<String>', 'java.util.Date', 'android.graphics.Bitmap'):
            with self.subTest(value=value):
                self.assertTrue(self.errors(f'data class State(val value: {value}); class Example {{ val state: StateFlow<State> }}'))

    def test_inherited_mutable_state_cannot_hide_behind_final_variant(self):
        self.assertTrue(self.errors('sealed class Base(private var count: Int) { fun advance() { count++ } }; data class Ready(val name: String) : Base(0); class Example { val state: StateFlow<Ready> }'))

    def test_functions_cannot_publish_additional_observable_state(self):
        for method in ('fun other(): StateFlow<Snapshot> = backing.asStateFlow()', 'fun other() = backing.asStateFlow()', 'fun other() = state'):
            with self.subTest(method=method):
                self.assertTrue(self.errors('class Example { private val backing = MutableStateFlow(Snapshot()); val state = backing.asStateFlow(); ' + method + ' }'))
        self.assertTrue(self.errors('class Example { fun states(): StateFlow<Snapshot> }'))

    def test_cold_flow_operations_are_not_published_component_state(self):
        self.assertEqual([], self.errors('object Discovery { fun endpoints(): Flow<String> = callbackFlow { send("endpoint") } }'))

    def test_gateway_event_streams_do_not_require_application_state(self):
        self.assertEqual([], self.errors('class Gateway { private var connection: Connection? = null; val events: Flow<String> = callbackFlow {} }'))
        self.assertEqual([], self.errors('class Gateway { private val incoming: Flow<String>; val events: Flow<String> get() = incoming }'))
        self.assertTrue(self.errors('class Gateway { var events: Flow<String> }'))

    def test_components_can_publish_external_events_beside_application_state(self):
        self.assertEqual([], self.errors('class Component { val state: StateFlow<Snapshot>; val events: Flow<String> }'))
        self.assertTrue(self.errors('class Component { val state: StateFlow<Snapshot>; var events: Flow<String> }'))

    def test_published_state_cannot_contain_executable_callbacks(self):
        self.assertTrue(self.errors('data class State(val action: () -> Unit); class Component { val state: StateFlow<State> }'))
        self.assertTrue(self.errors('fun interface Action { fun invoke() }; data class State(val action: Action); class Component { val state: StateFlow<State> }'))

    def test_snapshot_getter_cannot_hide_compose_state(self):
        self.assertTrue(self.errors('class Example { private val mutable = mutableStateOf(Snapshot()); val current get() = mutable.value }'))
        self.assertTrue(self.errors('class Example { private val currentJob: Job? = null; val current get() = currentJob }'))

    def test_nested_observable_state_and_untyped_runtime_handles_are_rejected(self):
        for field in ('val handle: Any', 'val nested: MutableState<Snapshot>', 'val nested: StateFlow<Snapshot>', 'val source: Source'):
            with self.subTest(field=field):
                self.assertTrue(self.errors(f'interface Source {{ fun change() }}; data class State({field}); class Example {{ val state: StateFlow<State> }}'))

    def test_transitive_viewmodel_requires_state(self):
        self.assertTrue(self.errors('sealed class Base : ViewModel(); class Example : Base()'))

    def test_forwarded_flows_are_resolved_across_files(self):
        sources = {
            'main/kotlin/Source.kt': 'package source\nimport kotlinx.coroutines.flow.MutableStateFlow\nimport kotlinx.coroutines.flow.asStateFlow\ndata class State(val ready: Boolean)\nclass Source { private val backing = MutableStateFlow(State(false)); val state = backing.asStateFlow() }',
            'main/kotlin/Example.kt': 'package target\nimport source.Source as Input\nclass Example(input: Input) { val first = input.state; val second = input.state }',
        }
        self.assertTrue(self.errors(sources=sources))
        sources['main/kotlin/Example.kt'] = 'package target\nimport source.Source as Input\nclass Example(input: Input) { val state get() = input.state }'
        self.assertEqual([], self.errors(sources=sources))

    def test_import_aliases_and_typealiases_preserve_payloads(self):
        sources = {
            'main/kotlin/Types.kt': 'package source\nimport kotlinx.coroutines.flow.StateFlow as ReadOnly\ndata class Snapshot(val count: Int)\ntypealias State = Snapshot\ntypealias Publication = ReadOnly<State>',
            'main/kotlin/Example.kt': 'package target\nimport source.Publication as Published\nclass Example { val state: Published }',
        }
        self.assertEqual([], self.errors(sources=sources))
        sources['main/kotlin/Types.kt'] = sources['main/kotlin/Types.kt'].replace('val count', 'var count')
        self.assertTrue(self.errors(sources=sources))

    def test_aliased_flow_builders_are_resolved(self):
        sources = {'main/kotlin/Example.kt': 'package example\nimport kotlinx.coroutines.flow.MutableStateFlow as Mutable\nimport kotlinx.coroutines.flow.asStateFlow as publish\ndata class Snapshot(val count: Int)\nclass Example { private val backing = Mutable(Snapshot(0)); val state = backing.publish() }'}
        self.assertEqual([], self.errors(sources=sources))
        sources['main/kotlin/Example.kt'] = sources['main/kotlin/Example.kt'].replace('Snapshot(0)', 'true')
        self.assertTrue(self.errors(sources=sources))

    def test_state_in_uses_its_initial_value(self):
        self.assertEqual([], self.errors('class Example : ViewModel() { val state = events.map { Snapshot(it) }.stateIn(scope, started, Snapshot()) }'))
        self.assertTrue(self.errors('class Example : ViewModel() { val state = events.stateIn(scope, started, false) }'))

    def test_explicit_payload_resolves_factory_initializers(self):
        self.assertEqual([], self.errors('class Example { private val mutable = MutableStateFlow<Snapshot>(makeSnapshot()); val state = mutable.asStateFlow() }'))
        self.assertTrue(self.errors('class Example { private val mutable = MutableStateFlow(makeSnapshot()); val state = mutable.asStateFlow() }'))

    def test_test_sources_are_ignored_and_debug_sources_are_checked(self):
        sources = {'test/kotlin/Fixture.kt': 'class Example : ViewModel() { val state: StateFlow<Boolean> }', 'androidTest/kotlin/Fixture.kt': 'class Example { val one: StateFlow<Boolean>; val two: StateFlow<Boolean> }'}
        self.assertEqual([], self.errors(sources=sources))
        sources['debug/kotlin/Example.kt'] = 'import kotlinx.coroutines.flow.StateFlow\nclass Example { val state: StateFlow<Boolean> }'
        self.assertTrue(self.errors(sources=sources))

    def test_comments_and_strings_do_not_declare_state(self):
        self.assertEqual([], self.errors('class Example { private val backing = MutableStateFlow(Snapshot()); val state = backing.asStateFlow(); fun text() = "val extra: StateFlow<Boolean>" /* val extra: StateFlow<Boolean> */ }'))

    def test_companion_publication_is_checked_separately(self):
        self.assertEqual([], self.errors('class Example { companion object { private val backing = MutableStateFlow(Snapshot()); val state = backing.asStateFlow() } }'))
        self.assertTrue(self.errors('class Example { companion object { val state: StateFlow<Boolean> } }'))


if __name__ == '__main__':
    unittest.main()
