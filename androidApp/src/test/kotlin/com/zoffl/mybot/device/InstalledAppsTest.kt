package com.zoffl.mybot.device

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import com.zoffl.mybot.gateway.device.InstalledApps
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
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
    fun inventoryPreservesDuplicateNamesAllLaunchersAndAppsWithoutLaunchers() {
        val fixture = Fixture()
        val apps = InstalledApps.query(fixture.context, "").assertSuccess().getJSONArray("apps")

        assertEquals(4, apps.length())
        assertEquals(listOf("com.headless", "com.waterfox.clone", "net.waterfox.android.release", "com.zulu"),
            (0 until apps.length()).map { apps.getJSONObject(it).getString("package") })
        assertEquals(0, apps.getJSONObject(0).getJSONArray("launchers").length())
        assertEquals("Waterfox", apps.getJSONObject(1).getString("name"))
        assertEquals("Waterfox", apps.getJSONObject(2).getString("name"))
        val launchers = apps.getJSONObject(2).getJSONArray("launchers")
        assertEquals(2, launchers.length())
        assertEquals(listOf("net.waterfox.android.release/.App", "net.waterfox.android.release/.Private"),
            (0 until launchers.length()).map { launchers.getJSONObject(it).getString("component") })
    }

    @Test
    fun searchMatchesNamesPackagesAndLauncherLabelsWithoutChoosingAMatch() {
        val fixture = Fixture()
        assertEquals(2, InstalledApps.query(fixture.context, "wAtErFoX").assertSuccess().getJSONArray("apps").length())
        val packageMatch = InstalledApps.query(fixture.context, "ANDROID.RELEASE").assertSuccess().getJSONArray("apps")
        assertEquals(1, packageMatch.length())
        assertEquals("net.waterfox.android.release", packageMatch.getJSONObject(0).getString("package"))
        assertEquals(1, InstalledApps.query(fixture.context, "private browsing").assertSuccess().getJSONArray("apps").length())
        assertEquals(0, InstalledApps.query(fixture.context, "missing app").assertSuccess().getJSONArray("apps").length())
        assertEquals(4, InstalledApps.query(fixture.context, "   ").assertSuccess().getJSONArray("apps").length())
    }

    @Test
    fun packageManagerFailuresAreReturnedInsteadOfAnEmptyInventory() {
        val fixture = Fixture()
        every { fixture.packages.getInstalledApplications(any<Int>()) } throws IllegalStateException("Inventory unavailable")
        assertTrue(InstalledApps.query(fixture.context, "").assertFailure().message.contains("Inventory unavailable"))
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
