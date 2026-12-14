package com.zoffl.mybot.device

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.CredentialKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.AdbTargetState
import com.zoffl.mybot.gateway.device.AdbTargetStatus
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.AdbTransportSnapshot
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies

class HiddenAppsConnectionTest {
    @Test
    fun malformedLaunchRepliesBlockControlUntilAnExplicitSuccessfulRelaunch() = runTest {
        for (source in listOf("{}", """{"displayId":1}""", """{"displayId":0,"taskId":2,"generation":1}""",
            """{"displayId":{},"taskId":2,"generation":1}""", """{"displayId":1,"taskId":[]}""")) {
            val policies = DeviceOwnerPolicies()
            val owner = policies.register(DisplayPolicy.VirtualOnly)
            val connection = Connection(listOf(success("{}"), success(source), success("""{"displayId":1,"taskId":2,"generation":1}""")))
            val apps = HiddenApps(connection.mock, policies)
            val failure = apps.launch(owner, buildJsonObject {}).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(failure, apps.checkAvailable(owner).assertFailure())
            assertEquals(failure, apps.command(owner, "screenshot").assertFailure())
            apps.launch(owner, buildJsonObject {}).assertSuccess()
            apps.checkAvailable(owner).assertSuccess()
            assertEquals(listOf("bind-owner", "launch", "launch"), connection.operations)
        }
    }

    @Test
    fun disconnectDuringOwnerBindingCannotAuthorizeALaunchOnTheNextGeneration() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val binding = CompletableDeferred<Unit>()
        val connection = Connection(listOf(success("{}")), binding)
        val apps = HiddenApps(connection.mock, policies)
        val launch = async { apps.launch(owner, buildJsonObject {}) }
        connection.bindEntered.await()
        connection.mock.disconnect()
        binding.complete(Unit)
        assertEquals("adb_disconnected", launch.await().assertFailure().code)
        assertEquals(listOf("bind-owner"), connection.operations)
        assertEquals("adb_disconnected", apps.checkAvailable(owner).assertFailure().code)
    }

    @Test
    fun failedReleaseKeepsTheTransportAndRetriesCleanupBeforeRelaunch() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val error = DeviceError("adb_failed", "The hidden helper rejected cleanup.")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(error), success("{}"), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.release(owner)
        assertEquals(AdbTransportSnapshot(connected = true), connection.state.value)
        assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.checkAvailable(owner).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "clear", "bind-owner", "launch"), connection.operations)
    }

    @Test
    fun aFailedRelaunchDoesNotResumeControlAfterUserTakeover() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val takeover = DeviceError("user_takeover", "The user opened this app.")
        val launchFailure = DeviceError("hidden_launch_failed", "The replacement app could not launch.")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(takeover), Result.Failure(launchFailure)))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        assertEquals(takeover, apps.command(owner, "screenshot").assertFailure())
        assertEquals(launchFailure, apps.launch(owner, buildJsonObject {}).assertFailure())
        assertEquals("user_takeover", apps.checkAvailable(owner).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch", "screenshot", "launch"), connection.operations)
    }

    @Test
    fun cancellingAnUnlockDuringOwnerBindingKeepsTheConnection() = runTest {
        for (replaced in listOf(false, true)) {
            val policies = DeviceOwnerPolicies()
            val owner = policies.register(DisplayPolicy.PhysicalAllowed)
            val connection = Connection(emptyList(), CompletableDeferred())
            val apps = HiddenApps(connection.mock, policies)
            val unlock = async { apps.unlockScreen(owner, CredentialKind.Password, "unused".toCharArray()) }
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
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.PhysicalAllowed)
        val connection = Connection(listOf(success("{}"), success("""{"unlocked":{}}""")))
        val apps = HiddenApps(connection.mock, policies)
        assertEquals("screen_unlock_failed", apps.unlockScreen(owner, CredentialKind.None, charArrayOf()).assertFailure().code)
        assertEquals(listOf("bind-owner", "unlock-screen"), connection.operations)
    }

    @Test
    fun aCompletedLaunchReplyCannotReviveATargetAfterDisconnectAndReconnect() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}")), launchReply = reply)
        val apps = HiddenApps(connection.mock, policies)
        val launch = async { apps.launch(owner, buildJsonObject {}) }
        connection.launchEntered.await()
        reply.complete(success("""{"displayId":1,"taskId":2,"generation":1}"""))
        connection.mock.disconnect()
        connection.reconnect()
        launch.join()
        assertEquals("adb_disconnected", apps.checkAvailable(owner).assertFailure().code)
    }

    @Test
    fun aCompletedLaunchReplyCannotOverwriteANewerTakeoverEvent() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}")), launchReply = reply)
        val apps = HiddenApps(connection.mock, policies)
        val launch = async { apps.launch(owner, buildJsonObject {}) }
        connection.launchEntered.await()
        reply.complete(success("""{"displayId":1,"taskId":2,"generation":1}"""))
        connection.takeOver(owner)
        launch.join()
        assertEquals("user_takeover", apps.checkAvailable(owner).assertFailure().code)
    }

    @Test
    fun takeoverOfThePreviousTargetCannotRejectANewerSuccessfulLaunch() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")), launchReply = reply)
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        val replacement = async { apps.launch(owner, buildJsonObject {}) }
        connection.launchEntered.await()
        connection.takeOver(owner, generation = 1)
        reply.complete(success("""{"displayId":1,"taskId":3,"generation":3}"""))
        replacement.await().assertSuccess()
        apps.checkAvailable(owner).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "launch"), connection.operations)
    }

    @Test
    fun aRetiredConnectionsTakeoverCannotStopTheReconnectedTarget() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("""{"displayId":2,"taskId":3,"generation":1}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        connection.mock.disconnect()
        connection.reconnect()
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        connection.takeOver(owner, generation = 1, connectionGeneration = 0)
        apps.checkAvailable(owner).assertSuccess()
    }

    @Test
    fun currentTakeoverStateRejectsControlBeforeAnyCollectorRuns() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()

        connection.takeOver(owner)

        assertEquals("user_takeover", apps.checkAvailable(owner).assertFailure().code)
        assertEquals("user_takeover", apps.command(owner, "screenshot").assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), connection.operations)
    }

    @Test
    fun takeoverRemainsVisibleWhenDisconnectAndReconnectReplaceIntermediateStates() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()

        connection.takeOver(owner)
        connection.mock.disconnect()
        connection.reconnect()

        assertEquals("user_takeover", apps.checkAvailable(owner).assertFailure().code)
        apps.clear(owner)
        assertNull(connection.state.value.targets[owner])
        assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
    }

    @Test
    fun releaseClearsRetainedTargetStateWhileDisconnected() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        connection.takeOver(owner)
        connection.mock.disconnect()

        apps.release(owner)

        assertNull(connection.state.value.targets[owner])
        assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
        assertEquals(listOf("bind-owner", "launch"), connection.operations)
    }

    @Test
    fun failedCleanupOfARetiredConnectionDoesNotDisconnectItsReplacement() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val reply = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}""")), clearReply = reply)
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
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
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val failure = DeviceError("adb_failed", "Cleanup failed")
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            Result.Failure(failure), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.clear(owner)
        assertEquals(failure, apps.launch(owner, buildJsonObject {}).assertFailure())
        assertEquals(failure, apps.checkAvailable(owner).assertFailure())
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.checkAvailable(owner).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "clear", "launch"), connection.operations)
    }

    @Test
    fun aVisibleLaunchRetiresTheHiddenTargetAndPendingCleanup() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.PhysicalAllowed)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("{}")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.clear(owner)
        apps.launchVisible(owner, buildJsonObject {}).assertSuccess()
        apps.command(owner, "display").assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "visible-launch", "display"), connection.operations)
    }

    @Test
    fun successfulReleaseKeepsTheTransportAndRebindsBeforeTheNextLaunch() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connection = Connection(listOf(success("{}"), success("""{"displayId":1,"taskId":2,"generation":1}"""),
            success("{}"), success("{}"), success("""{"displayId":1,"taskId":3,"generation":2}""")))
        val apps = HiddenApps(connection.mock, policies)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        apps.release(owner)
        assertEquals(AdbTransportSnapshot(connected = true), connection.state.value)
        assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
        apps.launch(owner, buildJsonObject {}).assertSuccess()
        assertEquals(listOf("bind-owner", "launch", "clear", "bind-owner", "launch"), connection.operations)
    }

    @Test
    fun disconnectOnlyRetiresTheGenerationThatRequestedCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), dispatcher), AdbInputLeases(), dispatcher)
        val initial = connection.state.value
        connection.disconnectTransport(expectedGeneration = initial.generation)
        val retired = connection.state.value
        assertEquals(initial.copy(generation = initial.generation + 1), retired)
        connection.disconnectTransport(expectedGeneration = initial.generation)
        assertEquals(retired, connection.state.value)
    }

    private fun success(source: String): Result<JsonObject, DeviceError> = Result.Success(Json.parseToJsonElement(source).jsonObject)

    private class Connection(initialReplies: List<Result<JsonObject, DeviceError>>, private val binding: CompletableDeferred<Unit>? = null,
        private val launchReply: CompletableDeferred<Result<JsonObject, DeviceError>>? = null,
        private val clearReply: CompletableDeferred<Result<JsonObject, DeviceError>>? = null) {
        private val mutableState = MutableStateFlow(AdbTransportSnapshot(connected = true))
        val state = mutableState.asStateFlow()
        private val replies = ArrayDeque(initialReplies)
        val operations = mutableListOf<String>()
        val bindEntered = CompletableDeferred<Unit>()
        val launchEntered = CompletableDeferred<Unit>()
        val clearEntered = CompletableDeferred<Unit>()

        val mock = mockk<AdbTransport> {
            every { snapshot() } answers { this@Connection.state.value }
            every { forgetTarget(any()) } answers {
                mutableState.value = this@Connection.state.value.copy(targets = this@Connection.state.value.targets - firstArg<String>())
            }
            every { requireConnected() } answers {
                if (this@Connection.state.value.connected) Result.Success(Unit)
                else Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            coEvery { rpc(any(), any(), any()) } coAnswers {
                val owner = firstArg<String>()
                val operation = secondArg<String>()
                val connectionGeneration = this@Connection.state.value.generation
                operations.add(operation)
                if (operation == "bind-owner") { bindEntered.complete(Unit); binding?.await() }
                val result = when {
                    operation == "launch" && launchReply != null && replies.isEmpty() -> { launchEntered.complete(Unit); launchReply.await() }
                    operation == "clear" && clearReply != null -> { clearEntered.complete(Unit); clearReply.await() }
                    else -> replies.removeFirst()
                }
                if (connectionGeneration == this@Connection.state.value.generation) {
                    when {
                        result is Result.Success && operation == "launch" -> {
                            val generation = result.value["generation"]?.jsonPrimitive?.longOrNull
                            if (generation != null) {
                                val previous = this@Connection.state.value.targets[owner]
                                val target = previous?.takeIf { it.connectionGeneration == connectionGeneration && it.generation == generation }
                                    ?: AdbTargetState(connectionGeneration, generation, AdbTargetStatus.Hidden)
                                mutableState.value = this@Connection.state.value.copy(targets = this@Connection.state.value.targets + (owner to target))
                            }
                        }
                        result is Result.Success && operation in listOf("clear", "visible-launch") ->
                            mutableState.value = this@Connection.state.value.copy(targets = this@Connection.state.value.targets - owner)
                        result is Result.Failure && result.error.code == "user_takeover" -> takeOver(owner)
                    }
                }
                result
            }
            every { disconnect(any()) } answers {
                val expectedGeneration = firstArg<Long?>()
                if (expectedGeneration != null && expectedGeneration != this@Connection.state.value.generation) return@answers false
                val generation = this@Connection.state.value.generation
                mutableState.value = this@Connection.state.value.copy(connected = false, generation = generation + 1)
                true
            }
        }

        fun reconnect() { mutableState.value = state.value.copy(connected = true, generation = state.value.generation + 1) }

        fun takeOver(owner: String, generation: Long = 1, connectionGeneration: Long = state.value.generation) {
            if (connectionGeneration != state.value.generation) return
            mutableState.value = state.value.copy(targets = state.value.targets + (owner to AdbTargetState(connectionGeneration, generation, AdbTargetStatus.TakenOver)))
        }

    }
}
