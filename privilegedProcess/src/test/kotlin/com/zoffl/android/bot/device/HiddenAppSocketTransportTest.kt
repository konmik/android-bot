package com.zoffl.android.bot.device

import android.app.Application
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.authenticateHelper
import com.zoffl.android.bot.result.assertSuccess
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class HiddenAppSocketTransportTest {
    private val secret = "0123456789abcdef".repeat(4)

    @Test
    fun connectsCallbackSkipsInvalidLinesAndDrainsReplyBeforeClose() = runBlocking {
        val transport = HiddenAppSocketTransport(mockDispatchers(Dispatchers.IO))
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val peer = launch(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    authenticateHelper(socket, secret, Dispatchers.IO).assertSuccess()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)

                    val ready = JSONObject(reader.readLine())
                    assertEquals("ready", ready.getString("event"))

                    writer.write("not-json\n")
                    writer.write("""{"id":"s1","operation":"shutdown"}""" + "\n")
                    writer.flush()

                    val reply = JSONObject(reader.readLine())
                    assertEquals("s1", reply.getString("id"))
                    assertTrue(reply.getBoolean("ok"))

                    val event = JSONObject(reader.readLine())
                    assertEquals("preview-inactive", event.getString("event"))
                }
            }

            transport.connectCallback(listener.localPort, secret).assertSuccess()
            transport.sendReady()
            assertEquals(HiddenProtocolRequest.Shutdown("s1"), transport.readRequest().assertSuccess())
            transport.sendReply(HiddenProtocolReply.SuccessEmpty("s1"))
            transport.sendEvent(HiddenProtocolEvent.PreviewInactive)
            transport.closeActiveConnection()
            transport.closeActiveConnection()
            peer.join()
        }
    }

    @Test
    fun acceptReconnectionCancelsCleanlyAndReopensOnValidClient() = runBlocking {
        val transport = HiddenAppSocketTransport(mockDispatchers(Dispatchers.IO))
        transport.openReconnectListener().assertSuccess()
        transport.openReconnectListener().assertSuccess()
        assertTrue(transport.hasReconnectListener())

        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                transport.acceptReconnection()
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        delay(50)
        job.cancel()
        job.join()
        assertTrue(caught is CancellationException)

        transport.closeReconnectListener()
        transport.closeReconnectListener()
    }

    @Test
    fun acceptReconnectionAuthenticatesValidPeer() = runBlocking {
        val transport = HiddenAppSocketTransport(mockDispatchers(Dispatchers.IO))
        transport.openReconnectListener().assertSuccess()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            var reconnectPort = 0
            var reconnectSecret = ""
            val bootstrapPeer = launch(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    authenticateHelper(socket, secret, Dispatchers.IO).assertSuccess()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    val ready = JSONObject(reader.readLine())
                    reconnectPort = ready.getInt("reconnectPort")
                    reconnectSecret = ready.getString("reconnectSecret")
                }
            }
            transport.connectCallback(listener.localPort, secret).assertSuccess()
            transport.sendReady()
            transport.closeActiveConnection()
            bootstrapPeer.join()

            val reconnectPeer = launch(Dispatchers.IO) {
                Socket("127.0.0.1", reconnectPort).use { client ->
                    client.soTimeout = 5_000
                    authenticateHelper(client, reconnectSecret, Dispatchers.IO).assertSuccess()
                    client.shutdownOutput()
                }
            }
            assertTrue(transport.acceptReconnection().assertSuccess())
            assertNull(transport.readRequest().assertSuccess())
            transport.closeActiveConnection()
            transport.closeReconnectListener()
            reconnectPeer.join()
        }
    }
}
