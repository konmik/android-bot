package com.zoffl.mybot

import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.os.Build
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@LargeTest
class HiddenServerProtocolTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val owners = mutableListOf<String>()

    @Before
    fun connectHelper(): Unit = runBlocking {
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (Build.VERSION.SDK_INT >= 37) {
            automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        helperCoverage.connect(port, automation).assertSuccess()
    }

    @After
    fun releaseOwners(): Unit = runBlocking {
        for (owner in owners) testAdbTransport().rpc(owner, "clear").assertSuccess()
    }

    @Test
    fun ownersAndDisplayPoliciesAreValidatedWithoutChangingAnExistingPolicy(): Unit = runBlocking {
        for (owner in listOf("", "o".repeat(129))) {
            assertEquals("adb_failed", testAdbTransport().rpc(owner, "bind-owner",
                buildJsonObject { put("policy", "VirtualOnly") }).assertFailure().code)
        }
        val unregistered = UUID.randomUUID().toString()
        assertEquals("adb_failed", testAdbTransport().rpc(unregistered, "bind-owner",
            buildJsonObject { put("policy", "UnknownPolicy") }).assertFailure().code)
        assertEquals("invalid_owner", testAdbTransport().rpc(unregistered, "display").assertFailure().code)
        val owner = bind("VirtualOnly")
        testAdbTransport().rpc(owner, "bind-owner", buildJsonObject { put("policy", "VirtualOnly") }).assertSuccess()
        assertEquals("policy_denied", testAdbTransport().rpc(owner, "bind-owner",
            buildJsonObject { put("policy", "PhysicalAllowed") }).assertFailure().code)
        assertEquals("policy_denied", testAdbTransport().rpc(owner, "visible-launch").assertFailure().code)
        assertEquals("policy_denied", testAdbTransport().rpc(owner, "press",
            buildJsonObject { put("action", "home") }).assertFailure().code)
        assertEquals("hidden_target_required", testAdbTransport().rpc(owner, "capture").assertFailure().code)
    }

    @Test
    fun invalidPhysicalRequestsAreRejectedBeforeAnyInputOrActivityLaunch(): Unit = runBlocking {
        val owner = bind("PhysicalAllowed")
        val physicalDisplay = app.getSystemService(DisplayManager::class.java).getDisplay(0)
        val physicalState = physicalDisplay.state
        assertEquals("invalid_arguments", testAdbTransport().rpc(owner, "unknown-operation").assertFailure().code)
        assertEquals("intent_failed", testAdbTransport().rpc(owner, "visible-launch",
            buildJsonObject { put("component", "not-a-component") }).assertFailure().code)
        val geometry = testAdbTransport().rpc(owner, "display").assertSuccess()
        for (field in listOf("screenWidth", "screenHeight", "rotation")) {
            val stale = buildJsonObject {
                for (key in listOf("screenWidth", "screenHeight", "rotation")) {
                    val value = geometry.getValue(key).jsonPrimitive.int
                    put(key, if (key == field) value + 1 else value)
                }
                put("x", 1e300)
                put("y", 0)
                put("durationMs", 1)
            }
            assertEquals(field, "stale_screenshot", testAdbTransport().rpc(owner, "tap", stale).assertFailure().code)
        }
        val width = geometry.getValue("screenWidth").jsonPrimitive.int.toDouble()
        val height = geometry.getValue("screenHeight").jsonPrimitive.int.toDouble()
        val invalidCoordinates = listOf(
            "x" to 1e300, "y" to 1e300, "x2" to 1e300, "y2" to 1e300,
            "x" to -1.0, "y" to -1.0, "x2" to -1.0, "y2" to -1.0,
            "x" to width, "y" to height, "x2" to width, "y2" to height,
        )
        for ((coordinate, value) in invalidCoordinates) {
            val arguments = buildJsonObject {
                put("x", 0)
                put("y", 0)
                put("x2", 0)
                put("y2", 0)
                put(coordinate, JsonPrimitive(value))
                put("durationMs", 1)
            }
            assertEquals(coordinate, "invalid_arguments", testAdbTransport().rpc(owner, "tap", arguments).assertFailure().code)
        }
        val empty = buildJsonObject { }
        val xOnly = buildJsonObject { put("x", 0) }
        val position = buildJsonObject { put("x", 0); put("y", 0) }
        for ((operation, arguments) in listOf(
            "press" to empty,
            "tap" to empty,
            "tap" to xOnly,
            "tap" to position,
            "long-press" to position,
            "swipe" to position,
        )) {
            assertEquals("$operation $arguments", "adb_failed", testAdbTransport().rpc(owner, operation, arguments).assertFailure().code)
            testAdbTransport().rpc(owner, "ping").assertSuccess()
        }
        testAdbTransport().rpc(owner, "display").assertSuccess()
        assertEquals(physicalState, physicalDisplay.state)
    }

    @Test
    fun virtualOnlyUnlockRequestsAreSanitizedAndLeaveThePhysicalDisplayUnchanged(): Unit = runBlocking {
        val owner = bind("VirtualOnly")
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(0)
        val before = display.state
        val secret = "must-not-appear-in-the-response"
        val failure = testAdbTransport().rpc(owner, "unlock-screen", buildJsonObject {
            put("kind", "Pin")
            put("secret", secret)
        }).assertFailure()
        assertEquals("screen_unlock_failed", failure.code)
        assertEquals("initialization", (failure.details as JsonObject).getValue("stage").jsonPrimitive.content)
        assertFalse(failure.toString().contains(secret))
        assertEquals(before, display.state)
        assertEquals("hidden_target_required", testAdbTransport().rpc(owner, "capture").assertFailure().code)
    }

    @Test
    fun malformedPhysicalUnlockRequestsAreSanitizedAndLeaveTheHelperUsable(): Unit = runBlocking {
        val owner = bind("PhysicalAllowed")
        val transport = testAdbTransport()
        val before = transport.rpc(owner, "display").assertSuccess()
        val secret = "must-not-appear-in-the-response"
        for (arguments in listOf(
            buildJsonObject { put("kind", "Pin") },
            buildJsonObject { put("secret", secret) },
        )) {
            val failure = transport.rpc(owner, "unlock-screen", arguments).assertFailure()
            assertEquals("screen_unlock_failed", failure.code)
            assertEquals("initialization", (failure.details as JsonObject).getValue("stage").jsonPrimitive.content)
            assertFalse(failure.toString().contains(secret))
            transport.rpc(owner, "ping").assertSuccess()
            assertEquals(before, transport.rpc(owner, "display").assertSuccess())
        }
    }

    @Test
    fun aMissingVisibleActivityReturnsIntentFailureAndLeavesTheHelperUsable(): Unit = runBlocking {
        val owner = bind("PhysicalAllowed")
        val transport = testAdbTransport()
        val before = transport.rpc(owner, "display").assertSuccess()
        val failure = transport.rpc(owner, "visible-launch", buildJsonObject {
            put("component", "${app.packageName}/.MissingActivity")
        }).assertFailure()
        assertEquals("intent_failed", failure.code)
        transport.rpc(owner, "ping").assertSuccess()
        assertEquals(before, transport.rpc(owner, "display").assertSuccess())
    }

    @Test
    fun anExpiredHiddenTargetCannotFallBackToThePhysicalDisplay(): Unit = runBlocking {
        val owner = bind("PhysicalAllowed")
        val transport = testAdbTransport()
        val before = transport.rpc(owner, "display").assertSuccess()
        assertEquals(0, before.getValue("displayId").jsonPrimitive.int)
        val error = transport.rpc(owner, "display", buildJsonObject { put("targetGeneration", 1) }).assertFailure()
        assertEquals("hidden_target_required", error.code)
        assertEquals(before, transport.rpc(owner, "display").assertSuccess())
    }

    @Test
    fun anOversizedUtf8RequestFailsLocallyAndLeavesTheConnectionUsable(): Unit = runBlocking {
        val owner = bind("VirtualOnly")
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val before = connection.state.value
        val arguments = buildJsonObject { put("kind", "Pin"); put("secret", "\u00e9".repeat(600_000)) }
        assertTrue(arguments.toString().length < 1_000_000)
        assertTrue(arguments.toString().toByteArray().size > 1_000_000)
        for (operation in listOf("ping", "unlock-screen")) {
            val error = transport.rpc(owner, operation, arguments).assertFailure()
            assertEquals("invalid_arguments", error.code)
            assertEquals(before, connection.state.value)
            transport.rpc(owner, "ping").assertSuccess()
        }
        assertEquals(before, connection.state.value)
    }

    @Test
    fun cleanupForARetiredGenerationKeepsTheCurrentConnectionUsable(): Unit = runBlocking {
        val owner = bind("VirtualOnly")
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val current = connection.state.value
        connection.disconnectTransport(expectedGeneration = current.generation - 1)
        assertEquals(current, connection.state.value)
        transport.rpc(owner, "ping").assertSuccess()
    }

    @Test
    fun connectingAgainReusesTheActiveHelper(): Unit = runBlocking {
        val owner = bind("PhysicalAllowed")
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val before = connection.state.value
        val display = transport.rpc(owner, "display").assertSuccess()

        Socket().use { unlisteningEndpoint ->
            unlisteningEndpoint.bind(InetSocketAddress("127.0.0.1", 0))
            connection.connect(unlisteningEndpoint.localPort).assertSuccess()
        }

        assertEquals(before, connection.state.value)
        assertEquals(display, transport.rpc(owner, "display").assertSuccess())
    }

    private suspend fun bind(policy: String): String {
        val owner = UUID.randomUUID().toString()
        testAdbTransport().rpc(owner, "bind-owner", buildJsonObject { put("policy", policy) }).assertSuccess()
        owners.add(owner)
        return owner
    }
}
