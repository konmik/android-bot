from pathlib import Path
import sys
import tempfile
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_component_architecture import (
    APP_DISPATCHERS_INSTANTIATION_MESSAGE,
    DEFERRED_MESSAGE,
    DISPATCHERS_MESSAGE,
    JSON_MESSAGE,
    JSON_TREE_MESSAGE,
    check,
)


class ComponentArchitectureTest(unittest.TestCase):
    def check_sources(self, sources, *, module=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for relative, text in sources.items():
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return check(root, module=module)

    def test_allows_shared_app_json_and_app_dispatchers_owners(self):
        errors = self.check_sources({
            'app/src/main/kotlin/com/example/util/AppJson.kt': (
                'package com.example.util\n'
                'import kotlinx.serialization.json.Json\n'
                'val appJson = Json { ignoreUnknownKeys = true }\n'
            ),
            'app/src/main/kotlin/com/example/util/AppDispatchers.kt': (
                'package com.example.util\n'
                'import kotlinx.coroutines.Dispatchers\n'
                'class AppDispatchers { val io = Dispatchers.IO }\n'
            ),
            'app/src/main/kotlin/com/example/Client.kt': (
                'package com.example\n'
                'import com.example.util.appJson\n'
                'import kotlinx.serialization.Serializable\n'
                '@Serializable data class Wire(val id: String)\n'
                'fun decode(text: String) = appJson.decodeFromString<Wire>(text)\n'
            ),
        }, module='app')
        self.assertEqual([], errors)

    def test_rejects_deferred_and_coroutine_async(self):
        errors = self.check_sources({
            'app/src/main/kotlin/com/example/Work.kt': (
                'package com.example\n'
                'import kotlinx.coroutines.Deferred\n'
                'import kotlinx.coroutines.async\n'
                'suspend fun run(scope: kotlinx.coroutines.CoroutineScope): Deferred<Int> = scope.async { 1 }\n'
            ),
        }, module='app')
        self.assertTrue(any(DEFERRED_MESSAGE in error for error in errors), errors)

    def test_rejects_dispatchers_io_outside_app_dispatchers(self):
        errors = self.check_sources({
            'app/src/main/kotlin/com/example/Work.kt': (
                'package com.example\n'
                'import kotlinx.coroutines.Dispatchers\n'
                'val io = Dispatchers.IO\n'
            ),
        }, module='app')
        self.assertEqual(1, len(errors), errors)
        self.assertIn(DISPATCHERS_MESSAGE, errors[0])

    def test_rejects_in_place_app_dispatchers_instantiation(self):
        errors = self.check_sources({
            'app/src/main/kotlin/com/example/Work.kt': (
                'package com.example\n'
                'import com.example.util.AppDispatchers\n'
                'val io = AppDispatchers().io\n'
            ),
            'app/src/main/kotlin/com/example/di/CoroutineModule.kt': (
                'package com.example.di\n'
                'import com.example.util.AppDispatchers\n'
                'fun create() = AppDispatchers()\n'
            ),
        }, module='app')
        self.assertEqual(1, len(errors), errors)
        self.assertIn(APP_DISPATCHERS_INSTANTIATION_MESSAGE, errors[0])

    def test_rejects_local_json_factory_and_json_trees(self):
        errors = self.check_sources({
            'app/src/main/kotlin/com/example/Wire.kt': (
                'package com.example\n'
                'import kotlinx.serialization.json.Json\n'
                'import kotlinx.serialization.json.JsonObject\n'
                'val local = Json { ignoreUnknownKeys = true }\n'
                'fun read(obj: JsonObject) = obj\n'
            ),
        }, module='app')
        self.assertTrue(any(JSON_MESSAGE in error for error in errors), errors)
        self.assertTrue(any(JSON_TREE_MESSAGE in error for error in errors), errors)

    def test_ignores_tests_and_respects_module_scoping(self):
        sources = {
            'app/src/test/kotlin/com/example/TestHelper.kt': (
                'package com.example\n'
                'import kotlinx.serialization.json.JsonObject\n'
                'fun read(obj: JsonObject) = obj\n'
            ),
            'other/src/main/kotlin/com/example/Other.kt': (
                'package com.example\n'
                'import kotlinx.coroutines.Dispatchers\n'
                'val io = Dispatchers.IO\n'
            ),
        }
        self.assertEqual([], self.check_sources(sources, module='app'))
        self.assertEqual(1, len(self.check_sources(sources, module='other')))


if __name__ == '__main__':
    unittest.main()
