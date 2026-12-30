package com.zoffl.android.bot.device

import androidx.test.filters.LargeTest
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

@LargeTest
class HiddenShellTest {
    private val shell = HiddenShell(mockDispatchers(Dispatchers.IO))

    @Test
    fun commandOutputPreservesUtf8AndNativeFailureMessages() = runBlocking {
        assertEquals("caf\u00e9\n", shell.run("/system/bin/sh", "-c", "printf 'caf\u00e9'").assertSuccess())
        val failure = shell.run("/system/bin/sh", "-c", "printf 'permission denied' >&2; exit 3").assertFailure()
        assertEquals("adb_failed", failure.code)
        assertEquals("permission denied\n", failure.message)
    }

    @Test
    fun unavailableExecutablesAndEmptyCommandsReturnFailures() = runBlocking {
        for (arguments in listOf(emptyArray(), arrayOf("/com.zoffl.android.bot-no-such-executable"))) {
            val failure = shell.run(*arguments).assertFailure()
            assertEquals("adb_failed", failure.code)
            assertTrue(failure.message.isNotBlank())
        }
    }

    @Test
    fun anUnfinishedNativeCommandTimesOut() = runBlocking {
        val failure = shell.run("/system/bin/sleep", "30").assertFailure()
        assertEquals("adb_failed", failure.code)
        assertEquals("ADB command timed out.", failure.message)
    }

    @Test
    fun outputLargerThanThePipeIsDrainedAndRetainedWithinTheLimit() = runBlocking {
        val output = shell.run("/system/bin/sh", "-c", "yes abcdefghij | head -c 100000").assertSuccess()
        assertTrue(output.startsWith("abcdefghij\n"))
        assertTrue(output.length in 65536..65546)
    }
}
