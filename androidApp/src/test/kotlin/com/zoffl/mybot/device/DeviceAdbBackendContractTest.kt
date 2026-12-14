package com.zoffl.mybot.device

import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.gateway.settings.ScreenStatus

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.annotation.GraphicsMode
import android.content.ContextWrapper
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.gateway.device.HiddenApps
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputLease
import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.AdbTargetState
import com.zoffl.mybot.gateway.device.AdbTargetStatus
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.AdbTransportSnapshot
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceCommand
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceAdbBackendContractTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun incompleteCaptureGeometryReturnsFailureWithoutSavingAFrame() = runTest {
        for (field in listOf("displayId", "rotation", "screenWidth", "screenHeight", "width", "height")) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.replies.add(Result.Success(JsonObject(capture() - field)))
            assertEquals(field, "adb_failed", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
            assertTrue(fixture.root.walkTopDown().none { it.extension == "png" })
        }
    }

    @Test
    fun compoundCaptureGeometryReturnsAResultFailure() = runTest {
        for (field in listOf("displayId", "rotation", "screenWidth", "screenHeight", "width", "height")) {
            for (value in listOf(buildJsonObject {}, JsonArray(emptyList()))) {
                val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
                fixture.open()
                fixture.connection.replies.add(Result.Success(JsonObject(capture() + (field to value))))
                assertEquals(field, "adb_failed", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
            }
        }
    }

    @Test
    fun captureFailuresAndBlockedStorageDoNotCreateUsableFrames() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        val failure = DeviceError("screenshot_failed", "Native capture failed")
        fixture.connection.replies.add(Result.Failure(failure))
        assertEquals(failure, fixture.execute("screenshot", buildJsonObject {}).assertFailure())
        File(fixture.root, "device-control").writeText("Blocked directory")
        fixture.connection.replies.add(Result.Success(capture()))
        assertEquals("screenshot_failed", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
        assertEquals("screenshot_required", fixture.frames.point(fixture.owner, null, 1, 0, 100, 100, 0f, 0f).assertFailure().code)
    }

    @Test
    fun savedScreenshotsScaleCoordinatesAndRejectChangedGeometry() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.replies.add(Result.Success(capture()))
        val screenshot = fixture.execute("screenshot", buildJsonObject {}).assertSuccess().jsonObject
        val path = screenshot.getValue("path").jsonPrimitive.content
        assertTrue(!path.contains(screenshot.getValue("screenshotId").jsonPrimitive.content))
        assertTrue(File(fixture.root, path.removePrefix("/")).isFile)
        val arguments = buildJsonObject {
            put("x", 0.5); put("y", 0.5); put("screenshotId", screenshot.getValue("screenshotId"))
        }
        fixture.connection.replies.add(Result.Success(geometry()))
        fixture.connection.replies.add(Result.Success(buildJsonObject { put("performed", true) }))
        fixture.execute("tap", arguments).assertSuccess()
        val sent = fixture.connection.arguments.last()
        assertEquals("50.0", sent.getValue("x").jsonPrimitive.content)
        assertEquals("50.0", sent.getValue("y").jsonPrimitive.content)
        fixture.connection.replies.add(Result.Success(JsonObject(geometry() + ("rotation" to JsonPrimitive(1)))))
        assertEquals("stale_screenshot", fixture.execute("tap", arguments).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "capture", "display", "tap", "display"), fixture.connection.operations)
    }

    @Test
    fun physicalActionsRequireCredentialSetupBeforeNativeDispatch() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        assertEquals("screen_unlock_required", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
        assertTrue(fixture.connection.operations.isEmpty())
    }

    @Test
    fun hiddenLaunchDoesNotRequireTheMainScreenCredentialInAnOpenChat() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.execute("intent", buildJsonObject { put("action", "android.intent.action.VIEW"); put("hidden", true) }).assertSuccess()
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun hiddenScreenshotsAndInputDoNotRequireTheMainScreenCredentialInAnOpenChat() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        fixture.connection.replies.add(Result.Success(capture()))
        val screenshot = fixture.execute("screenshot", buildJsonObject {}).assertSuccess().jsonObject
        fixture.connection.replies.add(Result.Success(geometry()))
        fixture.connection.replies.add(Result.Success(buildJsonObject { put("performed", true) }))
        fixture.execute("tap", buildJsonObject {
            put("x", 0.5); put("y", 0.5); put("screenshotId", screenshot.getValue("screenshotId"))
        }).assertSuccess()
        for ((command, arguments) in listOf(
            "type" to buildJsonObject { put("value", "hidden note") },
            "editor-action" to buildJsonObject {},
            "press" to buildJsonObject { put("action", "back") },
        )) {
            fixture.connection.replies.add(Result.Success(buildJsonObject { put("performed", true) }))
            fixture.execute(command, arguments).assertSuccess()
        }
        assertEquals(listOf("bind-owner", "launch", "capture", "display", "tap", "type", "editor-action", "press"), fixture.connection.operations)
    }

    @Test
    fun inputAcquisitionUsesTheOwnedLeaseDeadlineAndRevokesTheSameToken() = runTest {
        val lease = AdbInputLease("owned-input", 7623)
        val leases = mockk<AdbInputLeases> {
            every { begin(any()) } returns lease
            every { revoke(any(), any()) } returns Unit
        }
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), leases = leases)
        fixture.open()
        fixture.connection.replies.add(Result.Success(buildJsonObject { put("performed", true) }))
        fixture.execute("type", buildJsonObject { put("value", "Text") }).assertSuccess()
        val request = fixture.connection.arguments.last()
        assertEquals(fixture.owner, request.getValue("inputOwner").jsonPrimitive.content)
        assertEquals(lease.token, request.getValue("inputLease").jsonPrimitive.content)
        assertEquals(lease.expiresAt.toString(), request.getValue("inputDeadline").jsonPrimitive.content)
        verify(exactly = 1) { leases.revoke(fixture.owner, lease.token) }
    }

    @Test
    fun hiddenIdleWaitsReachTheirTargetWithoutRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        val failure = DeviceError("screenshot_failed", "Hidden capture failed")
        fixture.connection.replies.add(Result.Failure(failure))
        assertEquals(failure, fixture.execute("wait", buildJsonObject { put("idle", true) }).assertFailure())
        assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
    }

    @Test
    fun aVisibleLaunchStillRequiresTheMainScreenCredentialAfterHiddenControl() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        assertEquals("screen_unlock_required", fixture.execute("intent",
            buildJsonObject { put("action", "android.intent.action.VIEW"); put("hidden", false) }).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun aTakenOverHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        val failure = DeviceError("user_takeover", "The user opened this app.")
        fixture.connection.replies.add(Result.Failure(failure))
        fixture.apps.command(fixture.owner, fixture.policy, "capture").assertFailure()
        fixture.connection.takeOver(fixture.owner)
        assertEquals("user_takeover", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
    }

    @Test
    fun aDisconnectedHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        fixture.connection.disconnect()
        assertEquals("adb_disconnected", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun aFailedHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        val failure = DeviceError("hidden_launch_failed", "Hidden launch failed")
        coEvery { fixture.connection.mock.rpc(fixture.owner, "launch", any()) } returns Result.Failure(failure)
        fixture.apps.launch(fixture.owner, fixture.policy, buildJsonObject {}).assertFailure()
        assertEquals(failure, fixture.execute("screenshot", buildJsonObject {}).assertFailure())
        assertEquals(listOf("bind-owner"), fixture.connection.operations)
    }
    @Test
    fun aVirtualOnlyOwnerWithoutAHiddenTargetCannotCaptureTheMainDisplay() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        assertEquals("hidden_target_required", fixture.execute("screenshot", buildJsonObject {}).assertFailure().code)
        assertTrue(fixture.connection.operations.isEmpty())
    }
    @Test
    fun anIdleWaitRestartsAfterAVisibleChangeAndFinishesAfterTheQuietPeriod() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        for (color in listOf(Color.RED, Color.BLUE, Color.BLUE, Color.BLUE)) fixture.connection.replies.add(Result.Success(sampleCapture(color)))
        fixture.connection.replies.add(Result.Success(geometry()))
        val waiting = async { fixture.execute("wait", buildJsonObject { put("idle", true); put("quietMs", 150) }) }
        runCurrent()
        repeat(2) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
            assertTrue(!waiting.isCompleted)
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
        assertEquals(JsonPrimitive(true), waiting.await().assertSuccess().jsonObject["idle"])
        assertEquals(listOf("bind-owner", "launch", "capture", "capture", "capture", "capture", "display"), fixture.connection.operations)
    }

    @Test
    fun anIdleWaitReturnsACaptureFailureWithoutReportingIdle() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.replies.add(Result.Success(sampleCapture(Color.RED)))
        val failure = DeviceError("screenshot_failed", "Capture stopped")
        fixture.connection.replies.add(Result.Failure(failure))
        val waiting = async { fixture.execute("wait", buildJsonObject { put("idle", true) }) }
        runCurrent()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
        assertEquals(failure, waiting.await().assertFailure())
        assertEquals(listOf("bind-owner", "launch", "capture", "capture"), fixture.connection.operations)
    }

    @Test
    fun malformedIdleCapturesFailWithoutDispatchingDisplay() = runTest {
        for (reply in listOf(buildJsonObject {}, buildJsonObject { put("png", buildJsonObject {}) },
            buildJsonObject { put("png", "%") }, buildJsonObject { put("png", "bm90IGEgcG5n") })) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.replies.add(Result.Success(reply))
            assertEquals("screenshot_failed", fixture.execute("wait", buildJsonObject { put("idle", true) }).assertFailure().code)
            assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
        }
    }

    @Test
    fun anIdleWaitRequiresTheDisplayToRemainAvailableAtCompletion() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        repeat(6) { fixture.connection.replies.add(Result.Success(sampleCapture(Color.BLUE))) }
        val failure = DeviceError("adb_disconnected", "The display disconnected")
        fixture.connection.replies.add(Result.Failure(failure))
        val waiting = async { fixture.execute("wait", buildJsonObject { put("idle", true) }) }
        runCurrent()
        repeat(5) { ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent() }
        assertEquals(failure, waiting.await().assertFailure())
        assertEquals("display", fixture.connection.operations.last())
    }

    @Test
    fun gesturesRequireCompleteCurrentGeometryBeforeSendingInput() = runTest {
        for (field in listOf("displayId", "rotation", "screenWidth", "screenHeight")) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.replies.add(Result.Success(JsonObject(geometry() - field)))
            assertEquals("adb_failed", fixture.execute("tap", buildJsonObject { put("x", 0); put("y", 0) }).assertFailure().code)
            assertEquals(listOf("bind-owner", "launch", "display"), fixture.connection.operations)
        }
    }

    @Test
    fun gesturesScaleBothEndpointsAndUseTheRequestedOrDefaultDuration() = runTest {
        for ((command, duration) in listOf("tap" to 80, "long-press" to 650, "swipe" to 400, "swipe" to 123)) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.replies.add(Result.Success(capture()))
            fixture.execute("screenshot", buildJsonObject {}).assertSuccess()
            fixture.connection.replies.add(Result.Success(geometry()))
            fixture.connection.replies.add(Result.Success(buildJsonObject { put("performed", true) }))
            fixture.execute(command, buildJsonObject {
                if (command == "swipe") { put("x1", 0.25); put("y1", 0.5); put("x2", 0.75); put("y2", 0.9) }
                else { put("x", 0.25); put("y", 0.5) }
                if (duration == 123) put("durationMs", duration)
            }).assertSuccess()
            val sent = fixture.connection.arguments.last()
            assertEquals(JsonPrimitive(duration), sent["durationMs"])
            assertEquals("25.0", sent.getValue("x").jsonPrimitive.content)
            assertEquals("50.0", sent.getValue("y").jsonPrimitive.content)
            assertEquals(if (command == "swipe") "75.0" else "25.0", sent.getValue("x2").jsonPrimitive.content)
            assertEquals(if (command == "swipe") "90.0" else "50.0", sent.getValue("y2").jsonPrimitive.content)
        }
    }

    @Test
    fun screenshotsRetainOnlyTheEightMostRecentFiles() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        val directory = File(fixture.root, "device-control/screenshots")
        val files = mutableListOf<File>()
        repeat(10) { index ->
            fixture.connection.replies.add(Result.Success(capture()))
            val saved = fixture.execute("screenshot", buildJsonObject {}).assertSuccess().jsonObject
            val file = File(directory, saved.getValue("path").jsonPrimitive.content.substringAfterLast('/'))
            assertTrue(file.setLastModified(1000L * (index + 1)))
            files.add(file)
        }
        assertEquals(8, directory.listFiles()!!.size)
        assertTrue(files.take(2).none { it.exists() })
        assertTrue(files.drop(2).all { it.isFile })
    }

    private fun sampleCapture(color: Int): JsonObject {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try { bitmap.eraseColor(color); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        finally { bitmap.recycle() }
        return JsonObject(geometry() + buildJsonObject {
            put("width", 64); put("height", 64); put("png", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
        })
    }

    private fun geometry() = buildJsonObject {
        put("displayId", 1); put("rotation", 0); put("screenWidth", 100); put("screenHeight", 100)
    }

    private fun capture() = JsonObject(geometry() + buildJsonObject {
        put("width", 1); put("height", 1); put("png", "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aL1sAAAAASUVORK5CYII=")
    })

    private class Fixture(val root: File, dispatcher: CoroutineDispatcher, val policy: DisplayPolicy = DisplayPolicy.VirtualOnly,
        leases: AdbInputLeases = AdbInputLeases()) {
        private val app = RuntimeEnvironment.getApplication()
        private val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns root
            every { noBackupFilesDir } returns root
        }
        val connection = Connection()
        val apps = HiddenApps(connection.mock)
        val frames = ScreenshotFrames()
        private val adbConnection = mockk<AdbConnection> {
            every { state } returns MutableStateFlow(AdbConnectionState(connected = true, authorization = AdbAuthorization.Accepted)).asStateFlow()
        }
        private val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState(enabled = true)).asStateFlow()
        }
        val backend = DeviceAdbBackend(context, frames, apps, leases)
        private val control = AndroidDeviceControl(adbConnection, setup, apps, backend, ScreenCredentials(ScreenCredentialStore(context, dispatcher)), ScreenStatus(context), dispatcher)
        val owner = control.register(policy)

        suspend fun open() { apps.launch(owner, policy, buildJsonObject {}).assertSuccess() }

        suspend fun execute(command: String, args: JsonObject) =
            control.execute(owner, DeviceCommand(DeviceAction.entries.first { it.command == command }, args, timeoutMs = 120_000))
    }

    private class Connection {
        private val mutableState = MutableStateFlow(AdbTransportSnapshot(connected = true))
        val state = mutableState.asStateFlow()
        val replies = ArrayDeque<Result<JsonObject, DeviceError>>()
        val operations = mutableListOf<String>()
        val arguments = mutableListOf<JsonObject>()
        fun disconnect() { mutableState.value = state.value.copy(connected = false, generation = state.value.generation + 1) }
        fun takeOver(owner: String) {
            mutableState.value = state.value.copy(targets = state.value.targets +
                (owner to AdbTargetState(state.value.generation, 1, AdbTargetStatus.TakenOver)))
        }

        val mock = mockk<AdbTransport> {
            every { snapshot() } answers { this@Connection.state.value }
            every { forgetTarget(any()) } returns Unit
            every { requireConnected() } returns Result.Success(Unit)
            every { disconnect(any()) } returns true
            coEvery { rpc(any(), any(), any()) } coAnswers {
                val operation = secondArg<String>()
                operations.add(operation)
                arguments.add(thirdArg())
                when (operation) {
                    "bind-owner" -> Result.Success(buildJsonObject {})
                    "launch" -> Result.Success(buildJsonObject { put("displayId", 1); put("taskId", 2); put("generation", 1) })
                    else -> replies.removeFirst()
                }
            }
        }
    }
}
