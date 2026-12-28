from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

from configuration_fixture import configure


CHECKS = Path(__file__).resolve().parents[1] / 'checks'
sys.path.insert(0, str(CHECKS))
from check_dependency_injection import check as injection
from check_failure_results import check as failures
from check_screen_boundaries import check as screens
from check_state_flows import check as state_flows
from configuration import load


class ConfigurationTest(unittest.TestCase):
    def configuration(self, root):
        configure(root, namespace='org.example.app', uiPackage='org.example.app.presentation',
                  resultType='org.example.app.outcomes.Outcome',
                  atomicWriter='org.example.app.persistence.persistAtomically',
                  componentFactory='org.example.app.wiring.EntryFactory')

    def source(self, root, name, text, *, module='app'):
        path = root / module / 'src/main/kotlin' / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        return path

    def test_component_factory_uses_the_configured_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.configuration(root)
            source = ('package org.example.app.wiring\nimport android.app.AppComponentFactory\n'
                      'import org.koin.mp.KoinPlatform\nclass Service\n'
                      'class EntryFactory : AppComponentFactory() { override fun instantiateService() = Service(KoinPlatform.getKoin().get()) }')
            path = self.source(root, 'wiring/EntryFactory.kt', source)
            self.assertEqual([], injection(root))
            path.write_text(source.replace('class EntryFactory', 'class OtherFactory'), encoding='utf-8')
            self.assertTrue(injection(root))

    def test_repository_factory_check_uses_each_modules_configured_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, componentFactory='org.example.app.wiring.EntryFactory',
                      modules={'feature': {'componentFactory': 'org.example.feature.wiring.FeatureFactory'}})
            source = ('package org.example.app.wiring\nimport android.app.AppComponentFactory\n'
                      'import org.koin.mp.KoinPlatform\nclass Service\n'
                      'class EntryFactory : AppComponentFactory() { override fun instantiateService() = Service(KoinPlatform.getKoin().get()) }')
            self.source(root, 'wiring/EntryFactory.kt', source)
            feature = source.replace('org.example.app.wiring', 'org.example.feature.wiring').replace('EntryFactory', 'FeatureFactory')
            path = self.source(root, 'wiring/FeatureFactory.kt', feature, module='feature')
            self.assertEqual([], injection(root))
            self.assertEqual([], injection(root, module='feature'))
            path.write_text(feature.replace('class FeatureFactory', 'class OtherFactory'), encoding='utf-8')
            self.assertTrue(any(str(path.relative_to(root)) in error for error in injection(root)))
            self.assertTrue(injection(root, module='feature'))

    def test_repository_result_check_uses_each_modules_configured_result(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, resultType='org.example.app.outcomes.Result',
                      modules={'feature': {'resultType': 'org.example.feature.outcomes.Result'}})
            source = ('package org.example.app.outcomes\n'
                      'fun load(): Result<Int, String> = Result.Success(1)')
            self.source(root, 'outcomes/Result.kt', source)
            path = self.source(root, 'outcomes/Result.kt', source.replace('org.example.app', 'org.example.feature'), module='feature')
            self.assertEqual([], failures(root))
            self.assertEqual([], failures(root, module='feature'))
            path.write_text('package org.example.feature.outcomes\n'
                            'fun load(): kotlin.Result<Int> = kotlin.Result.success(1)', encoding='utf-8')
            self.assertTrue(any('org.example.feature.outcomes.Result' in error for error in failures(root)))
            self.assertTrue(failures(root, module='feature'))

    def test_repository_atomic_check_uses_each_modules_configured_owner(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, atomicWriter='org.example.app.persistence.persistAtomically',
                      modules={'feature': {'atomicWriter': 'org.example.feature.persistence.saveAtomically'}})
            source = ('package org.example.app.persistence\nimport android.util.AtomicFile\n'
                      'fun AtomicFile.persistAtomically() { val stream = startWrite(); finishWrite(stream); failWrite(stream) }')
            self.source(root, 'persistence/Writer.kt', source)
            feature = source.replace('org.example.app', 'org.example.feature').replace('persistAtomically', 'saveAtomically')
            path = self.source(root, 'persistence/Writer.kt', feature, module='feature')
            self.assertEqual([], failures(root))
            self.assertEqual([], failures(root, module='feature'))
            path.write_text(feature.replace('saveAtomically', 'writeAtomically'), encoding='utf-8')
            self.assertTrue(any('org.example.feature.persistence.saveAtomically' in error for error in failures(root)))
            self.assertTrue(failures(root, module='feature'))

    def test_custom_shared_state_and_service_keep_screen_boundaries(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.configuration(root)
            self.source(root, 'HomeScreen.kt', 'package org.example.app.presentation.home\n'
                        'import androidx.compose.runtime.Composable\n@Composable fun HomeScreen() {}\ndata class Draft(val text: String)')
            shared = self.source(root, 'DifferentFile.kt', 'package org.example.app.model\n'
                                 'import org.example.app.presentation.home.Draft\ndata class SharedState(val draft: Draft)')
            self.assertTrue(any('shared domain data' in error for error in screens(root)))
            shared.write_text('package org.example.app.model\ndata class SharedState(val text: String)', encoding='utf-8')
            self.assertEqual([], screens(root))
            self.source(root, 'GlobalData.kt', 'package org.example.app.presentation\nclass GlobalData')
            self.source(root, 'Host.kt', 'package org.example.app.presentation\n'
                        'fun App(service: GlobalData) { NavDisplay {} }')
            self.assertTrue(any('domain dependency' in error for error in screens(root)))

    def test_repository_screen_check_uses_module_configuration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, modules={'feature': {'namespace': 'org.example.feature', 'uiPackage': 'org.example.feature.ui'}})
            self.source(root, 'HomeScreen.kt', 'package org.example.feature.ui.home\n'
                        'import androidx.compose.runtime.Composable\n@Composable fun HomeScreen() {}', module='feature')
            host = ('package org.example.feature.ui\nimport org.example.feature.ui.home.HomeScreen\n'
                    'fun App() { NavDisplay { HomeScreen() } }')
            path = self.source(root, 'App.kt', host, module='feature')
            self.assertEqual([], screens(root))
            self.source(root, 'Service.kt', 'package org.example.feature.work\nclass Service', module='feature')
            path.write_text(host.replace('fun App()', 'import org.example.feature.work.Service\nfun App(service: Service)'),
                            encoding='utf-8')
            self.assertTrue(any('domain dependency' in error for error in screens(root)))

    def test_result_and_atomic_owner_names_are_configurable(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.configuration(root)
            path = self.source(root, 'Writer.kt', 'package org.example.app.persistence\n'
                               'import android.util.AtomicFile\n'
                               'fun AtomicFile.persistAtomically() { val stream = startWrite(); finishWrite(stream); failWrite(stream) }')
            self.assertEqual([], failures(root))
            path.write_text(path.read_text(encoding='utf-8').replace('persistAtomically', 'writeAtomically'), encoding='utf-8')
            self.assertTrue(any('org.example.app.persistence.persistAtomically' in error for error in failures(root)))
            path.write_text('package org.example.app.outcomes\n'
                            'fun load(): Outcome<Int, String> = Outcome.Success(1)', encoding='utf-8')
            self.assertEqual([], failures(root))
            path.write_text('package org.example.app.outcomes\n'
                            '@IgnorableReturnValue fun load(): Outcome<Int, String> = Outcome.Success(1)', encoding='utf-8')
            self.assertTrue(any('cannot be ignorable' in error for error in failures(root)))
            path.write_text('package org.example.app.outcomes\nfun load(): Result<Int> = Result.success(1)', encoding='utf-8')
            self.assertTrue(any('org.example.app.outcomes.Outcome' in error for error in failures(root)))

    def test_stateful_type_configuration_allows_only_the_configured_helper(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, modules={'feature': {'statefulType': 'org.example.feature.util.Stateful'}})
            self.source(
                root,
                'util/Stateful.kt',
                'package org.example.feature.util\nimport kotlinx.coroutines.flow.StateFlow\n'
                'typealias Update<T> = (T.() -> T) -> Unit\n'
                'interface Stateful<T> { val state: StateFlow<T>; val update: Update<T> }',
                module='feature',
            )
            component = self.source(
                root,
                'Component.kt',
                'package org.example.feature\nimport kotlinx.coroutines.flow.StateFlow\n'
                'import org.example.feature.util.Stateful\n'
                'data class Snapshot(val count: Int = 0)\n'
                'class Component(private val holder: Stateful<Snapshot>) { val state: StateFlow<Snapshot> = holder.state }',
                module='feature',
            )
            self.assertEqual([], state_flows(root, module='feature'))
            self.assertEqual([], state_flows(root))
            component.write_text(
                'package org.example.feature\nimport kotlinx.coroutines.flow.StateFlow\n'
                'import org.example.feature.util.Stateful\n'
                'import org.example.feature.util.Update\n'
                'data class Snapshot(val count: Int = 0)\n'
                'class Component(override val state: StateFlow<Snapshot>, override val update: Update<Snapshot>) : Stateful<Snapshot>',
                encoding='utf-8',
            )
            self.assertTrue(state_flows(root, module='feature'))

    def test_missing_required_binding_names_the_configuration_key(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root, resultType='')
            with self.assertRaisesRegex(ValueError, 'resultType'):
                load(root, 'resultType')

    def test_copied_checks_run_from_another_application_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.configuration(root)
            copied = root / 'android-tooling/checks'
            shutil.copytree(CHECKS, copied, ignore=shutil.ignore_patterns('__pycache__'))
            self.source(root, 'Example.kt', 'package org.example.app\nclass Example')
            for script in copied.glob('check_*.py'):
                if script.name == 'check_inspections.py':
                    continue
                with self.subTest(script=script.name):
                    result = subprocess.run([sys.executable, str(script)], cwd=root, capture_output=True, text=True)
                    self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
