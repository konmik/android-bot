from pathlib import Path
import sys
import tempfile
import unittest

from configuration_fixture import configure


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_screen_boundaries import check


UI = 'com.zoffl.android.bot.ui'


class ScreenBoundaryTest(unittest.TestCase):
    def errors(self, files):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root)
            for name, source in files.items():
                path = root / 'app/src' / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(source, encoding='utf-8')
            return check(root)

    def screen(self, package, extra=''):
        return f'package {UI}.{package}\nimport androidx.compose.runtime.Composable\n@Composable fun ExampleScreen() {{}}\n' + extra

    def routes(self):
        return f'package {UI}\nimport androidx.navigation3.runtime.NavKey\nsealed interface Destination : NavKey {{ data class Chat(val id: String) : Destination }}'

    def test_peer_types_functions_and_state_are_not_shared(self):
        first = self.screen('first', 'data class Draft(val text: String)\nval sharedDraft = Draft("")\nfun readDraft() = sharedDraft')
        for usage in ('import ' + UI + '.first.Draft\nval draft: Draft? = null',
                      'val draft: ' + UI + '.first.Draft? = null',
                      'import ' + UI + '.first.Draft as Other\nval draft: Other? = null',
                      'import ' + UI + '.first.sharedDraft\nval draft = sharedDraft',
                      'import ' + UI + '.first.readDraft\nval draft = readDraft()',
                      'import ' + UI + '.first.Draft\nval drafts: List<Draft> = emptyList()'):
            with self.subTest(usage=usage):
                self.assertTrue(self.errors({'main/kotlin/FirstScreen.kt': first, 'main/kotlin/SecondScreen.kt': self.screen('second', usage)}))

    def test_service_contract_cannot_reference_screen_owned_enum(self):
        files = {'main/kotlin/FirstScreen.kt': self.screen('first', 'enum class StatusKind { Error }'),
                 'main/kotlin/Pairing.kt': f'package {UI}.adb\nimport {UI}.first.StatusKind\ndata class PairingStatus(val kind: StatusKind)'}
        self.assertTrue(self.errors(files))
        files['main/kotlin/FirstScreen.kt'] = self.screen('first', f'import {UI}.adb.StatusKind\nval error = StatusKind.Error')
        files['main/kotlin/Pairing.kt'] = f'package {UI}.adb\nenum class StatusKind {{ Error }}\ndata class PairingStatus(val kind: StatusKind)'
        self.assertEqual([], self.errors(files))

    def test_destination_payloads_and_empty_events_are_allowed(self):
        source = f'package {UI}.first\nimport androidx.compose.runtime.Composable\nimport {UI}.Destination\n@Composable fun ExampleScreen(onNavigate: (Destination.Chat) -> Unit, onBack: () -> Unit) {{}}'
        self.assertEqual([], self.errors({'main/kotlin/Destination.kt': self.routes(), 'main/kotlin/FirstScreen.kt': source}))

    def test_entrypoint_raw_callback_arguments_are_rejected(self):
        for payload in ('String', 'Int', 'List<String>', 'String, Boolean'):
            source = f'package {UI}.first\nimport androidx.compose.runtime.Composable\n@Composable fun ExampleScreen(onNavigate: ({payload}) -> Unit) {{}}'
            with self.subTest(payload=payload):
                errors = self.errors({'main/kotlin/FirstScreen.kt': source})
                self.assertTrue(errors)
                self.assertIn('Destination object', errors[0])

    def test_child_control_callbacks_are_allowed(self):
        source = self.screen('first', '@Composable fun TextControl(onText: (String) -> Unit) {}')
        self.assertEqual([], self.errors({'main/kotlin/FirstScreen.kt': source}))

    def test_navigation_hosts_can_launch_screen_entrypoints(self):
        host = f'package {UI}\nimport {UI}.first.ExampleScreen\n@Composable fun App() {{ NavDisplay {{ ExampleScreen() }} }}'
        self.assertEqual([], self.errors({'main/kotlin/App.kt': host, 'main/kotlin/FirstScreen.kt': self.screen('first')}))
        self.assertEqual([], self.errors({'main/kotlin/SettingsScreen.kt': self.screen('settings', f'import {UI}.first.ExampleScreen\nfun App() {{ NavDisplay {{ ExampleScreen() }} }}'), 'main/kotlin/FirstScreen.kt': self.screen('first')}))

    def test_navigation_hosts_cannot_take_screen_state_or_business_dependencies(self):
        files = {'main/kotlin/FirstScreen.kt': self.screen('first', 'data class Draft(val value: String)'),
                 'main/kotlin/App.kt': f'package {UI}\nimport {UI}.first.Draft\nfun App() {{ NavDisplay {{}}; val value: Draft? = null }}'}
        self.assertTrue(self.errors(files))
        files['main/kotlin/App.kt'] = f'package {UI}\nclass AppStateService\nfun App(service: AppStateService) {{ NavDisplay {{}} }}'
        self.assertTrue(self.errors(files))

    def test_shared_components_and_domain_contracts_are_allowed(self):
        files = {'main/kotlin/FirstScreen.kt': self.screen('first', f'import {UI}.components.Card\nimport com.zoffl.android.bot.projects.ProjectRepository\nval repository: ProjectRepository? = null\nfun content() = Card()'),
                 'main/kotlin/Card.kt': f'package {UI}.components\nfun Card() {{}}',
                 'main/kotlin/ProjectRepository.kt': 'package com.zoffl.android.bot.projects\nclass ProjectRepository'}
        self.assertEqual([], self.errors(files))

    def test_appstate_contains_no_screen_state_or_routes(self):
        for usage in ('import ' + UI + '.first.Draft\ndata class AppState(val value: Draft)',
                      'import ' + UI + '.Destination\ndata class AppState(val value: Destination)'):
            files = {'main/kotlin/FirstScreen.kt': self.screen('first', 'data class Draft(val value: String)'),
                     'main/kotlin/Destination.kt': self.routes(),
                     'main/kotlin/AppState.kt': f'package {UI}\n' + usage}
            with self.subTest(usage=usage):
                self.assertTrue(self.errors(files))

    def test_typealiases_nested_types_and_wildcards_do_not_hide_screen_dependencies(self):
        first = self.screen('first', 'class Container { class Draft }')
        for usage in (f'import {UI}.first.Container\nval draft: Container.Draft? = null',
                      f'import {UI}.first.*\nval draft: Container.Draft? = null',
                      f'import {UI}.first.*\nimport kotlin.collections.*\nval draft: Container.Draft? = null',
                      f'import {UI}.first.Container\ntypealias Alias = Container.Draft\nval draft: Alias? = null'):
            with self.subTest(usage=usage):
                self.assertTrue(self.errors({'main/kotlin/FirstScreen.kt': first, 'main/kotlin/SecondScreen.kt': self.screen('second', usage)}))
        files = {'main/kotlin/FirstScreen.kt': first,
                 'main/kotlin/Alias.kt': f'package com.zoffl.android.bot.shared\nimport {UI}.first.Container\ntypealias Alias = Container.Draft',
                 'main/kotlin/SecondScreen.kt': self.screen('second', 'import com.zoffl.android.bot.shared.Alias\nval draft: Alias? = null')}
        self.assertTrue(self.errors(files))

    def test_literals_comments_and_test_sources_are_ignored(self):
        source = self.screen('second', 'val text = "com.zoffl.android.bot.ui.first.Draft"\n/* outer /* nested */ com.zoffl.android.bot.ui.first.Draft */')
        files = {'main/kotlin/FirstScreen.kt': self.screen('first', 'class Draft'), 'main/kotlin/SecondScreen.kt': source,
                 'test/kotlin/Fixture.kt': f'package fixture\nimport {UI}.first.Draft\nval value: Draft? = null'}
        self.assertEqual([], self.errors(files))
        files['debug/kotlin/OtherScreen.kt'] = self.screen('other', f'import {UI}.first.Draft\nval value: Draft? = null')
        self.assertTrue(self.errors(files))

    def test_composition_root_and_activity_wiring_are_allowed(self):
        files = {'main/kotlin/FirstScreen.kt': self.screen('first', 'class FirstViewModel'),
                 'main/kotlin/Module.kt': f'package com.zoffl.android.bot.di\nimport {UI}.first.FirstViewModel\nfun create() = FirstViewModel()',
                 'main/kotlin/MainActivity.kt': f'package com.zoffl.android.bot\nimport androidx.activity.ComponentActivity\nimport {UI}.first.FirstViewModel\nclass MainActivity(val model: FirstViewModel) : ComponentActivity()'}
        self.assertEqual([], self.errors(files))

    def test_di_segment_and_shared_components_do_not_hide_screen_contracts(self):
        first = self.screen('home', 'class HomeDraft')
        for package in ('dialog', 'components'):
            files = {'main/kotlin/HomeScreen.kt': first,
                     'main/kotlin/Bridge.kt': f'package {UI}.{package}\nimport {UI}.home.HomeDraft\nclass Bridge(val draft: HomeDraft)'}
            with self.subTest(package=package):
                self.assertTrue(self.errors(files))

    def test_aliased_and_qualified_navigation_hosts_keep_domain_operations_out(self):
        for imports, name in (('import androidx.navigation3.ui.NavDisplay as Host', 'Host'), ('', 'androidx.navigation3.ui.NavDisplay')):
            files = {'main/kotlin/Api.kt': 'package com.zoffl.android.bot.work\nclass Api',
                     'main/kotlin/SettingsScreen.kt': f'package {UI}.settings\nimport androidx.compose.runtime.Composable\nimport com.zoffl.android.bot.work.Api\n{imports}\n@Composable fun SettingsScreen() {{ val api = Api(); {name}() }}'}
            with self.subTest(name=name):
                self.assertTrue(self.errors(files))

    def test_callback_aliases_and_return_values_cannot_carry_screen_data(self):
        for signature in ('typealias OnSelect = (String) -> Unit', 'typealias OnSelect = () -> String'):
            files = {'main/kotlin/Contract.kt': f'package com.zoffl.android.bot.shared\n{signature}',
                     'main/kotlin/HomeScreen.kt': f'package {UI}.home\nimport androidx.compose.runtime.Composable\nimport com.zoffl.android.bot.shared.OnSelect\n@Composable fun HomeScreen(onSelect: OnSelect) {{}}'}
            with self.subTest(signature=signature):
                self.assertTrue(self.errors(files))
        files = {'main/kotlin/Destination.kt': self.routes(),
                 'main/kotlin/Contract.kt': f'package {UI}\ntypealias OnSelect = (Destination.Chat) -> Unit',
                 'main/kotlin/HomeScreen.kt': f'package {UI}.home\nimport androidx.compose.runtime.Composable\nimport {UI}.OnSelect\n@Composable fun HomeScreen(onSelect: OnSelect) {{}}'}
        self.assertEqual([], self.errors(files))


if __name__ == '__main__':
    unittest.main()
