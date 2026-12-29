package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportEvent
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.validateHiddenLaunchEnvelope
import com.zoffl.android.bot.gateway.device.validateScreenUnlockEnvelope
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.android.bot.gateway.device.generation
import com.zoffl.android.bot.stateful.device.generation

@OptIn(ExperimentalCoroutinesApi::class)
class HiddenAppsConnectionTest {
    @Test
    fun malformedLaunchRepliesBlockControlUntilAnExplicitSuccessfulRelaunch() = runTest {
        for (source in listOf("{}", """{"displayId":1}""", """{"displayId":0,"taskId":2,"generation":1}""",
            """{"displayId":{},"taskId":2,"generation":1}""", """{"displayId":1,"taskId":[]}""")) {
            val owner = "owner"
            val policy = DisplayPolicy.VirtualOnly
            val connection = Connection(listOf(success("{}"), success(source), success("""{"displayId":1,"taskId":2,"generation":1}""")))
            val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
            val failure = apps.launch(owner, policy, IntentLaunchSpec()).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(failure, apps.checkAvailable(owner, policy).assertFailure())
            assertEquals(failure, apps.capture(owner, policy).assertFailure())
            apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
            apps.checkAvailable(owner, policy).assertSuccess()
            assertEquals(listOf("bind-owner", "launch", "launch"), connection.operations)
        }
    }

    @Test
    fun disconnectDuringOwnerBindingCannotAuthorizeALaunchOnTheNextGeneration() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val binding = CompletableDeferred<Unit>()
        val connection = Connection(listOf(success("{}")), binding)
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        val launch = async { apps.launch(owner, policy, IntentLaunchSpec()) }
        connection.bindEntered.await()
        connection.mock.disconnect()
        binding.complete(Unit)
        assertEquals("adb_disconnected", launch.await().assertFailure().code)
        assertEquals(listOf("bind-owner"), connection.operations)
        assertEquals("adb_disconnected", apps.checkAvailable(owner, policy).assertFailure().code)
    }

    @Test
    fun failedReleaseKeepsTheTransportAndRetriesCleanupBeforeRelaunch() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val error = DeviceError("adb_failed", "The hidden helper rejected cleanup.")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(error), success("{}"), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.release(owner)
        assertEquals(AdbTransportStatus.Connected(), connection.state.value)
        assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.checkAvailable(owner, policy).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "clear", "bind-owner", "launch"), connection.operations)
    }

    @Test
    fun aFailedRelaunchDoesNotResumeControlAfterUserTakeover() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val takeover = DeviceError("user_takeover", "The user opened this app.")
        val launchFailure = DeviceError("hidden_launch_failed", "The replacement app could not launch.")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(takeover), Result.Failure(launchFailure)))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        assertEquals(takeover, apps.capture(owner, policy).assertFailure())
        assertEquals(launchFailure, apps.launch(owner, policy, IntentLaunchSpec()).assertFailure())
        assertEquals("user_takeover", apps.checkAvailable(owner, policy).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "capture", "launch"), connection.operations)
    }

    @Test
    fun cancellingAnUnlockDuringOwnerBindingKeepsTheConnection() = runTest {
        for (replaced in listOf(false, true)) {
            val owner = "owner"
            val policy = DisplayPolicy.PhysicalAllowed
            val connection = Connection(emptyList(), CompletableDeferred())
            val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
            val unlock = async { apps.unlockScreen(owner, policy, CredentialKind.Password, "unused") }
            connection.bindEntered.await()
            if (replaced) connection.reconnect()
            val before = connection.state.value
            unlock.cancelAndJoin()
            assertEquals(before, connection.state.value)
            assertEquals(listOf("bind-owner"), connection.operations)
        }
    }

    @Test
    fun malformedUnlockConfirmationFailsWithoutThrowingThroughTheConnectionContract() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.PhysicalAllowed
        val connection = Connection(listOf(success("{}"), success("""{"unlocked":{}}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        assertEquals("screen_unlock_failed", apps.unlockScreen(owner, policy, CredentialKind.None, "").assertFailure().code)
        assertEquals(listOf("bind-owner", "unlock-screen"), connection.operations)
    }

    @Test
    fun aCompletedLaunchReplyCannotReviveATargetAfterDisconnectAndReconnect() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}")), launchReply = reply)
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        val launch = async { apps.launch(owner, policy, IntentLaunchSpec()) }
        connection.launchEntered.await()
        reply.complete(success("""{"displayId":1,"taskId":2,"generation":1}"""))
        connection.mock.disconnect()
        connection.reconnect()
        launch.join()
        assertEquals("adb_disconnected", apps.checkAvailable(owner, policy).assertFailure().code)
    }

    @Test
    fun aCompletedLaunchReplyCannotOverwriteANewerTakeoverEvent() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}")), launchReply = reply)
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        val launch = async { apps.launch(owner, policy, IntentLaunchSpec()) }
        connection.launchEntered.await()
        reply.complete(success("""{"displayId":1,"taskId":2,"generation":1}"""))
        connection.takeOver(owner)
        launch.join()
        assertEquals("user_takeover", apps.checkAvailable(owner, policy).assertFailure().code)
    }

    @Test
    fun takeoverOfThePreviousTargetCannotRejectANewerSuccessfulLaunch() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")), launchReply = reply)
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        val replacement = async { apps.launch(owner, policy, IntentLaunchSpec()) }
        connection.launchEntered.await()
        connection.takeOver(owner, generation = 1)
        reply.complete(success("""{"displayId":1,"taskId":3,"generation":3}"""))
        replacement.await().assertSuccess()
        apps.checkAvailable(owner, policy).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "launch"), connection.operations)
    }

    @Test
    fun aRetiredConnectionsTakeoverCannotStopTheReconnectedTarget() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("""{"displayId":2,"taskId":3,"generation":1}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        connection.mock.disconnect()
        connection.reconnect()
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        connection.takeOver(owner, generation = 1, connectionGeneration = 0)
        apps.checkAvailable(owner, policy).assertSuccess()
    }

    @Test
    fun currentTakeoverStateRejectsControlBeforeAnyCollectorRuns() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()

        connection.takeOver(owner)

        assertEquals("user_takeover", apps.checkAvailable(owner, policy).assertFailure().code)
        assertEquals("user_takeover", apps.capture(owner, policy).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), connection.operations)
    }

    @Test
    fun takeoverRemainsVisibleWhenDisconnectAndReconnectReplaceIntermediateStates() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()

        connection.takeOver(owner)
        connection.mock.disconnect()
        connection.reconnect()

        assertEquals("user_takeover", apps.checkAvailable(owner, policy).assertFailure().code)
        apps.clear(owner)
        assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
    }

    @Test
    fun releaseClearsRetainedTargetStateWhileDisconnected() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        connection.takeOver(owner)
        connection.mock.disconnect()

        apps.release(owner)

        assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), connection.operations)
    }

    @Test
    fun failedCleanupOfARetiredConnectionDoesNotDisconnectItsReplacement() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")), clearReply = reply)
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        val release = async { apps.release(owner) }
        connection.clearEntered.await()
        reply.complete(Result.Failure(DeviceError("adb_disconnected", "The old connection closed.")))
        connection.mock.disconnect()
        connection.reconnect()
        val replacement = connection.state.value
        release.await()
        assertEquals(replacement, connection.state.value)
    }

    @Test
    fun aFailedQueuedClearBlocksRelaunchUntilCleanupSucceeds() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val failure = DeviceError("adb_failed", "Cleanup failed")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(failure), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.clear(owner)
        assertEquals(failure, apps.launch(owner, policy, IntentLaunchSpec()).assertFailure())
        assertEquals(failure, apps.checkAvailable(owner, policy).assertFailure())
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.checkAvailable(owner, policy).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "clear", "launch"), connection.operations)
    }

    @Test
    fun aVisibleLaunchRetiresTheHiddenTargetAndPendingCleanup() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.PhysicalAllowed
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("{}")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.clear(owner)
        apps.launchVisible(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.displayGeometry(owner, policy).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "visible-launch", "display"), connection.operations)
    }

    @Test
    fun successfulReleaseKeepsTheTransportAndRebindsBeforeTheNextLaunch() = runTest {
        val owner = "owner"
        val policy = DisplayPolicy.VirtualOnly
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        apps.release(owner)
        assertEquals(AdbTransportStatus.Connected(), connection.state.value)
        assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
        apps.launch(owner, policy, IntentLaunchSpec()).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "bind-owner", "launch"), connection.operations)
    }

    @Test
    fun disconnectOnlyRetiresTheGenerationThatRequestedCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val initial = connection.state.value
        connection.disconnectTransport(expectedGeneration = initial.generation)
        val retired = connection.state.value
        assertEquals(AdbConnectionState.Disconnected(generation = initial.generation + 1), retired)
        connection.disconnectTransport(expectedGeneration = initial.generation)
        assertEquals(retired, connection.state.value)
    }

    private fun success(source: String): Result<JsonObject, DeviceError> = Result.Success(Json.parseToJsonElement(source).jsonObject)

    private class Connection(
        initialReplies: List<Result<JsonObject, DeviceError>>,
        private val binding: CompletableDeferred<Unit>? = null,
        private val launchReply: CompletableDeferred<Result<JsonObject, DeviceError>>? = null,
        private val clearReply: CompletableDeferred<Result<JsonObject, DeviceError>>? = null,
    ) {
        private val mutableState = MutableStateFlow<AdbTransportStatus>(AdbTransportStatus.Connected())
        val state = mutableState.asStateFlow()
        private val mutableEvents = MutableSharedFlow<AdbTransportEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private val replies = ArrayDeque(initialReplies)
        val operations = mutableListOf<String>()
        val bindEntered = CompletableDeferred<Unit>()
        val launchEntered = CompletableDeferred<Unit>()
        val clearEntered = CompletableDeferred<Unit>()

        private suspend fun nextReply(operation: String): Result<JsonObject, DeviceError> {
            operations.add(operation)
            if (operation == "bind-owner") { bindEntered.complete(Unit); binding?.await() }
            return when {
                operation == "launch" && launchReply != null && replies.isEmpty() -> { launchEntered.complete(Unit); launchReply.await() }
                operation == "clear" && clearReply != null -> { clearEntered.complete(Unit); clearReply.await() }
                else -> replies.removeFirst()
            }
        }

        val mock = mockk<AdbTransport> {
            every { events } returns mutableEvents.asSharedFlow()
            every { status() } answers { this@Connection.state.value }
            every { requireConnected() } answers {
                if (this@Connection.state.value is AdbTransportStatus.Connected) Result.Success(Unit)
                else Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            coEvery { bindOwner(any(), any()) } coAnswers { nextReply("bind-owner").map {} }
            coEvery { launchHidden(any(), any()) } coAnswers {
                nextReply("launch").flatMap { obj ->
                    validateHiddenLaunchEnvelope("""{"result":$obj}""").map { gen ->
                        val displayId = (obj["displayId"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 1
                        val taskId = (obj["taskId"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: -1
                        HiddenDisplayLaunch(HiddenDisplayGeometry(displayId, 0, 100, 200), taskId, true, gen)
                    }
                }
            }
            coEvery { launchVisible(any(), any()) } coAnswers { nextReply("visible-launch").map {} }
            coEvery { clearTarget(any()) } coAnswers { nextReply("clear").map {} }
            coEvery { capture(any(), any()) } coAnswers {
                val owner = firstArg<String>()
                val targetGen = secondArg<Long?>()
                val connGen = this@Connection.state.value.generation
                val res = nextReply("capture")
                if (res is Result.Failure && res.error.code == "user_takeover" && targetGen != null) {
                    takeOver(owner, targetGen, connGen)
                }
                res.map { HiddenCaptureResult(HiddenDisplayGeometry(1, 0, 100, 200), 100, 200, "") }
            }
            coEvery { displayGeometry(any(), any()) } coAnswers {
                nextReply("display").map { HiddenDisplayGeometry(0, 0, 100, 200) }
            }
            coEvery { unlockScreen(any(), any(), any()) } coAnswers {
                nextReply("unlock-screen").flatMap { validateScreenUnlockEnvelope("""{"result":$it}""") }
            }
            coEvery { disconnect(any()) } answers {
                val expectedGeneration = firstArg<Long?>()
                if (expectedGeneration != null && expectedGeneration != this@Connection.state.value.generation) return@answers false
                val generation = this@Connection.state.value.generation
                mutableState.value = AdbTransportStatus.Disconnected(generation = generation + 1)
                true
            }
        }

        fun reconnect() { mutableState.value = AdbTransportStatus.Connected(generation = state.value.generation + 1) }

        fun takeOver(owner: String, generation: Long = 1, connectionGeneration: Long = state.value.generation) {
            mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(owner, connectionGeneration, generation))
        }
    }
}
