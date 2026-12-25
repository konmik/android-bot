package com.zoffl.android.bot.storage

import com.zoffl.android.bot.util.writeAtomically

import io.mockk.mockk
import io.mockk.every
import android.app.Application
import android.util.AtomicFile
import com.zoffl.android.bot.util.Result
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AtomicFileWriteTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun successCommitsAndRepeatedWritesHaveTheSameOutcome() {
        val file = existingFile()
        val atomic = mockAtomicFile(file)
        repeat(2) {
            assertEquals(Result.Success(Unit), atomic.writeAtomically({ "failed" }) { it.write("new".toByteArray()) })
            assertEquals("new", file.readText())
            assertFalse(File(file.path + ".new").exists())
        }
    }

    @Test
    fun ordinaryFailureRollsBackAndCanBeRetried() {
        val file = existingFile()
        val atomic = mockAtomicFile(file)
        assertEquals(Result.Failure("save: full"), atomic.writeAtomically({ "save: ${it.message}" }) {
            it.write("partial".toByteArray())
            throw IOException("full")
        })
        assertRolledBack(file)
        assertEquals(Result.Success(Unit), atomic.writeAtomically({ "failed" }) { it.write("new".toByteArray()) })
        assertEquals("new", file.readText())
    }

    @Test
    fun cancellationRollsBackAndKeepsItsIdentity() {
        assertWriterThrows(CancellationException("cancelled"))
    }

    @Test
    fun fatalFailureRollsBackAndKeepsItsIdentity() {
        assertWriterThrows(AssertionError("fatal"))
        assertWriterThrows(Throwable("fatal"))
    }

    @Test
    fun finishFailureRollsBack() {
        val file = existingFile()
        val atomic = mockAtomicFile(file, finishFailure = IOException("finish"))
        assertEquals(Result.Failure("finish"), atomic.writeAtomically({ it.message!! }) { it.write("new".toByteArray()) })
        assertRolledBack(file)
    }

    @Test
    fun startFailureRollsBackAnOpenedTransaction() {
        val file = existingFile()
        val atomic = mockAtomicFile(file, startFailure = IOException("start"))
        assertEquals(Result.Failure("start"), atomic.writeAtomically({ it.message!! }) { it.write("new".toByteArray()) })
        assertRolledBack(file)
    }

    @Test
    fun ordinaryRollbackFailureKeepsThePrimaryFailure() {
        val file = existingFile()
        val atomic = mockAtomicFile(file, rollbackFailure = IOException("rollback"))
        assertEquals(Result.Failure("primary"), atomic.writeAtomically({ it.message!! }) { throw IOException("primary") })
        assertRolledBack(file)
    }

    @Test
    fun rollbackFailuresKeepAnEscapingPrimaryFailure() {
        for (primary in listOf(CancellationException("cancel"), AssertionError("fatal"), Throwable("fatal"))) {
            for (secondary in listOf(IOException("rollback"), CancellationException("rollback"), AssertionError("rollback"), Throwable("rollback"))) {
                assertWriterThrows(primary, secondary)
            }
        }
    }

    @Test
    fun rollbackCancellationAndFatalFailurePropagateAfterAnOrdinaryFailure() {
        for (secondary in listOf(CancellationException("rollback"), AssertionError("rollback"), Throwable("rollback"))) {
            val file = existingFile()
            val atomic = mockAtomicFile(file, rollbackFailure = secondary)
            val thrown = assertThrows(Throwable::class.java) {
                assertEquals(Result.Failure("primary"), atomic.writeAtomically({ it.message!! }) { throw IOException("primary") })
            }
            assertSame(secondary, thrown)
            assertRolledBack(file)
        }
    }

    private fun assertWriterThrows(primary: Throwable, secondary: Throwable? = null) {
        val file = existingFile()
        val atomic = mockAtomicFile(file, rollbackFailure = secondary)
        val thrown = assertThrows(Throwable::class.java) {
            assertEquals(Result.Success(Unit), atomic.writeAtomically({ "failed" }) {
                it.write("partial".toByteArray())
                throw primary
            })
        }
        assertSame(primary, thrown)
        assertRolledBack(file)
    }

    private fun existingFile(): File = temporary.newFile().apply { writeText("old") }

    private fun assertRolledBack(file: File) {
        assertEquals("old", file.readText())
        assertFalse(File(file.path + ".new").exists())
    }

    private fun mockAtomicFile(
        file: File,
        startFailure: IOException? = null,
        finishFailure: IOException? = null,
        rollbackFailure: Throwable? = null,
    ): AtomicFile {
        var opened: FileOutputStream? = null
        val pending = File(file.path + ".new")
        return mockk<AtomicFile> {
            every { startWrite() } answers {
                val stream = FileOutputStream(pending)
                opened = stream
                startFailure?.let { throw it }
                stream
            }
            every { finishWrite(any()) } answers {
                finishFailure?.let { throw it }
                firstArg<FileOutputStream?>()?.close()
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Unit
            }
            every { failWrite(any()) } answers {
                (firstArg<FileOutputStream?>() ?: opened)?.close()
                Files.deleteIfExists(pending.toPath())
                rollbackFailure?.let { throw it }
            }
        }
    }
}
