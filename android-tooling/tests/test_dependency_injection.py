import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest

from configuration_fixture import configure


SCRIPTS = Path(__file__).resolve().parents[1] / 'checks'
sys.path.insert(0, str(SCRIPTS))
SPEC = importlib.util.spec_from_file_location('check_dependency_injection', SCRIPTS / 'check_dependency_injection.py')
INJECTION = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(INJECTION)


class DependencyInjectionTest(unittest.TestCase):
    def check_source(self, source, name='example/Screen.kt', source_set='main', compose=True):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root)
            path = root / 'app/src' / source_set / 'kotlin' / name
            path.parent.mkdir(parents=True)
            if compose:
                source = 'import androidx.compose.runtime.Composable\n' + source
            if name.startswith('di/'):
                source = 'package com.zoffl.android.bot.di\n' + source
            path.write_text(source, encoding='utf-8')
            return INJECTION.check(root)

    def test_compose_defaults_allow_viewmodel_resolution(self):
        for source in (
            'import org.koin.compose.viewmodel.koinViewModel\n@Composable fun Screen(model: Model = koinViewModel()) {}',
            'import org.koin.compose.viewmodel.koinViewModel as model\n@Composable fun Screen(value: Model = model()) {}',
            '@Composable fun Screen(model: Model = org.koin.compose.viewmodel.koinViewModel()) {}',
            'import androidx.compose.runtime.Composable as Ui\nimport org.koin.compose.viewmodel.koinViewModel\n@Ui fun Screen(model: Model = koinViewModel()) {}',
            'import org.koin.compose.viewmodel.koinViewModel\n@Composable fun Screen(model: Model = koinViewModel(parameters = { parametersOf(value) })) {}',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.check_source(source))

    def test_compose_cannot_select_components_or_gateways(self):
        for source in (
            'import org.koin.compose.koinInject\n@Composable fun Screen(service: Service = koinInject()) {}',
            'import org.koin.compose.koinInject as dependency\n@Composable fun Screen(service: Service = dependency()) {}',
            '@Composable fun Screen(service: Service = org.koin.compose.koinInject()) {}',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.check_source(source))

    def test_rejects_body_and_non_compose_resolution(self):
        for source in (
            'import org.koin.compose.koinInject\n@Composable fun Screen() { val service = koinInject<Service>() }',
            'import org.koin.compose.koinInject as dependency\n@Composable fun Screen() { val service = dependency<Service>() }',
            '@Composable fun Screen() { org.koin.compose.koinInject<Service>() }',
            'import org.koin.compose.koinInject\nfun screen(service: Service = koinInject()) {}',
            'import org.koin.compose.koinInject\n@Composable fun Screen(load: () -> Service = { koinInject() }) {}',
            'import org.koin.compose.koinInject\nclass Screen(service: Service = koinInject())',
            'import org.koin.android.ext.android.inject\nclass Service { val other by inject<Other>() }',
            'import org.koin.android.ext.android.get\nclass Screen { fun action() = get<Service>() }',
            'import org.koin.mp.KoinPlatform as Container\nclass Screen { fun action() = Container.getKoin().get<Service>() }',
            'class Screen { fun action() = org.koin.mp.KoinPlatform.getKoin().get<Service>() }',
            'import org.koin.core.component.KoinComponent\nclass Screen : KoinComponent',
            'import org.koin.core.Koin\nclass Screen(private val koin: Koin) { fun action() = koin.get<Service>() }',
            'import org.koin.compose.*\n@Composable fun Screen() { koinInject<Service>() }',
            'import org.koin.compose.koinInject\nval lookup = ::koinInject',
            'import org.koin.java.KoinJavaComponent as Container\nfun value() = Container.get<Service>()',
            'import org.koin.androidx.scope.activityScope\nimport org.koin.android.scope.AndroidScopeComponent\nclass Bad : Activity(), AndroidScopeComponent { override val scope by activityScope(); fun action() = scope.get<Service>() }',
            'import org.koin.compose.rememberKoinInject\n@Composable fun Screen() = rememberKoinInject<Service>()',
            'import org.koin.mp.KoinPlatform; class Screen { fun action() = KoinPlatform.getKoin().get<Service>() }',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.check_source(source))

    def test_non_koin_access_and_test_graph_checks_are_allowed(self):
        self.assertEqual([], self.check_source('fun example(map: Map<String, String>) = map.get("key")'))
        self.assertEqual([], self.check_source('val text = "org.koin.mp.KoinPlatform.getKoin()"'))
        self.assertEqual([], self.check_source('/*\nimport org.koin.compose.*\n*/ class Example'))
        self.assertEqual([], self.check_source('val text = """\nimport org.koin.compose.*\n"""'))
        self.assertEqual([], self.check_source('org.koin.mp.KoinPlatform.getKoin().get<Service>()', source_set='androidTest'))
        self.assertEqual([], self.check_source('org.koin.mp.KoinPlatform.getKoin().get<Service>()', source_set='androidTestDebug'))
        self.assertTrue(self.check_source('import org.koin.compose.koinInject\nannotation class Composable\n@Composable fun Screen(service: Service = koinInject()) {}', compose=False))

    def test_production_variant_sources_are_checked(self):
        for source_set in ('debug', 'release', 'custom'):
            with self.subTest(source_set=source_set):
                self.assertTrue(self.check_source('org.koin.mp.KoinPlatform.getKoin().get<Service>()', source_set=source_set))

    def test_activity_viewmodel_delegate_keeps_its_lifecycle_owner(self):
        imports = 'import androidx.activity.ComponentActivity\nimport org.koin.androidx.viewmodel.ext.android.viewModel\n'
        self.assertEqual([], self.check_source(imports + 'class Main : ComponentActivity() { val model by viewModel<Model>() }'))
        self.assertEqual([], self.check_source('class Main : androidx.activity.ComponentActivity() { val model by org.koin.androidx.viewmodel.ext.android.viewModel<Model>() }'))
        for source in (
            'class Main { val model by viewModel<Model>() }',
            'class Main : ComponentActivity() { fun action() { val model by viewModel<Model>() } }',
            'class Main(model: Model = viewModel()) : ComponentActivity()',
            'class Main : ComponentActivity() { val model = viewModel<Model>() }',
            'class Main : ComponentActivity() { val model by lazy { viewModel<Model>() } }',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.check_source(imports + source))

    def test_graph_roots_do_not_exempt_arbitrary_helpers(self):
        self.assertEqual([], self.check_source('import org.koin.dsl.module\nval graph = module { singleOf(::Service) }', 'di/AppModule.kt'))
        self.assertTrue(self.check_source('import org.koin.android.ext.android.get\nfun service() = get<Service>()', 'di/AppModule.kt'))
        self.assertEqual([], self.check_source('import org.koin.dsl.module\nclass Service\nval graph = module { factory { Service(get()) } }', 'di/AppModule.kt'))
        self.assertTrue(self.check_source('import org.koin.dsl.module\nclass Service\nval graph = module { factory { Service(load = { get<Other>() }) } }', 'di/AppModule.kt'))
        self.assertEqual([], self.check_source('import org.koin.dsl.module\nimport org.koin.android.ext.android.get\nclass Service\nval graph = module { factory { Service(get()) } }', 'di/AppModule.kt'))
        self.assertTrue(self.check_source('import org.koin.dsl.module\nimport org.koin.android.ext.android.get\nclass Service\nval graph = module { factory { Service(load = { get<Other>() }) } }', 'di/AppModule.kt'))
        self.assertEqual([], self.check_source('import org.koin.mp.KoinPlatform\nclass Service\nclass AndroidComponentFactory : AppComponentFactory() { override fun instantiateService() = Service(KoinPlatform.getKoin().get()) }', 'di/AndroidComponentFactory.kt'))
        self.assertEqual([], self.check_source('import org.koin.mp.KoinPlatform\nclass Service\nclass AndroidComponentFactory : AppComponentFactory() { override fun instantiateService(name: String) = when (name) { "s" -> KoinPlatform.getKoin().get<Service>(); else -> Service() } }', 'di/AndroidComponentFactory.kt'))
        self.assertTrue(self.check_source('import org.koin.mp.KoinPlatform\nclass AndroidComponentFactory : AppComponentFactory() { fun service() = KoinPlatform.getKoin().get<Service>() }', 'di/AndroidComponentFactory.kt'))
        self.assertTrue(self.check_source('import org.koin.mp.KoinPlatform\nclass Service\nclass AndroidComponentFactory : AppComponentFactory() { override fun instantiateService() = when(true) { else -> Service(KoinPlatform.getKoin().get()) }; fun helper() = Service(KoinPlatform.getKoin().get()) }', 'di/AndroidComponentFactory.kt'))

    def test_provider_can_resolve_injected_dependencies_after_application_startup(self):
        imports = 'import org.koin.mp.KoinPlatform\nclass Provider\n'
        provider = 'class AndroidComponentFactory : AppComponentFactory() { override fun instantiateProvider() = Provider({ KoinPlatform.getKoin().get() }) }'
        self.assertEqual([], self.check_source(imports + provider, 'di/AndroidComponentFactory.kt'))
        self.assertTrue(self.check_source(imports + provider.replace('instantiateProvider', 'instantiateService'), 'di/AndroidComponentFactory.kt'))
        self.assertTrue(self.check_source(imports + provider.replace('Provider({', 'Provider({ run {').replace('get() })', 'get() } })'), 'di/AndroidComponentFactory.kt'))


if __name__ == '__main__':
    unittest.main()
