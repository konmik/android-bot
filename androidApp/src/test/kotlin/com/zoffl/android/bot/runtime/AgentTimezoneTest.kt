package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.Intent
import android.content.BroadcastReceiver
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.SystemEventReceiver
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import java.util.SimpleTimeZone
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AgentTimezoneTest {
    @get:Rule val temporary = TemporaryFolder()
    private val originalTimezone = TimeZone.getDefault()
    private val app = spyk(RuntimeEnvironment.getApplication())
    private lateinit var installer: AgentInstaller

    @Before
    fun selectTimezone() {
        every { app.filesDir } returns temporary.root
        installer = AgentInstaller(app, AgentStorage(app, mockDispatchers(Dispatchers.Unconfined)), mockDispatchers(Dispatchers.Unconfined))
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Amsterdam"))
    }

    @After
    fun restoreTimezone() { TimeZone.setDefault(originalTimezone) }

    @Test
    fun timezoneChangesUpdateEveryReadyEnvironmentWithoutInstallingAnother() = runTest {
        val first = environment("first")
        val second = environment("second")
        val incomplete = environment("unfinished.installing", ready = false)

        installer.refreshTimezones().assertSuccess()
        for (root in listOf(first, second)) {
            assertEquals("Amsterdam data", File(root, "etc/localtime").readText())
            assertEquals("Europe/Amsterdam\n", File(root, "etc/timezone").readText())
        }
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kathmandu"))
        installer.refreshTimezones().assertSuccess()

        for (root in listOf(first, second)) {
            assertEquals("Kathmandu data", File(root, "etc/localtime").readText())
            assertEquals("Asia/Kathmandu\n", File(root, "etc/timezone").readText())
            assertEquals("UTC data", File(root, "usr/share/zoneinfo/Etc/UTC").readText())
            assertFalse(File(root, "etc").listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        }
        assertEquals("original", File(incomplete, "etc/localtime").readText())
        assertEquals(3, first.parentFile!!.listFiles()!!.size)
    }

    @Test
    fun missingTimezoneDataLeavesExistingConfigurationIntact() = runTest {
        val root = environment("first")
        File(root, "usr/share/zoneinfo/Europe/Amsterdam").delete()

        installer.refreshTimezones().assertFailure()

        assertEquals("original", File(root, "etc/localtime").readText())
        assertEquals("Etc/UTC\n", File(root, "etc/timezone").readText())
    }

    @Test
    fun aTimezonePathCannotEscapeTheBundledTimezoneDirectory() = runTest {
        val root = environment("first")
        File(root, "usr/share/outside").writeText("outside data")
        TimeZone.setDefault(SimpleTimeZone(0, "../outside"))

        installer.refreshTimezones().assertFailure()

        assertEquals("original", File(root, "etc/localtime").readText())
    }

    @Test
    fun timezoneBroadcastUsesCurrentPhoneTimezoneAndRestoresSchedules() = runTest {
        val root = environment("first")
        val schedules = mockk<ScheduleTasks> { coEvery { restore() } returns Result.Success(Unit) }
        val setup = mockk<AndroidAdbSetup> { coEvery { start() } returns false }
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(StandardTestDispatcher(testScheduler)), mockCrashReporter())
        val pending = mockk<BroadcastReceiver.PendingResult> { every { finish() } returns Unit }
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)

        receiver.onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra("time-zone", "Etc/UTC"))
        assertEquals("Etc/UTC\n", File(root, "etc/timezone").readText())
        advanceUntilIdle()

        assertEquals("Europe/Amsterdam\n", File(root, "etc/timezone").readText())
        verify(exactly = 1) { pending.finish() }
        coVerify(exactly = 1) { schedules.restore() }
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kathmandu"))
        receiver.onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        advanceUntilIdle()
        assertEquals("Europe/Amsterdam\n", File(root, "etc/timezone").readText())
        coVerify(exactly = 2) { schedules.restore() }
    }

    @Test
    fun aTimezoneUpdateFailureStillRestoresSchedulesAndFinishesTheBroadcast() = runTest {
        val root = environment("first")
        File(root, "usr/share/zoneinfo/Europe/Amsterdam").delete()
        val schedules = mockk<ScheduleTasks> { coEvery { restore() } returns Result.Success(Unit) }
        val setup = mockk<AndroidAdbSetup> { coEvery { start() } returns false }
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(StandardTestDispatcher(testScheduler)), mockCrashReporter())
        val pending = mockk<BroadcastReceiver.PendingResult> { every { finish() } returns Unit }
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)

        receiver.onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        advanceUntilIdle()

        assertEquals("Etc/UTC\n", File(root, "etc/timezone").readText())
        coVerify(exactly = 1) { schedules.restore() }
        verify(exactly = 1) { pending.finish() }
    }

    private fun environment(name: String, ready: Boolean = true): File {
        val root = File(temporary.root, "linux/environments/$name").apply { mkdirs() }
        if (ready) File(root, ".ready").writeText("installed")
        File(root, "etc").mkdirs()
        File(root, "etc/localtime").writeText("original")
        File(root, "etc/timezone").writeText("Etc/UTC\n")
        for ((zone, contents) in mapOf("Etc/UTC" to "UTC data", "Europe/Amsterdam" to "Amsterdam data", "Asia/Kathmandu" to "Kathmandu data")) {
            File(root, "usr/share/zoneinfo/$zone").apply { parentFile!!.mkdirs(); writeText(contents) }
        }
        return root
    }
}
