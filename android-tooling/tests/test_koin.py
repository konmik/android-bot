import sys
from pathlib import Path
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_koin import check


class KoinTest(unittest.TestCase):
    def errors(self, source, source_set='main'):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'app/src' / source_set / 'kotlin/di/Module.kt'
            path.parent.mkdir(parents=True)
            path.write_text(source, encoding='utf-8')
            return check(root)

    def test_component_constructor_and_named_registrations(self):
        self.assertEqual([], self.errors('''
            import org.koin.core.module.dsl.viewModelOf
            import org.koin.core.module.dsl.singleOf
            import org.koin.core.module.dsl.factoryOf
            class SettingsHomeViewModel(device: DeviceControl, sessions: ChatProjects)
            class PiService(host: HostProcess)
            fun module() { viewModelOf(::SettingsHomeViewModel); singleOf(::createDevice); factoryOf(::PiService) }
        '''))

    def test_manual_viewmodel_wiring_names_constructor_fix(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.viewModel
            fun module() {
                viewModel { SettingsHomeViewModel(get(), get<DeviceControl>().state, get<ProjectChats>().state, get(), get()) }
            }
        ''')
        self.assertEqual(1, len(errors))
        self.assertIn('viewModelOf(::ViewModel)', errors[0])

    def test_raw_state_dependencies_name_owning_component_fix(self):
        for declaration in (
            'class SettingsHomeViewModel(device: StateFlow<DeviceState>, sessions: StateFlow<ProjectChatsState>)',
            'class MainViewModel(projects: StateFlow<ProjectsState>)',
            'class ChatViewModel(chat: Result<StateFlow<ProjectSessionState>, String>)',
            'typealias DeviceChanges = StateFlow<DeviceState>\nclass Model(device: DeviceChanges)',
            'import kotlinx.coroutines.flow.StateFlow as State\nclass Model(state: State<Value>)',
        ):
            with self.subTest(declaration=declaration):
                errors = self.errors(declaration)
                self.assertTrue(errors)
                self.assertTrue(all('Inject the owning component' in error for error in errors))

    def test_only_constructor_reference_registration_forms_are_accepted(self):
        for registration in (
            'single { DeviceControl(get()) }',
            'singleOf({ DeviceControl(get()) })',
            'viewModelOf({ Model(get()) })',
            'factoryOf({ DeviceControl(get()) })',
            'factory { DeviceControl(get()) }',
            'scopedOf(::DeviceControl)',
            'viewModelOf(::Model) { }',
            'org.koin.core.module.dsl.viewModel { Model(get()) }',
        ):
            with self.subTest(registration=registration):
                self.assertTrue(self.errors('import org.koin.core.module.dsl.viewModelOf\nfun module() { ' + registration + ' }'))

    def test_aliases_cannot_hide_registration(self):
        self.assertTrue(self.errors('import org.koin.core.module.dsl.viewModelOf as register\nfun module() { register(::Model) }'))

    def test_android_viewmodel_access_and_strings_are_not_registrations(self):
        self.assertEqual([], self.errors('''
            import org.koin.androidx.viewmodel.ext.android.viewModel
            val model by viewModel<Model>()
            val text = "single { Model() }"
        '''))
        self.assertEqual([], self.errors('''
            import androidx.lifecycle.viewmodel.compose.viewModel
            import org.koin.core.module.dsl.singleOf
            fun screen() { viewModel { Model() } }
        '''))

    def test_test_doubles_can_accept_controllable_state(self):
        self.assertEqual([], self.errors('class Fixture(state: StateFlow<Value>)', 'test'))

    def test_dependency_callback_aliases_are_rejected_through_the_graph(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.singleOf
            typealias EventReader = suspend (Connection, (String) -> Boolean) -> Unit
            class Worker(private val reader: EventReader)
            class Client(private val worker: Worker)
            fun module() { singleOf(::Client) }
        ''')
        self.assertEqual(1, len(errors))
        self.assertIn('Worker accepts EventReader', errors[0])
        self.assertIn('Inject the class that owns', errors[0])

    def test_alternate_constructors_cannot_preserve_value_dependencies(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.singleOf
            class ProjectStore private constructor(private val name: String) {
                constructor(context: Context) : this("linux-projects")
            }
            fun module() { singleOf<ProjectStore, Context>(::ProjectStore) }
        ''')
        self.assertEqual(1, len(errors))
        self.assertIn('ProjectStore accepts String', errors[0])

    def test_import_aliases_cannot_hide_value_dependencies_or_owning_classes(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.singleOf
            import java.io.File as Directory
            import example.Search as Service
            class Search(private val directory: Directory)
            fun module() { singleOf(::Service) }
        ''')
        self.assertEqual(1, len(errors))
        self.assertIn('Search accepts Directory', errors[0])

    def test_data_wrappers_and_factory_helpers_do_not_bypass_dependencies(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.singleOf
            data class SearchOptions(val directory: File)
            class Search(private val options: SearchOptions)
            fun createWorker(context: Context) = Worker(context)
            fun module() { singleOf(::Search); singleOf(::createWorker) }
        ''')
        self.assertEqual(2, len(errors))
        self.assertTrue(any('Search accepts SearchOptions' in error for error in errors))
        self.assertTrue(any('instead of helper createWorker' in error for error in errors))

    def test_a_functional_interface_cannot_hide_a_callback_dependency(self):
        errors = self.errors('''
            import org.koin.core.module.dsl.singleOf
            fun interface Request { suspend fun send(input: String): String }
            class Search(private val request: Request)
            fun module() { singleOf(::Search) }
        ''')
        self.assertEqual(1, len(errors))
        self.assertIn('Search accepts Request', errors[0])

    def test_owning_classes_and_operation_input_remain_valid(self):
        self.assertEqual([], self.errors('''
            import org.koin.core.module.dsl.singleOf
            import org.koin.core.module.dsl.bind
            class Runtime(context: Context)
            class Search(private val runtime: Runtime) {
                fun execute(query: String, onResult: (String) -> Unit) = onResult(query)
            }
            class IoDispatcher : CoroutineDispatcher()
            fun module() {
                singleOf(::Search)
                singleOf(::IoDispatcher) { bind<CoroutineDispatcher>() }
            }
        '''))


if __name__ == '__main__':
    unittest.main()
