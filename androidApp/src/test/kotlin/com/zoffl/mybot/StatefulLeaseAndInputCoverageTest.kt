package com.zoffl.mybot

import android.app.Application
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeaseState
import com.zoffl.mybot.stateful.chat.ConversationLeasePhase
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.displayPolicy
import com.zoffl.mybot.stateful.chat.leaseRequiresAccess
import com.zoffl.mybot.stateful.device.ActiveInputOperation
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbInputMethodState
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.activeOperationId
import com.zoffl.mybot.stateful.device.generation
import com.zoffl.mybot.stateful.device.isInputLeaseValid
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class StatefulLeaseAndInputCoverageTest {
    @Test
    fun conversationDeviceLeaseDisplayPolicyAndIdleAndClosedTransitions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner-idle"
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } just Runs
            coEvery { unregister(any()) } just Runs
        }
        val lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-1", "/workspace", ConversationOrigin.Bot),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertTrue(lease.state.value is ConversationDeviceLeaseState.Idle)
        assertEquals(DisplayPolicy.VirtualOnly, lease.state.value.displayPolicy)
        assertFalse(leaseRequiresAccess(lease.state.value))
        assertEquals("Device control is closing.", lease.resume().assertFailure())
        assertEquals(Unit, lease.finish().assertSuccess())
        coVerify(exactly = 0) { deviceControl.finish(any()) }

        assertEquals("session failed", lease.close(Result.Failure("session failed")).assertFailure())
        assertTrue(lease.state.value is ConversationDeviceLeaseState.Closed)
        assertEquals(DisplayPolicy.VirtualOnly, lease.state.value.displayPolicy)
        assertFalse(leaseRequiresAccess(lease.state.value))
        assertEquals("session failed", lease.close(Result.Success(Unit)).assertFailure())
        assertEquals("Device control is closed.", lease.start().assertFailure())
        assertEquals("Device control is closing.", lease.resume().assertFailure())
        assertEquals(Unit, lease.finish().assertSuccess())
    }

    @Test
    fun conversationDeviceLeaseDuplicateStartAndReentryUnregistersExtraOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        lateinit var lease: ConversationDeviceLease
        var registerCalls = 0
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } answers {
                registerCalls += 1
                if (registerCalls == 1) {
                    assertEquals("owner-inner", lease.start().assertSuccess())
                    "owner-outer"
                } else {
                    "owner-inner"
                }
            }
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } just Runs
            coEvery { unregister("owner-outer") } throws IllegalStateException("duplicate unregister failed")
            coEvery { unregister("owner-inner") } just Runs
        }
        lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-2", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertEquals("owner-inner", lease.start().assertSuccess())
        runCurrent()
        coVerify(exactly = 1) { deviceControl.unregister("owner-outer") }
        assertEquals(DisplayPolicy.PhysicalAllowed, lease.state.value.displayPolicy)
        assertEquals("owner-inner", lease.start().assertSuccess())
        assertEquals(Unit, lease.resume().assertSuccess())
        assertEquals(Unit, lease.resume().assertSuccess())
        assertEquals("owner-inner", lease.start().assertSuccess())
        verify(exactly = 2) { deviceControl.resume("owner-inner", any()) }
        assertEquals(Unit, lease.close(Result.Success(Unit)).assertSuccess())
    }

    @Test
    fun conversationDeviceLeaseStartDuringCloseFailsAfterUnregistering() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        lateinit var lease: ConversationDeviceLease
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } answers {
                backgroundScope.launch(dispatcher) { lease.close(Result.Success(Unit)) }
                "owner-late"
            }
            coEvery { unregister(any()) } just Runs
        }
        lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-3", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertEquals("Device control is closed.", lease.start().assertFailure())
        assertTrue(lease.state.value is ConversationDeviceLeaseState.Closed)
    }

    @Test
    fun conversationDeviceLeaseFinishAndCloseConcurrencyAndFailureMerging() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        var finishGate = CompletableDeferred<Unit>()
        var failFinish = true
        var unregisterGate = CompletableDeferred<Unit>()
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returnsMany listOf("owner-1", "owner-2", "owner-3")
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } coAnswers {
                finishGate.await()
                if (failFinish) throw IllegalStateException("finish boom")
            }
            coEvery { unregister("owner-1") } just Runs
            coEvery { unregister("owner-2") } coAnswers { unregisterGate.await() }
            coEvery { unregister("owner-3") } throws IllegalStateException("unregister boom")
        }

        val lease1 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-4", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-1", lease1.start().assertSuccess())
        val firstFinish = async(start = CoroutineStart.UNDISPATCHED) { lease1.finish() }
        assertEquals(ConversationLeasePhase.Finishing, (lease1.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertEquals("Device control is closed.", lease1.start().assertFailure())
        assertEquals("Device control is closing.", lease1.resume().assertFailure())
        assertEquals(Unit, lease1.finish().assertSuccess())
        finishGate.complete(Unit)
        assertEquals("Could not release device control.", firstFinish.await().assertFailure())
        assertEquals(ConversationLeasePhase.Registered, (lease1.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertEquals(Unit, lease1.close(Result.Success(Unit)).assertSuccess())

        finishGate = CompletableDeferred()
        failFinish = false
        unregisterGate = CompletableDeferred()
        val lease2 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-5", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-2", lease2.start().assertSuccess())
        deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner-2")))
        runCurrent()
        assertTrue(leaseRequiresAccess(lease2.state.value))

        val finishing2 = async(start = CoroutineStart.UNDISPATCHED) { lease2.finish() }
        val closeFirst = async(start = CoroutineStart.UNDISPATCHED) { lease2.close(Result.Failure("session err")) }
        assertEquals(ConversationLeasePhase.Closing, (lease2.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertFalse(leaseRequiresAccess(lease2.state.value))
        assertEquals("Device control is closed.", lease2.start().assertFailure())
        assertEquals("Device control is closing.", lease2.resume().assertFailure())

        deviceState.value = Readiness.Partial(DeviceControlSetupState(active = true, accessRequiredOwners = setOf("owner-2")))
        runCurrent()
        assertFalse(leaseRequiresAccess(lease2.state.value))

        val closeSecond = async(start = CoroutineStart.UNDISPATCHED) { lease2.close(Result.Success(Unit)) }
        finishGate.complete(Unit)
        runCurrent()
        assertEquals(Unit, finishing2.await().assertSuccess())
        assertEquals(ConversationLeasePhase.Closing, (lease2.state.value as ConversationDeviceLeaseState.Bound).phase)

        unregisterGate.complete(Unit)
        runCurrent()
        assertEquals("session err", closeFirst.await().assertFailure())
        assertEquals("session err", closeSecond.await().assertFailure())
        coVerify(exactly = 1) { deviceControl.unregister("owner-2") }

        finishGate = CompletableDeferred()
        val lease3 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-6", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-3", lease3.start().assertSuccess())
        val finishing3 = async(start = CoroutineStart.UNDISPATCHED) { lease3.finish() }
        assertEquals("Could not release device control.", lease3.close(Result.Success(Unit)).assertFailure())
        assertTrue(lease3.state.value is ConversationDeviceLeaseState.Closed)
        finishGate.complete(Unit)
        assertEquals(Unit, finishing3.await().assertSuccess())
        assertTrue(lease3.state.value is ConversationDeviceLeaseState.Closed)
    }

    @Test
    fun adbInputSessionRevokeMismatchRecoveryAndReplyProperties() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(
            mockAdbConnection(MutableStateFlow(AdbConnectionState.Connected())),
            mockDispatchers(dispatcher),
        )

        assertFalse(AdbInputMethodState().leases.connected)
        assertEquals(1L, AdbInputReply.Session(10L, 1L).generation)
        assertEquals(2L, AdbInputReply.Performed(2L).generation)
        assertEquals(3L, AdbInputReply.Failed("err", 3L).generation)

        val lease = input.beginLease("owner-a")
        input.revokeLease("owner-a", "wrong-token")
        input.revokeLease("missing-owner", "wrong-token")
        assertTrue(isInputLeaseValid(input.state.value.leases, "owner-a", lease.token))
        input.revokeLease("owner-a")
        assertFalse(isInputLeaseValid(input.state.value.leases, "owner-a", lease.token))

        input.clearRecovery(99L)
        assertNull(input.state.value.recovery)
        val live = input.beginLease("live")
        input.requestRecoveryIfIdle("prev/.Ime")
        assertNull(input.state.value.recovery)
        ShadowSystemClock.advanceBy(Duration.ofMillis(live.expiresAt - SystemClock.uptimeMillis() + 1L))
        input.requestRecoveryIfIdle("prev/.Ime")
        val recovery = input.state.value.recovery
        assertNotNull(recovery)
        assertEquals("prev/.Ime", recovery!!.previous)
        input.clearRecovery(recovery.id + 1L)
        assertNotNull(input.state.value.recovery)
        input.clearRecovery(recovery.id)
        assertNull(input.state.value.recovery)

        input.completeOperation(1L, AdbInputReply.Performed(0L))
        assertNull(input.state.value.activeOperation)
    }

    @Test
    fun adbInputSessionCancelsInFlightOperationsAcrossAllOperationTypes() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val input = AdbInputSession(mockAdbConnection(transport), mockDispatchers(dispatcher))
        input.setAttached(true)

        val lease1 = input.beginLease("owner-1")
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            input.acquireSession("owner-1", lease1.token, "pkg.app", 0, -1L)
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.SessionLookup)
        input.beginLease("other-owner")
        assertFalse(lookup.isCompleted)
        val lookupId = activeOperationId(input.state.value.activeOperation!!)
        input.completeOperation(lookupId + 99L, AdbInputReply.Session(9L, 0L))
        assertFalse(lookup.isCompleted)
        input.revokeLease("owner-1", lease1.token)
        assertEquals("cancelled", (lookup.await() as AdbInputReply.Failed).error)

        val lease2 = input.beginLease("owner-2")
        val typing = async(start = CoroutineStart.UNDISPATCHED) {
            input.typeText("owner-2", lease2.token, "pkg.app", 0, 1L, "hello")
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.TextEntry)
        input.beginLease("owner-2")
        assertEquals("cancelled", (typing.await() as AdbInputReply.Failed).error)

        val lease3 = input.beginLease("owner-3")
        val editorAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner-3", lease3.token, "pkg.app", 0, 1L)
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.EditorAction)
        transport.value = AdbConnectionState.Disconnected()
        assertEquals("cancelled", (editorAction.await() as AdbInputReply.Failed).error)
        assertTrue(input.state.value.leases.leases.isEmpty())
        assertFalse(input.state.value.leases.connected)
    }

    @Test
    fun adbInputSessionDetachInFlightAndImmediateValidationFailure() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(
            mockAdbConnection(MutableStateFlow(AdbConnectionState.Connected())),
            mockDispatchers(dispatcher),
        )
        input.setAttached(true)
        val generation = input.advanceGeneration()
        val lease = input.beginLease("owner")

        val pendingAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L)
        }
        assertFalse(pendingAction.isCompleted)
        input.setAttached(false)
        assertEquals(AdbInputReply.Failed("stale_input", generation), pendingAction.await())
        assertEquals(
            "stale_input",
            (input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L) as AdbInputReply.Failed).error,
        )

        input.setAttached(true)
        val completingAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L)
        }
        val activeId = activeOperationId(input.state.value.activeOperation!!)
        input.completeOperation(activeId, AdbInputReply.Performed(generation))
        assertEquals(AdbInputReply.Performed(generation), completingAction.await())

        val watcher = backgroundScope.launch(dispatcher) {
            input.state.collect { current ->
                if (current.activeOperation != null && current.editorAttached) input.setAttached(false)
            }
        }
        val immediate = input.typeText("owner", lease.token, "pkg.app", 0, 5L, "text")
        watcher.cancel()
        assertEquals(AdbInputReply.Failed("stale_input", generation), immediate)
    }

    @Test
    fun androidProcessGroupsOpenFailuresAndCancellation() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            every { anyConstructed<ProcessBuilder>().start() } throws IOException("spawn boom")
            assertEquals("spawn boom", groups.open(listOf("cmd"), emptyMap(), true).assertFailure())

            every { anyConstructed<ProcessBuilder>().start() } throws IOException()
            assertEquals("Could not start the Linux process.", groups.open(listOf("cmd"), emptyMap(), true).assertFailure())

            val deadEmpty = mockProcess(output = "".byteInputStream(), alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns deadEmpty
            assertEquals(
                "The Linux process did not establish its process group.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )
            verify(exactly = 0) { deadEmpty.destroy() }

            val deadNonNumeric = mockProcess(output = "abc\n".byteInputStream(), alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns deadNonNumeric
            assertEquals(
                "The Linux process did not establish its process group.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )

            val claimErrorStream = failingInputStream(IOException("claim read error"))
            val claimErrorProcess = mockProcess(output = claimErrorStream, alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns claimErrorProcess
            assertEquals("claim read error", groups.open(listOf("cmd"), emptyMap(), false).assertFailure())

            val nullMsgPipe = mockk<OutputStream> {
                every { write(any<ByteArray>()) } throws IOException()
                every { flush() } just Runs
                every { close() } just Runs
            }
            var alive = true
            val combinedFailProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = nullMsgPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns combinedFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EACCES)
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            every { Os.kill(-42, OsConstants.SIGKILL) } answers { alive = false }
            val combinedError = groups.open(listOf("cmd"), emptyMap(), true).assertFailure()
            assertTrue(combinedError.startsWith("Could not write to the Linux process. "))

            every { anyConstructed<ProcessBuilder>().start() } throws CancellationException("cancel before start")
            val preStartCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel before start", preStartCancel.message)
            assertTrue(preStartCancel.suppressed.isEmpty())

            val cancelPipe = mockk<OutputStream> {
                every { write(any<ByteArray>()) } throws CancellationException("cancel on start")
                every { flush() } just Runs
                every { close() } just Runs
            }
            alive = true
            val cancelSuccessProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = cancelPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns cancelSuccessProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            val cleanCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel on start", cleanCancel.message)
            assertTrue(cleanCancel.suppressed.isEmpty())

            alive = true
            val cancelFailProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = cancelPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns cancelFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EACCES)
            val failedReleaseCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel on start", failedReleaseCancel.message)
            assertEquals(1, failedReleaseCancel.suppressed.size)
        }
    }

    @Test
    fun androidProcessGroupsStreamAndCollectFailures() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            var outRead = 0
            val failingOut = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    outRead += 1
                    when (outRead) {
                        1 -> copyBytes("42\n", firstArg(), secondArg())
                        2 -> throw IOException("out err")
                        else -> throw IOException()
                    }
                }
                every { close() } just Runs
            }
            var diagRead = 0
            val failingDiag = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    diagRead += 1
                    if (diagRead == 1) throw IOException("diag err") else throw IOException()
                }
                every { close() } just Runs
            }
            var waitCalls = 0
            var alive = true
            val streamFailProcess = mockProcess(
                output = failingOut,
                diagnostics = failingDiag,
                alive = { alive },
                waitFor = {
                    waitCalls += 1
                    if (waitCalls == 1) throw InterruptedException("wait err") else throw InterruptedException()
                },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns streamFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }

            val streamId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("out err", groups.nextLine(streamId).assertFailure())
            assertEquals("Could not read Linux output.", groups.nextLine(streamId).assertFailure())
            assertEquals("diag err", groups.nextDiagnostic(streamId).assertFailure())
            assertEquals("Could not read Linux diagnostics.", groups.nextDiagnostic(streamId).assertFailure())
            assertEquals("wait err", groups.awaitExit(streamId).assertFailure())
            assertEquals("Could not await the Linux process.", groups.awaitExit(streamId).assertFailure())
            assertEquals(Unit, groups.release(streamId).assertSuccess())

            var stdoutStage = 0
            val stdoutCollectFail = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    stdoutStage += 1
                    if (stdoutStage == 1) copyBytes("42\n", firstArg(), secondArg()) else throw IOException("stdout boom")
                }
                every { close() } just Runs
            }
            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = stdoutCollectFail,
                diagnostics = "ok".byteInputStream(),
                alive = { alive },
            )
            val id1 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("stdout boom", groups.collect(id1, 100).assertFailure())
            assertEquals(Unit, groups.release(id1).assertSuccess())

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\nok".byteInputStream(),
                diagnostics = failingInputStream(IOException("stderr boom")),
                alive = { alive },
            )
            val id2 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("stderr boom", groups.collect(id2, 100).assertFailure())
            assertEquals(Unit, groups.release(id2).assertSuccess())

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\nok".byteInputStream(),
                diagnostics = "err".byteInputStream(),
                alive = { alive },
                waitFor = { throw InterruptedException("exit boom") },
            )
            val id3 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("exit boom", groups.collect(id3, 100).assertFailure())
            assertEquals(Unit, groups.release(id3).assertSuccess())
        }
    }

    @Test
    fun androidProcessGroupsReleaseConcurrencyErrorsAndStreamCloseFailures() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            var alive = true
            var probeCount = 0
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers {
                probeCount += 1
                if (probeCount > 1) throw ErrnoException("kill", OsConstants.ESRCH)
            }
            val concurrentId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            val releaseFirst = async { groups.release(concurrentId) }
            val releaseSecond = async { groups.release(concurrentId) }
            assertEquals(Unit, releaseFirst.await().assertSuccess())
            assertEquals(Unit, releaseSecond.await().assertSuccess())
            verify(exactly = 1) { Os.kill(-42, OsConstants.SIGTERM) }

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } throws IllegalStateException("signal crash")
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            val crashId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("signal crash", groups.release(crashId).assertFailure())
            every { Os.kill(-42, OsConstants.SIGTERM) } throws IllegalStateException()
            assertEquals("Could not release the Linux process.", groups.release(crashId).assertFailure())
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            assertEquals(Unit, groups.release(crashId).assertSuccess())

            val stubbornProcess = mockProcess(
                output = "bad\n".byteInputStream(),
                alive = { true },
                onDestroy = {},
                onDestroyForcibly = {},
            )
            every { anyConstructed<ProcessBuilder>().start() } returns stubbornProcess
            assertEquals(
                "The Linux process did not establish its process group. The Linux process group did not stop.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )
            verify(exactly = 1) { stubbornProcess.destroyForcibly() }

            alive = true
            var killed = false
            val ghostGroupProcess = mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns ghostGroupProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, OsConstants.SIGKILL) } answers { killed = true }
            every { Os.kill(-42, 0) } answers {
                if (killed) throw ErrnoException("kill", OsConstants.EPERM)
            }
            val ghostId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertTrue(groups.release(ghostId).assertFailure().contains("kill"))
            verify(exactly = 0) { ghostGroupProcess.destroyForcibly() }

            alive = true
            val firstCloseFailOut = mockk<OutputStream> {
                every { close() } throws IOException("close first")
            }
            val secondCloseFailErr = mockk<InputStream> {
                every { close() } throws IOException("close second")
            }
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                diagnostics = secondCloseFailErr,
                input = firstCloseFailOut,
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            val closeFailId1 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("close first", groups.release(closeFailId1).assertFailure())

            alive = true
            val nullCloseFailOut = mockk<OutputStream> {
                every { close() } throws IOException()
            }
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                input = nullCloseFailOut,
                alive = { alive },
            )
            val closeFailId2 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("Could not close the Linux process streams.", groups.release(closeFailId2).assertFailure())
        }
    }

    private inline fun withProcessMocks(block: () -> Unit) {
        mockkConstructor(ProcessBuilder::class)
        mockkStatic(Os::class)
        try {
            block()
        } finally {
            unmockkStatic(Os::class)
            unmockkConstructor(ProcessBuilder::class)
        }
    }

    private suspend fun catchCancellation(block: suspend () -> Unit): CancellationException {
        val caught = try {
            block()
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertNotNull(caught)
        return caught!!
    }

    private fun copyBytes(text: String, buffer: ByteArray, offset: Int): Int {
        val bytes = text.toByteArray(Charsets.UTF_8)
        bytes.copyInto(buffer, offset)
        return bytes.size
    }

    private fun failingInputStream(error: IOException): InputStream = mockk {
        every { available() } returns 0
        every { read(any<ByteArray>(), any(), any()) } throws error
        every { read(any<ByteArray>()) } throws error
        every { read() } throws error
        every { close() } just Runs
    }

    private fun mockProcess(
        output: InputStream,
        diagnostics: InputStream = "".byteInputStream(),
        input: OutputStream = ByteArrayOutputStream(),
        alive: () -> Boolean,
        waitFor: () -> Int = { 0 },
        onDestroy: () -> Unit = {},
        onDestroyForcibly: () -> Unit = {},
    ): Process = mockk {
        every { outputStream } returns input
        every { inputStream } returns output
        every { errorStream } returns diagnostics
        every { isAlive } answers { alive() }
        every { this@mockk.waitFor() } answers { waitFor() }
        every { destroy() } answers { onDestroy() }
        every { destroyForcibly() } answers { onDestroyForcibly(); self as Process }
    }
}
