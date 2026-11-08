package com.zoffl.mybot.device

import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.IOException
import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.readBoundedLine

class BoundedLineTest {
    private val overflow = DeviceError("invalid_arguments", "Hidden request is too large.")

    @Test
    fun emptyEndOfInputIsDistinctFromAnEmptyLine() {
        StringReader("\n").use { reader ->
            assertEquals("", readBoundedLine(reader, 3, overflow).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
        }
        StringReader("").use { reader ->
            assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
        }
    }

    @Test
    fun unterminatedFinalLinesAreReturnedBeforeEndOfInput() {
        StringReader("one\ntwo").use { reader ->
            assertEquals("one", readBoundedLine(reader, 3, overflow).assertSuccess())
            assertEquals("two", readBoundedLine(reader, 3, overflow).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
        }
    }

    @Test
    fun carriageReturnsAreRemovedWithoutEndingTheLine() {
        StringReader("\ra\rb\r\nc\rd\r").use { reader ->
            assertEquals("ab", readBoundedLine(reader, 3, overflow).assertSuccess())
            assertEquals("cd", readBoundedLine(reader, 3, overflow).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
        }
        StringReader("\r\r").use { reader ->
            assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
        }
    }

    @Test
    fun exactLimitAllowsNewlineOrEndOfInput() {
        for (source in listOf("abc\n", "abc")) {
            StringReader(source).use { reader ->
                assertEquals("abc", readBoundedLine(reader, 3, overflow).assertSuccess())
                assertNull(readBoundedLine(reader, 3, overflow).assertSuccess())
            }
        }
    }

    @Test
    fun overflowReturnsTheCallersErrorAndConsumesTheExcessCharacter() {
        StringReader("abcd\nnext").use { reader ->
            assertSame(overflow, readBoundedLine(reader, 3, overflow).assertFailure())
            assertEquals("", readBoundedLine(reader, 4, overflow).assertSuccess())
            assertEquals("next", readBoundedLine(reader, 4, overflow).assertSuccess())
        }
    }

    @Test
    fun aCarriageReturnAfterTheLimitStillOverflows() {
        StringReader("abc\r\n").use { reader ->
            assertSame(overflow, readBoundedLine(reader, 3, overflow).assertFailure())
            assertEquals("", readBoundedLine(reader, 3, overflow).assertSuccess())
        }
    }

    @Test
    fun nativeReaderFailuresPropagateToTheCaller() {
        val reader = StringReader("available before closing")
        reader.close()
        assertThrows(IOException::class.java) { readBoundedLine(reader, 3, overflow).assertSuccess() }
    }
}
