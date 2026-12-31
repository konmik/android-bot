package com.zoffl.android.bot

import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@LargeTest
class HiddenLaunchDeduplicationTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    private val harness = HiddenLaunchHarness(helperCoverage)
    private val testPackage get() = harness.instrumentation.context.packageName
    private val adbPort get() = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()

    private fun fixtureComponent(name: String): String = "$testPackage/com.zoffl.android.bot.$name"

    private fun recentTaskIdsForAffinity(affinity: String): List<Int> {
        val dump = harness.shell("dumpsys activity recents")
        return Regex("""\* Recent #\d+: Task\{[0-9a-f]+ #(\d+) [^\n]*A=\d+:${Regex.escape(affinity)}\}""")
            .findAll(dump)
            .map { it.groupValues[1].toInt() }
            .toList()
    }

    private fun displayZeroTaskIdsForAffinity(affinity: String): List<Int> {
        val displayZero = harness.shell("dumpsys activity activities")
            .substringAfter("Display #0")
            .substringBefore("Display #")
            .substringBefore("ActivityTaskSupervisor state:")
        return Regex("""\* Task\{[0-9a-f]+ #(\d+) [^\n]*A=\d+:${Regex.escape(affinity)}\b""")
            .findAll(displayZero)
            .map { it.groupValues[1].toInt() }
            .distinct()
            .toList()
    }

    private fun cleanupAllFixtures() {
        harness.cleanupFixtures()
        val cleaned = harness.shell("am start -W -f 0x18000000 -n ${fixtureComponent("AdbControlActivity")} --ez cleanup true")
        assertFalse(cleaned, cleaned.contains("Error:"))
        harness.await {
            !Regex("(?:cmp=|mActivityComponent=)${Regex.escape(testPackage)}/com\\.zoffl\\.android\\.bot\\.AdbControlActivity\\b")
                .containsMatchIn(harness.shell("dumpsys activity activities"))
        }
    }

    @Test
    fun repeatedHiddenLaunchesReuseTaskAndKeepSingleRecentEntry() = runBlocking {
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val args = JSONObject().put("hidden", true).put("component", fixtureComponent("HiddenLaunchActivity"))
        try {
            cleanupAllFixtures()
            harness.connect(adbPort).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }

            val first = harness.success(owner, "intent", args)
            val displayId = first.getInt("displayId")
            val firstTaskId = first.getInt("taskId")
            testDeviceControl().finish(owner)

            val second = harness.success(owner, "intent", args)
            assertEquals(displayId, second.getInt("displayId"))
            assertEquals(firstTaskId, second.getInt("taskId"))
            testDeviceControl().finish(owner)

            val third = harness.success(owner, "intent", args)
            assertEquals(displayId, third.getInt("displayId"))
            assertEquals(firstTaskId, third.getInt("taskId"))
            assertEquals(listOf(firstTaskId), recentTaskIdsForAffinity(testPackage))

            testDeviceControl().finish(owner)
            helperCoverage.disconnect().assertSuccess()
            harness.await { testDeviceControl().state.value !is Readiness.Ready }
            assertEquals(emptyList<Int>(), recentTaskIdsForAffinity(testPackage))

            harness.connect(adbPort).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            val afterReconnect = harness.success(owner, "intent", args)
            assertTrue(afterReconnect.getInt("displayId") > 0)
            assertEquals(listOf(afterReconnect.getInt("taskId")), recentTaskIdsForAffinity(testPackage))
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            cleanupAllFixtures()
        }
    }

    @Test
    fun hiddenLaunchPreservesMainScreenTaskWithoutDuplicatingAcrossTurns() = runBlocking {
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val visibleArgs = JSONObject().put("hidden", false).put("component", fixtureComponent("HiddenLaunchActivity"))
        val hiddenArgs = JSONObject().put("hidden", true).put("component", fixtureComponent("HiddenLaunchActivity"))
        val otherHiddenArgs = JSONObject().put("hidden", true).put("component", fixtureComponent("AdbControlActivity"))
        val extraHiddenArgs = JSONObject().put("hidden", true)
            .put("component", fixtureComponent("HiddenLaunchActivity"))
            .put("extras", JSONObject().put("payload", "deep"))
        try {
            cleanupAllFixtures()
            harness.connect(adbPort).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }

            harness.success(owner, "intent", visibleArgs)
            harness.await { displayZeroTaskIdsForAffinity(testPackage).size == 1 }
            val mainTaskId = displayZeroTaskIdsForAffinity(testPackage).single()
            testDeviceControl().finish(owner)

            val firstHidden = harness.success(owner, "intent", hiddenArgs)
            val displayId = firstHidden.getInt("displayId")
            val hiddenTaskId = firstHidden.getInt("taskId")
            assertNotEquals(mainTaskId, hiddenTaskId)
            assertEquals(listOf(mainTaskId), displayZeroTaskIdsForAffinity(testPackage))
            testDeviceControl().finish(owner)

            val secondHidden = harness.success(owner, "intent", hiddenArgs)
            assertEquals(displayId, secondHidden.getInt("displayId"))
            assertEquals(hiddenTaskId, secondHidden.getInt("taskId"))
            assertEquals(listOf(mainTaskId), displayZeroTaskIdsForAffinity(testPackage))
            assertEquals(setOf(mainTaskId, hiddenTaskId), recentTaskIdsForAffinity(testPackage).toSet())
            assertEquals(2, recentTaskIdsForAffinity(testPackage).size)

            harness.success(owner, "intent", otherHiddenArgs)
            val returnedHidden = harness.success(owner, "intent", hiddenArgs)
            assertEquals(hiddenTaskId, returnedHidden.getInt("taskId"))
            assertEquals(listOf(mainTaskId), displayZeroTaskIdsForAffinity(testPackage))

            val payloadHidden = harness.success(owner, "intent", extraHiddenArgs)
            assertEquals(hiddenTaskId, payloadHidden.getInt("taskId"))
            assertEquals(listOf(mainTaskId), displayZeroTaskIdsForAffinity(testPackage))
            assertEquals(2, recentTaskIdsForAffinity(testPackage).size)

            testDeviceControl().finish(owner)
            helperCoverage.disconnect().assertSuccess()
            harness.await { testDeviceControl().state.value !is Readiness.Ready }
            assertEquals(listOf(mainTaskId), displayZeroTaskIdsForAffinity(testPackage))
            assertEquals(listOf(mainTaskId), recentTaskIdsForAffinity(testPackage))
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            cleanupAllFixtures()
        }
    }

    @Test
    fun switchingAppsInSameTurnProtectsSecondAppOnMainScreen() = runBlocking {
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val firstHiddenArgs = JSONObject().put("hidden", true).put("component", fixtureComponent("HiddenLaunchActivity"))
        val secondVisibleArgs = JSONObject().put("hidden", false).put("component", fixtureComponent("AdbControlActivity"))
        val secondHiddenArgs = JSONObject().put("hidden", true).put("component", fixtureComponent("AdbControlActivity"))
        val secondAffinity = "$testPackage.adbcontrol"
        try {
            cleanupAllFixtures()
            harness.connect(adbPort).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }

            harness.success(owner, "intent", secondVisibleArgs)
            harness.await { displayZeroTaskIdsForAffinity(secondAffinity).size == 1 }
            val mainSecondTaskId = displayZeroTaskIdsForAffinity(secondAffinity).single()
            testDeviceControl().finish(owner)

            harness.success(owner, "intent", firstHiddenArgs)
            val hiddenSecond = harness.success(owner, "intent", secondHiddenArgs)
            val hiddenSecondTaskId = hiddenSecond.getInt("taskId")
            assertNotEquals(mainSecondTaskId, hiddenSecondTaskId)
            assertEquals(listOf(mainSecondTaskId), displayZeroTaskIdsForAffinity(secondAffinity))

            val relaunchedSecond = harness.success(owner, "intent", secondHiddenArgs)
            assertEquals(hiddenSecondTaskId, relaunchedSecond.getInt("taskId"))
            assertEquals(listOf(mainSecondTaskId), displayZeroTaskIdsForAffinity(secondAffinity))
            assertEquals(2, recentTaskIdsForAffinity(secondAffinity).size)
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            cleanupAllFixtures()
        }
    }
}
