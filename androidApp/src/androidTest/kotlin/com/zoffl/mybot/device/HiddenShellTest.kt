package com.zoffl.mybot.device

import androidx.test.filters.LargeTest
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.HiddenShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

@LargeTest
class HiddenShellTest {
    private val shell = HiddenShell(Dispatchers.IO)

    @Test
    fun commandOutputPreservesUtf8AndNativeFailureMessages() = runBlocking {
        assertEquals("caf\u00e9\n", shell.command("/system/bin/sh", "-c", "printf 'caf\u00e9'").assertSuccess())
        val failure = shell.command("/system/bin/sh", "-c", "printf 'permission denied' >&2; exit 3").assertFailure()
        assertEquals("adb_failed", failure.code)
        assertEquals("permission denied\n", failure.message)
    }

    @Test
    fun unavailableExecutablesAndEmptyCommandsReturnFailures() = runBlocking {
        for (arguments in listOf(emptyArray(), arrayOf("/mybot-no-such-executable"))) {
            val failure = shell.command(*arguments).assertFailure()
            assertEquals("adb_failed", failure.code)
            assertTrue(failure.message.isNotBlank())
        }
    }

    @Test
    fun anUnfinishedNativeCommandTimesOut() = runBlocking {
        val failure = shell.command("/system/bin/sleep", "30").assertFailure()
        assertEquals("adb_failed", failure.code)
        assertEquals("ADB command timed out.", failure.message)
    }

    @Test
    fun outputLargerThanThePipeIsDrainedAndRetainedWithinTheLimit() = runBlocking {
        val output = shell.command("/system/bin/sh", "-c", "yes abcdefghij | head -c 100000").assertSuccess()
        assertTrue(output.startsWith("abcdefghij\n"))
        assertTrue(output.length in 65536..65546)
    }
}
