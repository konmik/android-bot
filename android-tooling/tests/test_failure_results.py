from pathlib import Path
import sys
import tempfile
import unittest

from configuration_fixture import configure


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'checks'))
from check_failure_results import check


class FailureResultTest(unittest.TestCase):
    def errors(self, source, source_set='main'):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root)
            path = root / f'app/src/{source_set}/kotlin/Example.kt'
            path.parent.mkdir(parents=True)
            path.write_text('package example\n' + source, encoding='utf-8')
            return check(root)

    def test_normal_failure_throws_and_guards_are_rejected(self):
        for source in (
            'fun fail() { throw IllegalArgumentException("bad input") }',
            'fun fail() = require(false) { "bad input" }',
            'fun fail() = check(false) { "bad state" }',
            'fun fail() = requireNotNull(value)',
            'fun fail() = checkNotNull(value)',
            'fun fail() = error("bad input")',
            'fun fail() = runCatching { operation() }',
            'fun fail() = kotlin.require(false)',
            'import kotlin.require as validate\nfun fail() = validate(false)',
            'val validate = ::require',
            'val failure = "${error("bad input")}"',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))

    def test_old_result_and_exceptional_async_channels_are_rejected(self):
        for source in (
            'fun fail(): Result<Int> = Result.success(1)',
            'fun fail(): kotlin.Result<Int> = kotlin.Result.success(1)',
            'import kotlin.Result as Outcome\nfun fail(): Outcome<Int> = Outcome.success(1)',
            'fun fail() = result.getOrThrow()',
            'fun fail() = pending.completeExceptionally(IOException("broken"))',
            'fun fail() = continuation.resumeWithException(IOException("broken"))',
            'val complete = pending::completeExceptionally',
            'fun fail() { callbackFlow { close(IOException("broken")) } }',
            'fun fail() { try { read() } catch (failure: Exception) { channel.close(failure) } }',
            'import java.io.IOException as IoFailure\nfun fail() = channel.close(IoFailure("broken"))',
            'fun fail(reason: Throwable) = channel.close(reason)',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))

    def test_cancellation_is_control_flow(self):
        for source in (
            'import kotlinx.coroutines.CancellationException\nfun stop() { throw CancellationException("stopped") }',
            'import kotlin.coroutines.cancellation.CancellationException as Stopped\nfun stop() { try { read() } catch (error: Stopped) { throw error } }',
            'import java.util.concurrent.CancellationException\nfun stop() { try { read() } catch (cancelled: CancellationException) { throw cancelled } }',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.errors(source))
        self.assertTrue(self.errors('fun fail() { try { read() } catch (cancelled: IOException) { throw cancelled } }'))
        self.assertTrue(self.errors('import kotlinx.coroutines.CancellationException\nfun fail() { try { read() } catch (error: CancellationException) { try { read() } catch (error: IOException) { throw error } } }'))

    def test_native_overrides_keep_only_their_exception_contract(self):
        for source in (
            'import java.io.OutputStream\nimport java.io.IOException\nval stream = object : OutputStream() { override fun write(value: Int) { throw IOException("closed") } }',
            'import java.io.OutputStream as Output\nimport java.io.IOException\nclass Stream : Output() { override fun write(value: Int) { throw IOException("closed") } }',
            'import java.nio.file.SimpleFileVisitor\nimport java.nio.file.Path\nimport java.io.IOException\nval visitor = object : SimpleFileVisitor<Path>() { override fun postVisitDirectory(path: Path, error: IOException?) { if (error != null) throw error } }',
            'import kotlinx.serialization.json.JsonTransformingSerializer\nimport kotlinx.serialization.json.JsonElement\nimport kotlinx.serialization.SerializationException\nobject Parser : JsonTransformingSerializer<Value>(serializer()) { override fun transformDeserialize(value: JsonElement): JsonElement = when (value) { else -> throw SerializationException("bad data") } }',
            'import android.content.ContentProvider\nimport android.os.Bundle\nimport android.os.Binder\nimport android.net.Uri\nclass Provider : ContentProvider() { override fun call(method: String, arg: String?, extras: Bundle?): Bundle { if (Binder.getCallingUid() != 2000) throw SecurityException("not authorized") } override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor = throw UnsupportedOperationException() }',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.errors(source))
        for source in (
            'import java.io.IOException\nfun read() { throw IOException("broken") }',
            'import java.io.OutputStream\nimport java.io.IOException\nclass Stream : OutputStream() { fun read() { throw IOException("broken") } }',
            'import java.io.OutputStream\nclass Stream : OutputStream() { override fun write(value: Int) { throw IllegalStateException("bad state") } }',
            'class Business : BusinessPort { override fun write(value: Int) { throw IOException("broken") } }',
            'import java.io.OutputStream\nclass Stream : OutputStream() { override fun write(value: Int) { fun fail() { throw IOException("broken") } } }',
            'import java.io.OutputStream\nimport java.io.IOException\nclass Stream : OutputStream() { override fun write(value: String) { throw IOException("broken") } }',
            'import java.io.OutputStream\nimport business.IOException\nclass Stream : OutputStream() { override fun write(value: Int) { throw IOException("broken") } }',
            'import android.content.ContentProvider\nclass Provider : ContentProvider() { override fun call() { throw SecurityException("bad input") } }',
            'import android.content.ContentProvider\nimport android.os.Bundle\nclass Provider : ContentProvider() { override fun call(method: String, arg: String?, extras: Bundle?): Bundle { throw SecurityException("bad input") } }',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))

    def test_custom_failure_exception_classes_are_rejected(self):
        for source in (
            'class DeviceFailure(message: String) : Exception(message)',
            'class Connected : RuntimeException()',
            'class Broken : AssertionError()',
            'import java.io.IOException as IoFailure\nclass Failure : IoFailure()',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))

    def test_fatal_control_flow_is_proven_by_type_and_guard(self):
        for source in (
            'fun operation() { try { read() } catch (failure: Error) { throw failure } }',
            'fun operation() { try { read() } catch (failure: Throwable) { if (failure !is Exception) throw failure } }',
            'fun operation() { try { read() } catch (failure: Throwable) { if (completedNormally && failure !is Exception) { throw failure } } }',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.errors(source))
        for source in (
            'fun operation() { throw Error("business failure") }',
            'fun operation() { try { read() } catch (failure: Throwable) { throw failure } }',
            'fun operation() { try { read() } catch (failure: Throwable) { if (true || failure !is Exception) throw failure } }',
            'fun operation() { try { read() } catch (failure: Throwable) { if (!(failure !is Exception)) throw failure } }',
            'fun operation() { try { read() } catch (failure: Exception) { if (failure !is Exception) throw failure } }',
            'fun operation() { try { read() } catch (failure: Throwable) { if (failure !is Exception) { try { read() } catch (failure: Throwable) { throw failure } } } }',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))

    def test_atomic_file_transactions_have_one_qualified_owner(self):
        source = 'import android.util.AtomicFile\nfun AtomicFile.writeAtomically() { val stream = startWrite(); finishWrite(stream); failWrite(stream) }'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root)
            path = root / 'app/src/main/kotlin/AtomicFileWrite.kt'
            path.parent.mkdir(parents=True)
            path.write_text('package com.zoffl.android.bot.storage\n' + source, encoding='utf-8')
            self.assertEqual([], check(root))
            for invalid in (
                'package other\n' + source,
                'package com.zoffl.android.bot.storage\nfun writeAtomically() { startWrite() }',
                'package com.zoffl.android.bot.storage\nimport android.util.AtomicFile\nclass Other { fun AtomicFile.writeAtomically() { startWrite() } }',
                'package com.zoffl.android.bot.storage\nimport android.util.AtomicFile\nfun wrapper() { fun AtomicFile.writeAtomically() { startWrite() } }',
            ):
                path.write_text(invalid, encoding='utf-8')
                self.assertTrue(check(root))
        self.assertTrue(self.errors('fun save() { val stream = file.startWrite(); file.finishWrite(stream) }'))

    def test_atomic_writer_owns_only_exclusive_private_helpers(self):
        header = 'package com.zoffl.android.bot.storage\nimport android.util.AtomicFile\n'
        writer = 'fun AtomicFile.writeAtomically() { startWrite(); rollback() }\n'
        helper = 'private fun AtomicFile.rollback() { failWrite(stream) }\n'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            configure(root)
            path = root / 'app/src/main/kotlin/AtomicFileWrite.kt'
            path.parent.mkdir(parents=True)
            for source in (
                writer + helper,
                'fun AtomicFile.writeAtomically() { cleanup() }\nprivate fun AtomicFile.cleanup() { rollback() }\n' + helper,
                writer + helper + 'fun other() { unrelated() }\nprivate fun unrelated() {}',
            ):
                with self.subTest(source=source):
                    path.write_text(header + source, encoding='utf-8')
                    self.assertEqual([], check(root))
            for source in (
                writer + helper + 'fun AtomicFile.save() { rollback() }',
                writer + helper + 'fun AtomicFile.save() = ::rollback',
                'fun AtomicFile.writeAtomically() { registerForLater(::rollback) }\n' + helper,
                'fun AtomicFile.writeAtomically(callback: () -> Unit = ::rollback) { rollback() }\n' + helper,
                'fun AtomicFile.writeAtomically(rollback: () -> Unit) { rollback() }\n' + helper,
                'fun AtomicFile.writeAtomically() { val rollback = callback; rollback() }\n' + helper,
                writer + helper + 'val cleanup = AtomicFile::rollback',
                helper,
                writer + helper.replace('private ', ''),
                writer + helper + 'private fun AtomicFile.rollback(other: Int) {}',
                'fun AtomicFile.writeAtomically() { fun rollback() { failWrite(stream) }; rollback() }',
                'class Other { private fun AtomicFile.rollback() { failWrite(stream) } }',
                'fun AtomicFile.writeAtomically() { cleanup() }\nprivate fun AtomicFile.cleanup() { rollback() }\n' + helper + 'fun AtomicFile.save() { cleanup() }',
                (writer + helper).replace('AtomicFile.rollback', 'String.rollback'),
            ):
                with self.subTest(source=source):
                    path.write_text(header + source, encoding='utf-8')
                    self.assertTrue(check(root))
            path.write_text(header + writer, encoding='utf-8')
            other = path.with_name('Other.kt')
            other.write_text(header + helper, encoding='utf-8')
            self.assertTrue(check(root))
            other.unlink()
            path.write_text((header + writer + helper).replace('com.zoffl.android.bot.storage', 'other'), encoding='utf-8')
            self.assertTrue(check(root))

    def test_result_cannot_disable_must_use_checking(self):
        for source in (
            'import com.zoffl.android.bot.result.Result\n@IgnorableReturnValue fun save(): Result<Unit, String> = Result.Success(Unit)',
            'import com.zoffl.android.bot.result.Result as Outcome\n@IgnorableReturnValue fun save(): Outcome<Unit, String> = Outcome.Success(Unit)',
            '@kotlin.IgnorableReturnValue fun save(): com.zoffl.android.bot.result.Result<Unit, String> = com.zoffl.android.bot.result.Result.Success(Unit)',
            'import com.zoffl.android.bot.result.Result\ntypealias Outcome<T, E> = Result<T, E>\n@IgnorableReturnValue fun save(): Outcome<Unit, String> = Outcome.Success(Unit)',
            '@IgnorableReturnValue fun save() = Result.Success(Unit)',
            '@Suppress("RETURN_VALUE_NOT_USED") fun save() {}',
            '@Suppress("ALL") fun save() {}',
            '@file:Suppress("RETURN_VALUE_NOT_USED_COERCION")\nfun save() {}',
            'import kotlin.Suppress as Silence\n@Silence("RETURN_VALUE_NOT_USED") fun save() {}',
        ):
            with self.subTest(source=source):
                self.assertTrue(self.errors(source))
        self.assertEqual([], self.errors('@IgnorableReturnValue fun finish(): Job = job'))

    def test_wildcard_imports_preserve_contract_identity(self):
        self.assertEqual([], self.errors('import java.io.*\nimport kotlinx.coroutines.*\nval stream = object : OutputStream() { override fun write(value: Int) { throw IOException("closed") } }\nfun stop() { try { read() } catch (cancelled: CancellationException) { throw cancelled } }'))
        self.assertEqual([], self.errors('import com.zoffl.android.bot.result.*\nfun load(): Result<Int, String> = Result.Failure("missing")'))
        self.assertTrue(self.errors('import kotlin.*\nfun fail() = require(false)'))

    def test_coroutine_exception_handler_is_rejected(self):
        for source in (
            'import kotlinx.coroutines.CoroutineExceptionHandler\nval handler = CoroutineExceptionHandler { _, _ -> }',
            'val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }',
            'import kotlinx.coroutines.*\nval handler = CoroutineExceptionHandler { _, _ -> }',
            'import kotlinx.coroutines.CoroutineExceptionHandler as ErrorHandler\nval handler = ErrorHandler { _, _ -> }',
            'import kotlinx.coroutines.CoroutineExceptionHandler\ntypealias ErrorHandler = CoroutineExceptionHandler\nfun create(): ErrorHandler = ErrorHandler { _, _ -> }',
            'import kotlinx.coroutines.CoroutineExceptionHandler\nval handler = object : CoroutineExceptionHandler { override val key = CoroutineExceptionHandler.Key }',
            'import kotlinx.coroutines.CoroutineExceptionHandler\nclass Handler : CoroutineExceptionHandler { override val key = CoroutineExceptionHandler.Key }',
            'import kotlinx.coroutines.CoroutineExceptionHandler\nval key = CoroutineExceptionHandler.Key',
            'import kotlinx.coroutines.CoroutineExceptionHandler\nfun current() = coroutineContext[CoroutineExceptionHandler]',
        ):
            with self.subTest(source=source):
                errors = self.errors(source)
                self.assertTrue(errors)
                self.assertTrue(all('Return com.zoffl.android.bot.result.Result instead of using CoroutineExceptionHandler.' in error for error in errors))
        for source in (
            'val text = "CoroutineExceptionHandler"',
            '/* CoroutineExceptionHandler */ val value = 1',
            '// CoroutineExceptionHandler\nval value = 1',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.errors(source))
        test_source = 'import kotlinx.coroutines.CoroutineExceptionHandler\nval handler = CoroutineExceptionHandler { _, _ -> }'
        self.assertEqual([], self.errors(test_source, 'test'))
        self.assertEqual([], self.errors(test_source, 'androidTest'))

    def test_literals_members_result_values_and_test_fakes_are_allowed(self):
        for source in (
            'import com.zoffl.android.bot.result.Result\nfun read(): Result<Int, String> = Result.Failure("broken")',
            'import com.zoffl.android.bot.result.Result as Outcome\nfun read(): Outcome<Int, String> = Outcome.Success(1)',
            'val text = "throw IllegalArgumentException()"',
            '/* throw IllegalArgumentException() */ val value = 1',
            'val value = logger.error("message")',
            'fun close() = runtime.close(sessionId)',
            'fun close() = channel.close()',
        ):
            with self.subTest(source=source):
                self.assertEqual([], self.errors(source))
        self.assertEqual([], self.errors('fun fail() { throw IOException("fake SDK failure") }', 'test'))
        self.assertEqual([], self.errors('fun fail() { throw IOException("fake SDK failure") }', 'androidTest'))
        self.assertTrue(self.errors('fun fail() { throw IllegalArgumentException("bad input") }', 'release'))


if __name__ == '__main__':
    unittest.main()
