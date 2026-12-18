import json
from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_compose_effects import check


class ComposeEffectsTest(unittest.TestCase):
    def check_sources(self, sources, exemptions=None, module=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            if exemptions is not None:
                (root / 'android-tooling.json').write_text(
                    json.dumps({'composeEffectExemptions': exemptions}),
                    encoding='utf-8',
                )
            for name, text in sources.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root, module=module)

    def test_direct_compose_and_lifecycle_effects_are_rejected(self):
        cases = [
            ('androidx.compose.runtime.SideEffect', 'SideEffect { }'),
            ('androidx.compose.runtime.LaunchedEffect', 'LaunchedEffect(Unit) { }'),
            ('androidx.compose.runtime.DisposableEffect', 'DisposableEffect(Unit) { onDispose { } }'),
            ('androidx.compose.runtime.produceState', 'val value = produceState(0) { value = 1 }'),
            ('androidx.lifecycle.compose.LifecycleEventEffect', 'LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { }'),
            ('androidx.lifecycle.compose.LifecycleStartEffect', 'LifecycleStartEffect(Unit) { onStopOrDispose { } }'),
            ('androidx.lifecycle.compose.LifecycleResumeEffect', 'LifecycleResumeEffect(Unit) { onPauseOrDispose { } }'),
        ]
        for target, call in cases:
            with self.subTest(target=target):
                errors = self.check_sources({
                    'app/src/main/kotlin/Example.kt': (
                        f'package example\nimport {target}\nfun Screen() {{ {call} }}\n'
                    ),
                })
                self.assertEqual(1, len(errors))

    def test_aliased_imports_qualified_calls_and_effect_helpers_are_rejected(self):
        cases = [
            'import androidx.compose.runtime.SideEffect as RunLater\nfun Screen() { RunLater { } }',
            'import androidx.lifecycle.compose.LifecycleResumeEffect as OnResume\nfun Screen() { OnResume(Unit) { } }',
            'fun Screen() { androidx.compose.runtime.LaunchedEffect(Unit) { } }',
            'fun Screen() { androidx.compose.runtime.produceState(0) { value = 1 } }',
            'import androidx.compose.runtime.RememberObserver\nfun Screen() { val o = object : RememberObserver { } }',
            'import androidx.compose.runtime.RememberObserver as Hook\nfun Screen() { val o = object : Hook { } }',
            'import androidx.compose.runtime.RememberObserver\ntypealias LocalHook = RememberObserver\nclass Helper : LocalHook',
            'fun Screen() { currentComposer.recordSideEffect { } }',
            'import androidx.compose.runtime.SideEffect\nfun Screen() { `SideEffect` { } }',
            'import androidx.compose.runtime.*\nfun Screen() { }',
            'import androidx.lifecycle.compose.*\nfun Screen() { }',
        ]
        for body in cases:
            with self.subTest(body=body):
                errors = self.check_sources({'app/src/main/kotlin/Example.kt': 'package example\n' + body + '\n'})
                self.assertTrue(errors, f'Expected error for: {body}')

    def test_ordinary_state_reads_comments_strings_and_unrelated_symbols_are_allowed(self):
        source = '\n'.join((
            'package example',
            'import androidx.compose.runtime.Composable',
            'import androidx.compose.runtime.collectAsState',
            'import androidx.compose.runtime.derivedStateOf',
            'import androidx.compose.runtime.getValue',
            'import androidx.compose.runtime.mutableStateOf',
            'import androidx.compose.runtime.remember',
            'import androidx.compose.runtime.rememberCoroutineScope',
            'import androidx.compose.ui.Modifier',
            'import androidx.compose.ui.layout.onPlaced',
            '// SideEffect { }',
            '/* LaunchedEffect(Unit) { } */',
            'private fun SideEffect(block: () -> Unit) = block()',
            '@Composable fun Screen(model: Model) {',
            '    val label = "DisposableEffect produceState LifecycleResumeEffect"',
            '    val state by model.state.collectAsState()',
            '    val derived = remember { derivedStateOf { state } }',
            '    var local by remember { mutableStateOf(label) }',
            '    val scope = rememberCoroutineScope()',
            '    SideEffect { local = derived.value.toString() }',
            '    Modifier.onPlaced { scope.hashCode() }',
            '}',
        ))
        self.assertEqual([], self.check_sources({'app/src/main/kotlin/Example.kt': source + '\n'}))

    def test_scoped_exemptions_allow_exact_uses_and_reject_excess_or_unexempted_owners(self):
        source = '\n'.join((
            'package example',
            'import androidx.compose.runtime.LaunchedEffect',
            'import androidx.compose.runtime.SideEffect',
            'fun Allowed() {',
            '    LaunchedEffect(Unit) { return@LaunchedEffect }',
            '}',
            'fun Other() {',
            '    SideEffect { }',
            '}',
        ))
        exemptions = [{
            'path': 'app/src/main/kotlin/Example.kt',
            'owner': 'Allowed',
            'effect': 'LaunchedEffect',
            'count': 1,
            'reason': 'Requires frame-synchronized scroll animation.',
        }]
        errors = self.check_sources({'app/src/main/kotlin/Example.kt': source + '\n'}, exemptions=exemptions)
        self.assertEqual(1, len(errors))
        self.assertIn('SideEffect in Other', errors[0])

        clean = '\n'.join((
            'package example',
            'import androidx.compose.runtime.LaunchedEffect',
            'fun Allowed() { LaunchedEffect(Unit) { return@LaunchedEffect } }',
        ))
        self.assertEqual([], self.check_sources({'app/src/main/kotlin/Example.kt': clean + '\n'}, exemptions=exemptions))

    def test_test_sources_are_checked_and_stale_or_reasonless_exemptions_fail(self):
        test_file = 'app/src/androidTest/kotlin/FixtureTest.kt'
        source = 'package example\nimport androidx.compose.runtime.SideEffect\nfun Fixture() { SideEffect { } }\n'
        self.assertTrue(self.check_sources({test_file: source}))

        missing_reason = [{
            'path': test_file,
            'owner': 'Fixture',
            'effect': 'SideEffect',
            'count': 1,
            'reason': '   ',
        }]
        self.assertTrue(self.check_sources({test_file: source}, exemptions=missing_reason))

        stale = [{
            'path': test_file,
            'owner': 'Fixture',
            'effect': 'SideEffect',
            'count': 2,
            'reason': 'Only one call actually exists.',
        }]
        errors = self.check_sources({test_file: source}, exemptions=stale)
        self.assertEqual(1, len(errors))
        self.assertIn('Stale composeEffectExemptions', errors[0])

        exact = [{
            'path': test_file,
            'owner': 'Fixture',
            'effect': 'SideEffect',
            'count': 1,
            'reason': 'Syncs mutable test inputs into fixture state.',
        }]
        self.assertEqual([], self.check_sources({test_file: source}, exemptions=exact))


if __name__ == '__main__':
    unittest.main()
