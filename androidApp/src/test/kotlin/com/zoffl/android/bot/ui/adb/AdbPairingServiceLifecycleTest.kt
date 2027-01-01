package com.zoffl.android.bot.ui.adb

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.AdbPairingService
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.util.Result
import io.mockk.just
import io.mockk.runs
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.os.Bundle
import android.provider.Settings
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.minutes
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.kind
import com.zoffl.android.bot.stateful.device.messageRes
import com.zoffl.android.bot.stateful.device.showOnScreen

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingServiceLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    @Test
    fun aFreshServiceRejectsNullAndUnrequestedStarts() = runTest {
        for (intent in listOf(null, Intent("unrecognized"), Intent(AdbPairingService.REPLY), Intent(AdbPairingService.CANCEL))) {
            withService { service, _, pairing ->
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertNull(service.onBind(Intent()))
            }
        }
    }

    @Test
    fun waitingForACodeExpiresAfterFiveMinutesWithoutNetworkActivity() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, shadowOf(service).nextStartedActivity.action)
            assertFalse(shadowOf(service).isStoppedBySelf)
            advanceTimeBy(5.minutes)
            runCurrent()
            assertEquals("Pairing timed out. Start setup again.", pairingMessage(pairing))
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(pairingListeners().isEmpty())
        }
    }

    @Test
    fun anInvalidReplyResetsTheWaitingTimeout() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            advanceTimeBy(4.minutes)
            runCurrent()
            deliver(service, action(service, "Enter pairing code"))
            runCurrent()
            advanceTimeBy(1.minutes)
            runCurrent()
            assertEquals("Enter the six-digit pairing code.", pairingMessage(pairing))
            assertFalse(shadowOf(service).isStoppedBySelf)
            advanceTimeBy(4.minutes)
            runCurrent()
            assertEquals("Pairing timed out. Start setup again.", pairingMessage(pairing))
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun cancellingPairingLeavesPreviouslyEnabledSetupUntouched() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val setupState = MutableStateFlow(AdbSetupState(enabled = true))
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { start() } returns true
        }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(
            connection,
            setup,
            mockTimeout(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockDispatchers(dispatcher),
        )
        val controller = ServiceController.of(AdbPairingService(pairing, setup, AppDispatchers(), mockAppAnalytics()), Intent())
        try {
            controller.create()
            start(controller.get())
            runCurrent()
            deliver(controller.get(), action(controller.get(), "Cancel"))
            runCurrent()
            assertEquals("Pairing canceled.", pairingMessage(pairing))
            assertTrue(pairing.state.value is PairingStatus.Finished)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            assertEquals(AdbSetupState(enabled = true), setup.state.value)
        } finally {
            controller.destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aReplyWithoutRemoteInputReportsAnErrorAndInvalidatesItsOldCancelAction() = runTest {
        withService { service, setup, pairing ->
            assertEquals(R.drawable.ic_notification, notification(service).smallIcon.resId)
            assertFalse(notification(service).actions.any { it.remoteInputs.orEmpty().isNotEmpty() })
            start(service)
            runCurrent()
            val pair = action(service, "Enter pairing code")
            assertEquals(AdbPairingService.CODE, pair.remoteInputs.single().resultKey)
            val oldCancel = action(service, "Cancel")
            deliver(service, pair)
            runCurrent()
            assertEquals("Enter the six-digit pairing code.", pairingMessage(pairing))
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertNotEquals(pair.actionIntent, action(service, "Enter pairing code").actionIntent)
            deliver(service, oldCancel)
            runCurrent()
            assertFalse(shadowOf(service).isStoppedBySelf)
            deliver(service, action(service, "Cancel"))
            runCurrent()
            assertEquals("Pairing canceled.", pairingMessage(pairing))
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(setup.state.value.enabled)
        }
    }

    @Test
    fun destroyingAnActiveDiscoveryCancelsPairingAndRemovesItsListener() = runTest {
        val status = withService { service, _, pairing ->
            start(service)
            runCurrent()
            deliver(service, action(service, "Enter pairing code"), "123456")
            runCurrent()
            assertEquals(AdbSetupStatusKind.Progress, pairing.state.value.kind)
            assertEquals(listOf("Cancel"), notification(service).actions.map { it.title.toString() })
            assertEquals(1, pairingListeners().size)
            pairing
        }
        assertEquals("Pairing canceled.", pairingMessage(status))
        assertEquals(AdbSetupStatusKind.Info, status.state.value.kind)
        assertTrue(pairingListeners().isEmpty())
    }

    @Test
    fun discoveryFailureReturnsToThePairActionWithoutOpeningAPairingSocket() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            deliver(service, action(service, "Enter pairing code"), "123456")
            runCurrent()
            pairingListeners().single().onStartDiscoveryFailed("_adb-tls-pairing._tcp.", NsdManager.FAILURE_INTERNAL_ERROR)
            runCurrent()
            assertEquals("Pairing failed. The code may be wrong or expired. Open a new pairing code and try again.", pairingMessage(pairing))
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertEquals(listOf("Enter pairing code", "Cancel"), notification(service).actions.map { it.title.toString() })
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(pairingListeners().isEmpty())
        }
    }

    @Test
    fun disconnectingSetupStopsTheWaitingService() = runTest {
        withService { service, setup, _ ->
            start(service)
            runCurrent()
            setup.disconnect().assertSuccess()
            runCurrent()
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun restartingSetupMakesThePreviousReplyTokenUnusable() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            val previous = action(service, "Enter pairing code")
            start(service)
            runCurrent()
            assertNotEquals(previous.actionIntent, action(service, "Enter pairing code").actionIntent)
            deliver(service, previous, "123456")
            runCurrent()
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
            assertFalse(pairing.state.value.showOnScreen)
            assertTrue(pairingListeners().isEmpty())
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun restartingDuringDiscoveryCancelsTheAttemptAndKeepsTheNewWaitingState() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            deliver(service, action(service, "Enter pairing code"), "123456")
            runCurrent()
            assertEquals(1, pairingListeners().size)
            start(service)
            runCurrent()
            assertTrue(pairingListeners().isEmpty())
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
            assertEquals("Open Wireless debugging and choose Pair device with pairing code.", pairingMessage(pairing))
            assertFalse(pairing.state.value.showOnScreen)
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun recreatedServiceExpiresItsNewAttemptAndRejectsThePreviousReply() = runTest {
        withPairing { pairing, setup ->
            val first = ServiceController.of(AdbPairingService(pairing, setup, AppDispatchers(), mockAppAnalytics()), Intent())
            val previous = try {
                first.create()
                start(first.get())
                runCurrent()
                action(first.get(), "Enter pairing code")
            } finally {
                first.destroy()
                runCurrent()
            }
            val second = ServiceController.of(AdbPairingService(pairing, setup, AppDispatchers(), mockAppAnalytics()), Intent())
            try {
                second.create()
                start(second.get())
                runCurrent()
                deliver(second.get(), previous, "123456")
                runCurrent()
                assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
                assertFalse(pairing.state.value.showOnScreen)
                assertTrue(pairingListeners().isEmpty())
                advanceTimeBy(5.minutes)
                runCurrent()
                assertEquals("Pairing timed out. Start setup again.", pairingMessage(pairing))
                assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
                assertTrue(shadowOf(second.get()).isStoppedBySelf)
            } finally {
                second.destroy()
                runCurrent()
            }
        }
    }

    @Test
    fun unrelatedAndIncompleteIntentsDoNotEndAnAlreadyStartedSession() = runTest {
        withService { service, _, pairing ->
            start(service)
            runCurrent()
            val expected = pairing.state.value
            for (intent in listOf(null, Intent("unrecognized"), Intent(AdbPairingService.CANCEL), Intent(AdbPairingService.REPLY))) {
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 2))
                runCurrent()
                assertEquals(expected, pairing.state.value)
                assertFalse(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    private fun pairingMessage(pairing: AdbPairing): String =
        pairing.state.value.messageRes?.let(app::getString).orEmpty()

    private fun start(service: AdbPairingService) {
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(AdbPairingService.START), 0, 1))
    }

    private fun notification(service: AdbPairingService): Notification =
        checkNotNull(shadowOf(notifications).getNotification(shadowOf(service).lastForegroundNotificationId))

    private fun action(service: AdbPairingService, title: String): Notification.Action =
        notification(service).actions.first { it.title.toString() == title }

    private fun deliver(service: AdbPairingService, action: Notification.Action, code: String? = null) {
        val intent = Intent(shadowOf(action.actionIntent).savedIntent)
        if (code != null) RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply {
            putCharSequence(AdbPairingService.CODE, code)
        })
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 2))
    }

    private fun pairingListeners(): List<NsdManager.DiscoveryListener> =
        shadowOf(app.getSystemService(NsdManager::class.java)).getDiscoveryListeners("_adb-tls-pairing._tcp.").orEmpty()

    private suspend fun <T> TestScope.withService(action: suspend (AdbPairingService, AndroidAdbSetup, AdbPairing) -> T): T =
        withPairing { pairing, setup ->
            val controller = ServiceController.of(AdbPairingService(pairing, setup, AppDispatchers(), mockAppAnalytics()), Intent())
            try {
                controller.create()
                runCurrent()
                action(controller.get(), setup, pairing)
            } finally {
                controller.destroy()
                runCurrent()
            }
        }

    private fun mockTimeout(): AdbAuthorizationTimeout {
        val state = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true))
        return mockk {
            every { this@mockk.state } returns state
            every { startObserving() } just runs
            coEvery { refresh() } answers { Result.Success(state.value.disabled) }
        }
    }

    private suspend fun <T> TestScope.withPairing(action: suspend (AdbPairing, AndroidAdbSetup) -> T): T {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        assertTrue(app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit().clear().commit())
        val identity = AdbIdentityStore(app, mockDispatchers(dispatcher))
        val connection = AdbConnection(AdbTransport(app, identity, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val discovery = AdbDiscovery(app, mockDispatchers(dispatcher, Dispatchers.Main.immediate))
        val pairingClient = AdbPairingClient(identity, mockDispatchers(dispatcher))
        val setup = AndroidAdbSetup(AdbSettingsStore(app, mockDispatchers(dispatcher)), connection, discovery, mockDispatchers(dispatcher))
        val pairing = AdbPairing(connection, setup, mockTimeout(), discovery, pairingClient, mockDispatchers(dispatcher))
        return try {
            action(pairing, setup)
        } finally {
            setup.disconnect().assertSuccess()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
