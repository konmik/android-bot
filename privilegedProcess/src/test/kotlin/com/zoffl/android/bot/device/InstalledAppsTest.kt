package com.zoffl.android.bot.device

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class InstalledAppsTest {
    @Test
    fun inventoryPreservesDuplicateNamesAllLaunchersAndAppsWithoutLaunchers() = runTest {
        val fixture = Fixture()
        val installed = InstalledApps(fixture.context, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val apps = installed.query("").assertSuccess()

        assertEquals(4, apps.size)
        assertEquals(
            listOf("com.headless", "com.waterfox.clone", "net.waterfox.android.release", "com.zulu"),
            apps.map { it.packageName },
        )
        assertEquals(0, apps[0].launchers.size)
        assertEquals("Waterfox", apps[1].name)
        assertEquals("Waterfox", apps[2].name)
        val launchers = apps[2].launchers
        assertEquals(2, launchers.size)
        assertEquals(
            listOf("net.waterfox.android.release/.App", "net.waterfox.android.release/.Private"),
            launchers.map { it.component },
        )
    }

    @Test
    fun searchMatchesNamesPackagesAndLauncherLabelsWithoutChoosingAMatch() = runTest {
        val fixture = Fixture()
        val installed = InstalledApps(fixture.context, mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertEquals(2, installed.query("wAtErFoX").assertSuccess().size)
        val packageMatch = installed.query("ANDROID.RELEASE").assertSuccess()
        assertEquals(1, packageMatch.size)
        assertEquals("net.waterfox.android.release", packageMatch[0].packageName)
        assertEquals(1, installed.query("private browsing").assertSuccess().size)
        assertEquals(0, installed.query("missing app").assertSuccess().size)
        assertEquals(4, installed.query("   ").assertSuccess().size)
    }

    @Test
    fun packageManagerFailuresAreReturnedInsteadOfAnEmptyInventory() = runTest {
        val fixture = Fixture()
        val installed = InstalledApps(fixture.context, mockDispatchers(StandardTestDispatcher(testScheduler)))
        every { fixture.packages.getInstalledApplications(any<Int>()) } throws IllegalStateException("Inventory unavailable")
        assertTrue(installed.query("").assertFailure().message.contains("Inventory unavailable"))
    }

    private class Fixture {
        val packages = mockk<PackageManager>()
        val context = mockk<Context> { every { packageManager } returns packages }
        private val apps = listOf(
            application("com.zulu", "Zulu"),
            application("net.waterfox.android.release", "Waterfox"),
            application("com.headless", "Headless"),
            application("com.waterfox.clone", "Waterfox"),
        )

        init {
            every { packages.getInstalledApplications(any<Int>()) } returns apps
            every { packages.getApplicationLabel(any()) } answers { firstArg<ApplicationInfo>().nonLocalizedLabel }
            every { packages.queryIntentActivities(any<Intent>(), any<Int>()) } returns listOf(
                launcher(apps[1], ".Private", "Private browsing"),
                launcher(apps[1], ".App", "Waterfox"),
                launcher(apps[1], ".App", "Waterfox"),
                launcher(apps[3], ".Main", "Waterfox"),
            )
        }

        private fun application(id: String, label: String) = ApplicationInfo().apply {
            packageName = id
            nonLocalizedLabel = label
            enabled = true
        }

        private fun launcher(app: ApplicationInfo, activity: String, label: String) = ResolveInfo().apply {
            nonLocalizedLabel = label
            activityInfo = ActivityInfo().apply {
                applicationInfo = app
                packageName = app.packageName
                name = app.packageName + activity
                enabled = true
                exported = true
            }
        }
    }
}
