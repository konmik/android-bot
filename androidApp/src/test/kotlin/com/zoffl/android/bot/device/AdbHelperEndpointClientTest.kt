package com.zoffl.android.bot.device

import android.content.Context
import android.content.pm.ApplicationInfo
import com.zoffl.android.bot.gateway.device.AdbConnectionAttempt
import com.zoffl.android.bot.gateway.device.AdbConnectionManager
import com.zoffl.android.bot.gateway.device.AdbHelperEndpointClient
import com.zoffl.android.bot.gateway.device.authenticateAppAsHelper
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbHelperEndpointClientTest {
    @Test
    fun launchAndHandshakeHelperCompletesWhenOpenStreamBlocksAfterLaunchingHelper() = runBlocking {
        val context = mockk<Context> {
            every { packageName } returns "com.zoffl.android.bot"
            every { applicationInfo } returns ApplicationInfo().apply { sourceDir = "/data/app/base.apk" }
            every { noBackupFilesDir } returns null
        }
        val streamInterrupted = CountDownLatch(1)
        val helperDone = CountDownLatch(1)
        val manager = mockk<AdbConnectionManager> {
            every { openStream(any<String>()) } answers {
                val command = firstArg<String>()
                val parts = Regex("--callback (\\d+) ([0-9a-f]{64})").find(command)!!
                val port = parts.groupValues[1].toInt()
                val secret = parts.groupValues[2]
                launch(Dispatchers.IO) {
                    Socket("127.0.0.1", port).use { helperSocket ->
                        helperSocket.soTimeout = 5_000
                        authenticateAppAsHelper(helperSocket, secret, Dispatchers.IO).assertSuccess()
                        helperSocket.getOutputStream().write("{\"event\":\"ready\"}\n".toByteArray())
                        helperSocket.getOutputStream().flush()
                        helperDone.await(5, TimeUnit.SECONDS)
                    }
                }
                try {
                    Thread.sleep(30_000)
                } catch (interrupted: InterruptedException) {
                    streamInterrupted.countDown()
                    throw interrupted
                }
                error("Unreachable")
            }
        }
        val attempt = AdbConnectionAttempt()
        val client = AdbHelperEndpointClient(context, Dispatchers.IO)
        val session = client.launchAndHandshakeHelper(attempt, manager).assertSuccess()
        try {
            assertTrue(streamInterrupted.await(5, TimeUnit.SECONDS))
        } finally {
            helperDone.countDown()
            session.close()
            attempt.close()
        }
    }
}
