package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.spyk
import io.mockk.every
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import android.app.UiAutomation
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.content.ContextWrapper
import android.os.Build
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runners.model.MultipleFailureException
import org.koin.mp.KoinPlatform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlin.time.Duration.Companion.seconds
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.stateful.device.kind
import com.zoffl.android.bot.stateful.device.messageRes

@LargeTest
class NativePairingClientTest {
    @get:Rule
    val timeout = AdbAuthorizationTimeoutRule()

    @Test
    fun aCancelledHandshakeCanRetryPairingWithTheSameIdentityAndConnect(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (Build.VERSION.SDK_INT >= 37) automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        val classpath = listOf(app.applicationInfo.sourceDir, instrumentation.context.applicationInfo.sourceDir).joinToString(":")
        val name = "native-pairing-${UUID.randomUUID()}"
        val output = File(checkNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")))
        val directory = File(output, name).apply { check(mkdirs()) }
        val isolated = spyk(ContextWrapper(app)).apply {
            every { applicationContext } returns this
            every { noBackupFilesDir } returns directory
            every { getSharedPreferences(any(), any()) } answers {
                app.getSharedPreferences("${directory.name}-${firstArg<String>()}", secondArg())
            }
        }
        val identityStore = AdbIdentityStore(isolated, mockDispatchers(Dispatchers.IO))
        val transport = AdbTransport(isolated, identityStore, mockDispatchers(Dispatchers.IO))
        val connection = AdbConnection(transport, mockDispatchers(Dispatchers.IO))
        val pairingClient = AdbPairingClient(identityStore, mockDispatchers(Dispatchers.IO))
        val discovery = AdbDiscovery(isolated, mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate))
        val setup = AndroidAdbSetup(AdbSettingsStore(isolated, mockDispatchers(Dispatchers.IO)), connection, discovery, mockDispatchers(Dispatchers.IO))
        val pairing = AdbPairing(connection, setup, AdbAuthorizationTimeout(AdbAuthorizationTimeoutSetting(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)), discovery, pairingClient, mockDispatchers(Dispatchers.IO))
        val container = KoinPlatform.getKoin()
        val originalConnection = container.get<AdbConnection>()
        val originalSetup = container.get<AndroidAdbSetup>()
        val originalPairing = container.get<AdbPairing>()
        originalSetup.start()
        val originalEnabled = originalSetup.state.value.enabled
        automation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        val failures = mutableListOf<Throwable>()
        suspend fun cleanup(action: suspend () -> Unit) {
            try { action() } catch (failure: Throwable) { failures.add(failure) }
        }
        try {
            originalSetup.disconnect().assertSuccess()
            var identityRemoved = false
            val before = nativePairedIdentities(automation, classpath)
            val fingerprint = withContext(Dispatchers.IO) {
                val identity = identityStore.load().assertSuccess()
                adbIdentityFingerprint(identity.second.publicKey as RSAPublicKey)
            }
            assertFalse("The test identity must not be a pre-existing device", fingerprint in before)
            File(directory, "expected-fingerprint.txt").writeText(fingerprint)
            File(directory, "paired-before.txt").writeText(before.sorted().joinToString("\n"))
            suspend fun removeIdentity() {
                val remaining = nativePairedIdentities(automation, classpath, fingerprint)
                assertEquals(before, remaining)
                identityRemoved = true
            }
            try {
                container.declare(connection, secondaryTypes = listOf(AdbConnection::class), allowOverride = true)
                container.declare(setup, allowOverride = true)
                container.declare(pairing, allowOverride = true)
                setup.start()
                cancelStalledPairing(setup, pairingClient, connection)
                withNativePairingServer(app, automation, classpath, requirePairingSuccess = true, bodyTimeout = 90.seconds) { endpoint ->
                    try {
                        HiddenServerCoverage.create(isolated).use { coverage ->
                            val pairingContext = coverage?.context ?: isolated
                            val notifications = app.getSystemService(NotificationManager::class.java)
                            app.startForegroundService(Intent(app, AdbPairingService::class.java).setAction(AdbPairingService.START))
                            val notification = withTimeout(3_000) {
                                flow {
                                    while (true) {
                                        emit(notifications.activeNotifications.firstOrNull { record ->
                                            record.notification.actions.orEmpty().any { action ->
                                                action.remoteInputs.orEmpty().any { it.resultKey == AdbPairingService.CODE }
                                            }
                                        })
                                        delay(10)
                                    }
                                }.filterNotNull().first()
                            }
                            setup.start()
                            val action = notification.notification.actions.single { it.remoteInputs.orEmpty().isNotEmpty() }
                            val reply = Intent()
                            RemoteInput.addResultsToIntent(action.remoteInputs, reply, Bundle().apply {
                                putCharSequence(action.remoteInputs.single().resultKey, endpoint.code)
                            })
                            action.actionIntent.send(app, 0, reply)
                            val completed = withTimeout(80.seconds) {
                                pairing.state.first { it.kind == AdbSetupStatusKind.Success || it.kind == AdbSetupStatusKind.Error }
                            }
                            assertEquals(completed.messageRes?.let(app::getString).orEmpty(), AdbSetupStatusKind.Success, completed.kind)
                            withTimeout(1_000) {
                                while (notifications.activeNotifications.any { it.key == notification.key }) delay(10)
                            }
                            val paired = withTimeout(3_000) {
                                var current = nativePairedIdentities(automation, classpath)
                                while (fingerprint !in current) {
                                    delay(25)
                                    current = nativePairedIdentities(automation, classpath)
                                }
                                current
                            }
                            assertEquals(before + fingerprint, paired)
                            assertTrue(connection.state.value is AdbConnectionState.Connected)
                            transport.requireConnected().assertSuccess()
                            coverage?.connected(connection.state.value.generation)
                            coverage?.capture()
                            setup.disconnect().assertSuccess()
                            assertFalse(connection.state.value is AdbConnectionState.Connected)
                        }
                    } finally {
                        withContext(NonCancellable) {
                            cleanup { app.stopService(Intent(app, AdbPairingService::class.java)) }
                            cleanup { setup.disconnect().assertSuccess() }
                            cleanup { removeIdentity() }
                        }
                    }
                }
            } catch (failure: Throwable) {
                failures.add(0, failure)
            } finally {
                withContext(NonCancellable) {
                    cleanup { app.stopService(Intent(app, AdbPairingService::class.java)) }
                    cleanup { setup.disconnect().assertSuccess() }
                    identityRemoved = false
                    cleanup { removeIdentity() }
                    cleanup { app.deleteSharedPreferences("$name-adb") }
                    if (identityRemoved && failures.isEmpty()) cleanup { check(directory.deleteRecursively()) }
                }
            }
        } catch (failure: Throwable) {
            failures.add(0, failure)
        } finally {
            withContext(NonCancellable) {
                cleanup { container.declare(originalConnection, secondaryTypes = listOf(AdbConnection::class), allowOverride = true) }
                cleanup { container.declare(originalSetup, allowOverride = true) }
                cleanup { container.declare(originalPairing, allowOverride = true) }
                if (originalEnabled) cleanup { originalSetup.enableAutoConnect().assertSuccess() }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

private suspend fun cancelStalledPairing(
    setup: AndroidAdbSetup,
    pairingClient: AdbPairingClient,
    connection: AdbConnection,
): Unit = coroutineScope {
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        server.soTimeout = 10_000
        val attempt = async(Dispatchers.IO) { pairingClient.pair(server.localPort, "123456") }
        try {
            withContext(Dispatchers.IO) { server.accept() }.use { peer ->
                peer.soTimeout = 5_000
                val input = peer.getInputStream()
                assertEquals("The peer must receive a TLS handshake record", 0x16,
                    withContext(Dispatchers.IO) { input.read() })
                attempt.cancel()
                withContext(Dispatchers.Main) {
                    withTimeout(3_000) { setup.disconnect().assertSuccess() }
                }
                withTimeout(3_000) { attempt.join() }
                assertTrue(attempt.isCancelled)
                withContext(Dispatchers.IO) { input.copyTo(OutputStream.nullOutputStream()) }
                assertEquals(-1, withContext(Dispatchers.IO) { input.read() })
                assertFalse(connection.state.value is AdbConnectionState.Connected)
            }
        } finally {
            withContext(NonCancellable) {
                setup.disconnect().assertSuccess()
                attempt.cancelAndJoin()
            }
        }
    }
}

private suspend fun nativePairedIdentities(automation: UiAutomation, classpath: String, remove: String? = null): Set<String> = withContext(Dispatchers.IO) {
    val arguments = if (remove == null) "list" else {
        require(remove.matches(Regex("[0-9A-F]{2}(:[0-9A-F]{2}){15}")))
        "unpair $remove"
    }
    require(!classpath.any(Char::isWhitespace))
    val command = "env CLASSPATH=$classpath app_process / com.zoffl.android.bot.fixture.NativeAdbFixture $arguments"
    val result = nativeFixtureResponse(automation, command)
    val output = result.toString()
    assertFalse(output, result.has("error"))
    assertEquals(output, 2000, result.getInt("uid"))
    val fingerprints = result.getJSONArray("fingerprints")
    (0 until fingerprints.length()).map { fingerprints.getString(it) }.toSet()
}

private fun adbIdentityFingerprint(key: RSAPublicKey): String {
    require(key.modulus.bitLength() == 2048)
    val word = BigInteger.ONE.shiftLeft(32)
    val bytes = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
    bytes.putInt(64)
    bytes.putInt(word.subtract(key.modulus.mod(word).modInverse(word)).toInt())
    for (number in listOf(key.modulus, BigInteger.ONE.shiftLeft(4096).mod(key.modulus))) {
        val littleEndian = number.toByteArray().reversedArray()
        bytes.put(littleEndian.copyOf(256))
    }
    bytes.putInt(key.publicExponent.intValueExact())
    return MessageDigest.getInstance("MD5").digest(bytes.array()).joinToString(":") { "%02X".format(it.toInt() and 255) }
}
