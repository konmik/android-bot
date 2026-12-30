package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbTakeoverEvent
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.requestedIntentDisplay
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputLease
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import com.zoffl.android.bot.gateway.device.generation

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceAdbBackendContractTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun incompleteCaptureGeometryReturnsFailureWithoutSavingAFrame() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.captures.add(Result.Failure(DeviceError("adb_failed", "Android did not return display geometry")))
        assertEquals("adb_failed", fixture.execute("screenshot").assertFailure().code)
        assertTrue(fixture.root.walkTopDown().none { it.extension == "png" })
    }

    @Test
    fun captureFailuresAndBlockedStorageDoNotCreateUsableFrames() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        val failure = DeviceError("screenshot_failed", "Native capture failed")
        fixture.connection.captures.add(Result.Failure(failure))
        assertEquals(failure, fixture.execute("screenshot").assertFailure())
        File(fixture.root, "device-control").writeText("Blocked directory")
        fixture.connection.captures.add(Result.Success(capture()))
        assertEquals("screenshot_failed", fixture.execute("screenshot").assertFailure().code)
        assertEquals("screenshot_required", fixture.frames.point(fixture.owner, null, 1, 0, 100, 100, 0f, 0f).assertFailure().code)
    }

    @Test
    fun savedScreenshotsScaleCoordinatesAndRejectChangedGeometry() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.captures.add(Result.Success(capture()))
        val screenshot = (fixture.execute("screenshot").assertSuccess() as DeviceResult.Captured).result
        assertTrue(!screenshot.path.contains(screenshot.screenshotId))
        assertTrue(File(fixture.root, screenshot.path.removePrefix("/")).isFile)
        val arguments = """{"x":0.5,"y":0.5,"screenshotId":"${screenshot.screenshotId}"}"""
        fixture.connection.geometries.add(Result.Success(geometry()))
        fixture.connection.unitReplies.add(Result.Success(Unit))
        fixture.execute("tap", arguments).assertSuccess()
        val sent = fixture.connection.swipes.last()
        assertEquals(50f, sent.x, 0f)
        assertEquals(50f, sent.y, 0f)
        fixture.connection.geometries.add(Result.Success(geometry(rotation = 1)))
        assertEquals("stale_screenshot", fixture.execute("tap", arguments).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "capture", "display", "tap", "display"), fixture.connection.operations)
    }

    @Test
    fun physicalActionsRequireCredentialSetupBeforeNativeDispatch() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        assertEquals("screen_unlock_required", fixture.execute("screenshot").assertFailure().code)
        assertTrue(fixture.connection.operations.isEmpty())
    }

    @Test
    fun hiddenLaunchDoesNotRequireTheMainScreenCredentialInAnOpenChat() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.execute("intent", """{"action":"android.intent.action.VIEW"}""").assertSuccess()
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
        assertEquals("screen_unlock_required", fixture.execute("intent",
            """{"action":"android.intent.action.VIEW","hidden":false}""").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun hiddenScreenshotsAndInputDoNotRequireTheMainScreenCredentialInAnOpenChat() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        fixture.connection.captures.add(Result.Success(capture()))
        val screenshot = (fixture.execute("screenshot").assertSuccess() as DeviceResult.Captured).result
        fixture.connection.geometries.add(Result.Success(geometry()))
        fixture.connection.unitReplies.add(Result.Success(Unit))
        fixture.execute("tap", """{"x":0.5,"y":0.5,"screenshotId":"${screenshot.screenshotId}"}""").assertSuccess()
        for ((command, arguments) in listOf(
            "type" to """{"value":"hidden note"}""",
            "editor-action" to "{}",
            "press" to """{"action":"back"}""",
        )) {
            fixture.connection.unitReplies.add(Result.Success(Unit))
            fixture.execute(command, arguments).assertSuccess()
        }
        assertEquals(listOf("bind-owner", "launch", "capture", "display", "tap", "type", "editor-action", "press"), fixture.connection.operations)
    }

    @Test
    fun inputAcquisitionUsesTheOwnedLeaseDeadlineAndRevokesTheSameToken() = runTest {
        val lease = AdbInputLease("owned-input", 7623)
        val inputSession = mockk<AdbInputSession> {
            every { beginLease(any()) } returns lease
            every { revokeLease(any(), any()) } returns Unit
        }
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), inputSession = inputSession)
        fixture.open()
        fixture.connection.unitReplies.add(Result.Success(Unit))
        fixture.execute("type", """{"value":"Text"}""").assertSuccess()
        val request = fixture.connection.types.last()
        assertEquals(fixture.owner, request.owner)
        assertEquals(lease.token, request.leaseToken)
        assertEquals(lease.expiresAt, request.leaseDeadline)
        verify(exactly = 1) { inputSession.revokeLease(fixture.owner, lease.token) }
    }

    @Test
    fun hiddenIdleWaitsReachTheirTargetWithoutRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        val failure = DeviceError("screenshot_failed", "Hidden capture failed")
        fixture.connection.captures.add(Result.Failure(failure))
        assertEquals(failure, fixture.execute("wait", """{"idle":true}""").assertFailure())
        assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
    }

    @Test
    fun aVisibleLaunchStillRequiresTheMainScreenCredentialAfterHiddenControl() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        assertEquals("screen_unlock_required", fixture.execute("intent",
            """{"action":"android.intent.action.VIEW","hidden":false}""").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun aTakenOverHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        val failure = DeviceError("user_takeover", "The user opened this app.")
        fixture.connection.captures.add(Result.Failure(failure))
        fixture.apps.capture(fixture.owner, fixture.policy).assertFailure()
        fixture.connection.takeOver(fixture.owner)
        assertEquals("user_takeover", fixture.execute("screenshot").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
    }

    @Test
    fun aDisconnectedHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        fixture.open()
        fixture.connection.disconnect()
        assertEquals("adb_disconnected", fixture.execute("screenshot").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), fixture.connection.operations)
    }

    @Test
    fun aFailedHiddenTargetReturnsItsErrorBeforeRequiringTheMainScreenCredential() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler), DisplayPolicy.PhysicalAllowed)
        val failure = DeviceError("hidden_launch_failed", "Hidden launch failed")
        coEvery { fixture.connection.mock.launchHidden(fixture.owner, any()) } returns Result.Failure(failure)
        fixture.apps.launch(fixture.owner, fixture.policy, IntentLaunchSpec()).assertFailure()
        assertEquals(failure, fixture.execute("screenshot").assertFailure())
        assertEquals(listOf("bind-owner"), fixture.connection.operations)
    }

    @Test
    fun aVirtualOnlyOwnerWithoutAHiddenTargetCannotCaptureTheMainDisplay() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        assertEquals("hidden_target_required", fixture.execute("screenshot").assertFailure().code)
        assertTrue(fixture.connection.operations.isEmpty())
    }

    @Test
    fun anIdleWaitRestartsAfterAVisibleChangeAndFinishesAfterTheQuietPeriod() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        for (color in listOf(Color.RED, Color.BLUE, Color.BLUE, Color.BLUE)) fixture.connection.captures.add(Result.Success(sampleCapture(color)))
        fixture.connection.geometries.add(Result.Success(geometry()))
        val waiting = async { fixture.execute("wait", """{"idle":true,"quietMs":150}""") }
        runCurrent()
        repeat(2) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
            assertTrue(!waiting.isCompleted)
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
        assertEquals(DeviceResult.WaitIdle, waiting.await().assertSuccess())
        assertEquals(listOf("bind-owner", "launch", "capture", "capture", "capture", "capture", "display"), fixture.connection.operations)
    }

    @Test
    fun anIdleWaitReturnsACaptureFailureWithoutReportingIdle() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.captures.add(Result.Success(sampleCapture(Color.RED)))
        val failure = DeviceError("screenshot_failed", "Capture stopped")
        fixture.connection.captures.add(Result.Failure(failure))
        val waiting = async { fixture.execute("wait", """{"idle":true}""") }
        runCurrent()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent()
        assertEquals(failure, waiting.await().assertFailure())
        assertEquals(listOf("bind-owner", "launch", "capture", "capture"), fixture.connection.operations)
    }

    @Test
    fun malformedIdleCapturesFailWithoutDispatchingDisplay() = runTest {
        for (reply in listOf(
            Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot")),
            Result.Success(HiddenCaptureResult(geometry(), 64, 64, "%")),
            Result.Success(HiddenCaptureResult(geometry(), 64, 64, "bm90IGEgcG5n")),
        )) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.captures.add(reply)
            assertEquals("screenshot_failed", fixture.execute("wait", """{"idle":true}""").assertFailure().code)
            assertEquals(listOf("bind-owner", "launch", "capture"), fixture.connection.operations)
        }
    }

    @Test
    fun anIdleWaitRequiresTheDisplayToRemainAvailableAtCompletion() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        repeat(6) { fixture.connection.captures.add(Result.Success(sampleCapture(Color.BLUE))) }
        val failure = DeviceError("adb_disconnected", "The display disconnected")
        fixture.connection.geometries.add(Result.Failure(failure))
        val waiting = async { fixture.execute("wait", """{"idle":true}""") }
        runCurrent()
        repeat(5) { ShadowSystemClock.advanceBy(Duration.ofMillis(100)); advanceTimeBy(100); runCurrent() }
        assertEquals(failure, waiting.await().assertFailure())
        assertEquals("display", fixture.connection.operations.last())
    }

    @Test
    fun gesturesRequireCompleteCurrentGeometryBeforeSendingInput() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        fixture.connection.geometries.add(Result.Failure(DeviceError("adb_failed", "Android did not return display geometry")))
        assertEquals("adb_failed", fixture.execute("tap", """{"x":0,"y":0}""").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "display"), fixture.connection.operations)
    }

    @Test
    fun gesturesScaleBothEndpointsAndUseTheRequestedOrDefaultDuration() = runTest {
        for ((command, duration) in listOf("tap" to 80, "long-press" to 650, "swipe" to 400, "swipe" to 123)) {
            val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            fixture.open()
            fixture.connection.captures.add(Result.Success(capture()))
            fixture.execute("screenshot").assertSuccess()
            fixture.connection.geometries.add(Result.Success(geometry()))
            fixture.connection.unitReplies.add(Result.Success(Unit))
            val args = if (command == "swipe") {
                val extra = if (duration == 123) ""","durationMs":$duration""" else ""
                """{"x1":0.25,"y1":0.5,"x2":0.75,"y2":0.9$extra}"""
            } else """{"x":0.25,"y":0.5}"""
            fixture.execute(command, args).assertSuccess()
            val sent = fixture.connection.swipes.last()
            assertEquals(duration, sent.durationMs)
            assertEquals(25f, sent.x, 0f)
            assertEquals(50f, sent.y, 0f)
            assertEquals(if (command == "swipe") 75f else 25f, sent.x2, 0f)
            assertEquals(if (command == "swipe") 90f else 50f, sent.y2, 0f)
        }
    }

    @Test
    fun screenshotsRetainOnlyTheEightMostRecentFiles() = runTest {
        val fixture = Fixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        fixture.open()
        val directory = File(fixture.root, "device-control/screenshots")
        val files = mutableListOf<File>()
        repeat(10) { index ->
            fixture.connection.captures.add(Result.Success(capture()))
            val saved = (fixture.execute("screenshot").assertSuccess() as DeviceResult.Captured).result
            val file = File(directory, saved.path.substringAfterLast('/'))
            assertTrue(file.setLastModified(1000L * (index + 1)))
            files.add(file)
        }
        assertEquals(8, directory.listFiles()!!.size)
        assertTrue(files.take(2).none { it.exists() })
        assertTrue(files.drop(2).all { it.isFile })
    }

    private fun sampleCapture(color: Int): HiddenCaptureResult {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try { bitmap.eraseColor(color); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        finally { bitmap.recycle() }
        return HiddenCaptureResult(geometry(), 64, 64, Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
    }

    private fun geometry(rotation: Int = 0) = HiddenDisplayGeometry(1, rotation, 100, 100)

    private fun capture() = HiddenCaptureResult(geometry(), 1, 1, "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aL1sAAAAASUVORK5CYII=")

    private data class SwipeCall(val operation: String, val x: Float, val y: Float, val x2: Float, val y2: Float, val durationMs: Int)

    private data class TypeCall(val owner: String, val leaseToken: String, val leaseDeadline: Long, val value: String)

    private class Fixture(val root: File, dispatcher: CoroutineDispatcher, val policy: DisplayPolicy = DisplayPolicy.VirtualOnly,
        inputSession: AdbInputSession? = null) {
        private val app = RuntimeEnvironment.getApplication()
        private val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns root
            every { noBackupFilesDir } returns root
        }
        val connection = Connection()
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher()))
        val frames = ScreenshotFrames()
        private val adbConnection = mockk<AdbConnection> {
            every { state } returns MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 0)).asStateFlow()
        }
        private val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState(enabled = true)).asStateFlow()
        }
        val backend = DeviceAdbBackend(context, frames, apps, mockDispatchers(dispatcher))
        private val control = AndroidDeviceControl(
            adbConnection,
            setup,
            apps,
            backend,
            inputSession ?: AdbInputSession(adbConnection, AdbInputGateway(mockDispatchers(dispatcher)), mockk(), mockDispatchers(dispatcher)),
            ScreenCredentials(ScreenCredentialStore(context, mockDispatchers(dispatcher)), apps, ScreenStatus(context, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)),
            DeviceControlLeases(),
            mockDispatchers(dispatcher),
        )
        val owner = control.register(policy)

        suspend fun open() { apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess() }

        suspend fun execute(command: String, args: String = "{}"): Result<DeviceResult, DeviceError> {
            val request = decodeDeviceRequest("""{"id":"req","owner":"$owner","command":"$command","args":$args,"timeoutMs":120000}""").assertSuccess()
            val op = request.operation as IncomingDeviceOperation.Control
            val display = requestedIntentDisplay(op.hidden)
            return control.executeStep(owner, op.step, display, request.timeoutMs)
        }
    }

    private class Connection {
        private var connected = true
        private val statusFlow = MutableSharedFlow<AdbTransportStatus>(extraBufferCapacity = 64)
        private val takeoverFlow = MutableSharedFlow<AdbTakeoverEvent>(extraBufferCapacity = 64)
        val captures = ArrayDeque<Result<HiddenCaptureResult, DeviceError>>()
        val geometries = ArrayDeque<Result<HiddenDisplayGeometry, DeviceError>>()
        val unitReplies = ArrayDeque<Result<Unit, DeviceError>>()
        val operations = mutableListOf<String>()
        val swipes = mutableListOf<SwipeCall>()
        val types = mutableListOf<TypeCall>()

        fun disconnect() {
            connected = false
            statusFlow.tryEmit(AdbTransportStatus.Disconnected())
        }

        fun takeOver(owner: String) {
            takeoverFlow.tryEmit(AdbTakeoverEvent(owner, 1L))
        }

        val mock = mockk<AdbTransport> {
            every { statusEvents } returns statusFlow
            every { takeoverEvents } returns takeoverFlow
            every { requireConnected() } answers {
                if (connected) Result.Success(Unit)
                else Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            coEvery { disconnect(any()) } returns Result.Success(Unit)
            coEvery { bindOwner(any(), any()) } coAnswers { operations.add("bind-owner"); Result.Success(Unit) }
            coEvery { clearTarget(any()) } coAnswers { operations.add("clear"); Result.Success(Unit) }
            coEvery { launchHidden(any(), any()) } coAnswers {
                operations.add("launch")
                Result.Success(HiddenDisplayLaunch(HiddenDisplayGeometry(1, 0, 100, 100), 2, true, 1L))
            }
            coEvery { launchVisible(any(), any()) } coAnswers { operations.add("visible-launch"); Result.Success(Unit) }
            coEvery { capture(any(), any()) } coAnswers { operations.add("capture"); captures.removeFirst() }
            coEvery { displayGeometry(any(), any()) } coAnswers { operations.add("display"); geometries.removeFirst() }
            coEvery { swipe(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val op = secondArg<String>()
                operations.add(op)
                swipes.add(SwipeCall(op, arg(2), arg(3), arg(4), arg(5), arg(6)))
                unitReplies.removeFirst()
            }
            coEvery { typeText(any(), any(), any(), any(), any()) } coAnswers {
                operations.add("type")
                types.add(TypeCall(firstArg(), secondArg(), thirdArg(), arg(3)))
                unitReplies.removeFirst()
            }
            coEvery { editorAction(any(), any(), any(), any()) } coAnswers {
                operations.add("editor-action")
                unitReplies.removeFirst()
            }
            coEvery { press(any(), any(), any()) } coAnswers {
                operations.add("press")
                unitReplies.removeFirst()
            }
        }
    }
}
