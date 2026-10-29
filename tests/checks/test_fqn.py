from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
from check_fqn import check, fix_source, references


class FullyQualifiedNameTest(unittest.TestCase):
    def test_detects_types_annotations_functions_and_templates(self):
        for source in (
            'val file = java.io.File(path)',
            'val type = kotlin.Unit::class',
            'val type = android.Manifest::class',
            '@androidx.test.filters.LargeTest class Example',
            'val state: com.example.State.Ready',
            'fun close() = kotlin.system.exitProcess(0)',
            'suspend fun wait() = kotlinx.coroutines.awaitCancellation()',
            'val text = "${java.io.File(path)}"',
            'val text = $$"""$${java.io.File(path)}"""',
            'val type: vendor.library.Example',
        ):
            with self.subTest(source=source):
                self.assertEqual(1, len(references(source)[0]))
                fixed = fix_source(source)
                self.assertEqual([], references(fixed)[0])
                self.assertEqual(fixed, fix_source(fixed))

    def test_keeps_headers_literals_comments_and_member_chains(self):
        for source in (
            'package com.example\nimport java.io.File\nval file = File(path)',
            'package com.example; import java.io.File; val file = File(path)',
            'val text = "java.io.File"',
            'val text = """java.io.File"""',
            'val text = $$"""${java.io.File(path)}"""',
            '// java.io.File\nval file = value',
            '/* java.io.File */ val file = value',
            'val value = app.projects.projects.first()',
            'val value = service.state.value',
            'val value = Destination.Chat(id)',
            'class Holder(val java: Wrapper) { fun value() = this.java.lang.String }',
            'class Holder : Base() { fun value() = super.java.lang.String }',
        ):
            with self.subTest(source=source):
                self.assertEqual([], references(source)[0])
                self.assertEqual(source, fix_source(source))

    def test_imports_first_type_and_keeps_nested_members(self):
        fixed = fix_source('package example\n\nval x = android.os.Build.VERSION.SDK_INT')
        self.assertIn('import android.os.Build', fixed)
        self.assertIn('val x = Build.VERSION.SDK_INT', fixed)
        self.assertNotIn('import android.os.Build.VERSION', fixed)

    def test_implicit_lambda_labels_keep_their_call_name(self):
        source = 'fun example() { com.example.SettingsPage { return@SettingsPage } }'
        fixed = fix_source(source)
        self.assertIn('import com.example.SettingsPage', fixed)
        self.assertNotIn(' as ', fixed)
        self.assertIn('SettingsPage { return@SettingsPage }', fixed)

    def test_reuses_imports_and_aliases(self):
        source = 'import java.io.File as DiskFile\nval x = java.io.File(path)'
        fixed = fix_source(source)
        self.assertEqual('import java.io.File as DiskFile\nval x = DiskFile(path)', fixed)
        self.assertEqual(1, fixed.count('import '))

    def test_preserves_conflicting_imports_and_implicit_bindings(self):
        source = 'import android.os.Process\nval a = Process.myPid()\nval b: java.lang.Process? = null'
        fixed = fix_source(source)
        self.assertIn('import java.lang.Process as JavaProcess', fixed)
        self.assertIn('val a = Process.myPid()', fixed)
        self.assertIn('val b: JavaProcess?', fixed)
        source = 'package com.example\nval a = R.drawable.icon\nval b = android.R.drawable.icon'
        fixed = fix_source(source)
        self.assertIn('import android.R as AndroidR', fixed)
        self.assertIn('val a = R.drawable.icon', fixed)
        self.assertIn('val b = AndroidR.drawable.icon', fixed)
        source = 'class File\nval a = java.io.File(path)'
        fixed = fix_source(source)
        self.assertIn('import java.io.File as JavaFile', fixed)
        self.assertIn('class File', fixed)

    def test_imported_function_shadowed_by_a_local_function_uses_alias(self):
        source = 'import kotlin.math.abs\nfun abs(value: Int) = 99\nval value = kotlin.math.abs(-1)\n'
        fixed = fix_source(source)
        self.assertIn('import kotlin.math.abs as kotlinAbs', fixed)
        self.assertIn('val value = kotlinAbs(-1)', fixed)
        self.assertIn('fun abs(value: Int) = 99', fixed)

    def test_real_function_alias_updates_its_implicit_label(self):
        source = 'fun withContext(block: () -> Unit) {}\nsuspend fun sample() { kotlinx.coroutines.withContext(context) { return@withContext } }'
        fixed = fix_source(source)
        self.assertIn('import kotlinx.coroutines.withContext as coroutinesWithContext', fixed)
        self.assertIn('return@coroutinesWithContext', fixed)
        self.assertEqual(fixed, fix_source(fixed))

    def test_namespace_named_values_only_shadow_their_own_scope(self):
        source = 'class Values(val lang: Lang)\nclass Lang(val String: String)\nfun local(java: Values) = java.lang.String\nval actual = java.io.File("x")\n'
        self.assertEqual(1, len(references(source)[0]))
        fixed = fix_source(source)
        self.assertIn('fun local(java: Values) = java.lang.String', fixed)
        self.assertIn('val actual = File("x")', fixed)
        source = 'fun local() { val java = value; java.lang.String }\nfun actual() = java.io.File("x")'
        self.assertEqual(1, len(references(source)[0]))
        self.assertIn('java.lang.String', fix_source(source))

    def test_semicolon_headers_stay_separate_from_new_imports(self):
        fixed = fix_source('package example; val x = java.io.File("x")\n')
        self.assertIn('import java.io.File\n val x = File("x")', fixed)
        self.assertEqual(fixed, fix_source(fixed))

    def test_project_package_catalog_covers_lowercase_functions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'app/src/main/Action.kt'
            source.parent.mkdir(parents=True)
            source.write_text('package custom.library\nfun action() {}', encoding='utf-8')
            caller = source.with_name('Caller.kt')
            caller.write_text('package sample\nfun call() = custom.library.action()', encoding='utf-8')
            self.assertEqual(1, len(check(root)))
            self.assertEqual([], check(root, fix=True))
            self.assertEqual([], check(root))
            self.assertIn('import custom.library.action', caller.read_text(encoding='utf-8'))

    def test_fix_preserves_line_endings_and_all_source_sets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for source_set in ('main', 'test', 'androidTest', 'debug', 'release'):
                path = root / f'app/src/{source_set}/Example.kt'
                path.parent.mkdir(parents=True)
                path.write_bytes(b'package example\r\n\r\nval x = java.io.File(path)\r\n')
            self.assertEqual(5, len(check(root)))
            self.assertEqual([], check(root, fix=True))
            self.assertEqual([], check(root))
            for path in root.rglob('*.kt'):
                content = path.read_bytes()
                self.assertNotIn(b'\n', content.replace(b'\r\n', b''))


if __name__ == '__main__':
    unittest.main()
