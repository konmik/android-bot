from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_viewmodels import check


class ViewModelTest(unittest.TestCase):
    def errors(self, sources):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, text in sources.items():
                path = root / 'app/src' / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root)

    def source(self, usage):
        lines = usage.splitlines()
        imports = '\n'.join(line for line in lines if line.startswith('import '))
        body = '\n'.join(line for line in lines if not line.startswith('import '))
        return {'main/kotlin/Example.kt': 'package example\nimport androidx.lifecycle.ViewModel\n' + imports + '\nclass Example : ViewModel()\n' + body}

    def test_koin_declarations_allow_construction(self):
        for usage in (
            'import org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::Example) }',
            'import org.koin.core.module.dsl.viewModel\nval graph = module { viewModel { Example() } }',
            'import org.koin.core.module.dsl.viewModel as declaration\nval graph = module { declaration { Example() } }',
            'val graph = module { org.koin.core.module.dsl.viewModel { Example() } }',
        ):
            with self.subTest(usage=usage):
                self.assertEqual([], self.errors(self.source(usage)))

    def test_registered_named_construction_function_is_allowed(self):
        usage = 'import org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::createExample) }\nfun createExample() = Example()'
        self.assertEqual([], self.errors(self.source(usage)))

    def test_unregistered_named_construction_function_is_rejected(self):
        self.assertTrue(self.errors(self.source('fun createExample() = Example()')))

    def test_missing_and_wrong_kind_declarations_fail(self):
        for usage in ('', 'val graph = module { singleOf(::Example) }', 'val graph = module { factory { Example() } }', '// viewModelOf(::Example)', 'val text = "viewModelOf(::Example)"'):
            with self.subTest(usage=usage):
                self.assertTrue(self.errors(self.source(usage)))

    def test_manual_creation_and_references_fail(self):
        registration = 'import org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::Example) }\n'
        for usage in ('val model = Example()', 'val create = ::Example', 'val model = example.Example()', 'typealias Alias = Example\nval model = Alias()', 'val model = "${Example()}"'):
            with self.subTest(usage=usage):
                self.assertTrue(self.errors(self.source(registration + usage)))

    def test_aliased_viewmodel_type_is_detected(self):
        sources = {
            'main/kotlin/Example.kt': 'package example\nimport androidx.lifecycle.ViewModel as Base\nclass Example : Base()',
            'main/kotlin/Graph.kt': 'package graph\nimport example.Example as Model\nimport org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::Model) }',
        }
        self.assertEqual([], self.errors(sources))
        sources['main/kotlin/Other.kt'] = 'package other\nimport example.Example as Model\nval model = Model()'
        self.assertTrue(self.errors(sources))

    def test_androidx_factories_are_rejected(self):
        for usage in (
            'import androidx.lifecycle.viewmodel.compose.viewModel\nval model = viewModel<Example>()',
            'import androidx.lifecycle.viewmodel.compose.viewModel as create\nval model = create<Example>()',
            'val model = androidx.lifecycle.viewmodel.compose.viewModel<Example>()',
            'import androidx.activity.viewModels\nval model by viewModels<Example>()',
            'import androidx.lifecycle.ViewModelProvider\nval provider = ViewModelProvider(owner)',
        ):
            with self.subTest(usage=usage):
                self.assertTrue(self.errors({'main/kotlin/Other.kt': usage}))

    def test_test_constructors_stay_available_and_variants_are_checked(self):
        sources = self.source('import org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::Example) }')
        sources['test/kotlin/Fixture.kt'] = 'package example\nval model = Example()'
        sources['androidTest/kotlin/Fixture.kt'] = 'package example\nval model = Example()'
        self.assertEqual([], self.errors(sources))
        sources['debug/kotlin/Other.kt'] = 'package example\nval model = Example()'
        self.assertTrue(self.errors(sources))

    def test_delayed_construction_is_not_a_viewmodel_declaration(self):
        self.assertTrue(self.errors(self.source('import org.koin.core.module.dsl.viewModel\nval graph = module { viewModel { remember { Example() } } }')))

    def test_wildcard_imports_cannot_hide_viewmodels(self):
        self.assertTrue(self.errors({'main/kotlin/Example.kt': 'import androidx.lifecycle.*\nclass Example : ViewModel()\nval manual = Example()'}))

    def test_nested_and_aliased_types_cannot_hide_construction(self):
        sources = {
            'main/kotlin/Example.kt': 'package example\nimport androidx.lifecycle.ViewModel\nimport org.koin.core.module.dsl.viewModel\nclass Outer { class Nested : ViewModel(); fun graph() = module { viewModel { Nested() } } }',
        }
        self.assertEqual([], self.errors(sources))
        sources['main/kotlin/Other.kt'] = 'package example\nval manual = Outer.Nested()'
        self.assertTrue(self.errors(sources))
        sources['main/kotlin/Other.kt'] = 'package example\nval manual = Outer::Nested'
        self.assertTrue(self.errors(sources))
        sources['main/kotlin/Other.kt'] = 'package example\nimport org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(Outer::Nested) }'
        self.assertEqual([], self.errors(sources))
        sources = self.source('import org.koin.core.module.dsl.viewModelOf\nval graph = module { viewModelOf(::Example) }')
        sources['main/kotlin/Alias.kt'] = 'package example\ntypealias Alias = Example'
        sources['main/kotlin/Other.kt'] = 'package example\nval manual = Alias()'
        self.assertTrue(self.errors(sources))

    def test_viewmodel_base_can_follow_an_interface(self):
        self.assertTrue(self.errors({'main/kotlin/Example.kt': 'import androidx.lifecycle.ViewModel\nclass Example : Runnable, ViewModel() { override fun run() {} }\nval manual = Example()'}))

    def test_generic_constructors_cannot_bypass_koin(self):
        self.assertTrue(self.errors({'main/kotlin/Example.kt': 'import androidx.lifecycle.ViewModel\nimport org.koin.core.module.dsl.viewModel\nclass Example<T> : ViewModel()\nval graph = module { viewModel { Example<String>() } }\nval manual = Example<Int>()'}))

    def test_anonymous_viewmodels_require_koin_construction(self):
        self.assertTrue(self.errors({'main/kotlin/Example.kt': 'import androidx.lifecycle.ViewModel\nval manual = object : ViewModel() {}'}))
        self.assertEqual([], self.errors({'main/kotlin/Example.kt': 'import androidx.lifecycle.ViewModel\nimport org.koin.core.module.dsl.viewModel\nval graph = module { viewModel { object : ViewModel() {} } }'}))


if __name__ == '__main__':
    unittest.main()
