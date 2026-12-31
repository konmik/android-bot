package com.zoffl.android.bot

import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.LargeTest
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceSocketProtocolTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private var owner: String? = null
    private var socketRetention: DeviceSocketRetentionId? = null

    @Before
    fun startExistingServer() {
        socketRetention = runBlocking { testDeviceSocketGateway().retain() }.assertSuccess()
        owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
    }

    @After
    fun releaseOwner() {
        owner?.let { runBlocking { testDeviceControl().unregister(it) } }
        socketRetention?.let { runBlocking { testDeviceSocketGateway().release(it) } }
    }

    @Test
    fun invalidFramesDoNotPreventTheNextClientFromReadingStatus() {
        val invalidFrames = listOf(
            "{\n".toByteArray() to false,
            "{".toByteArray() to true,
            ByteArray(65_537) { 'x'.code.toByte() } to false,
        )
        for ((bytes, endOutput) in invalidFrames) {
            val response = exchange(bytes, endOutput)
            assertInvalidRequest(response)
            assertEquals("", response.getString("id"))
            assertStatusAvailable()
        }
    }

    @Test
    fun invalidIdentitiesTimeoutsAndCommandsAreRejectedBeforeDispatch() {
        val requests = listOf(
            request().put("id", ""),
            request().put("id", "i".repeat(129)),
            request().put("owner", ""),
            request().put("owner", "o".repeat(129)),
            request().put("timeoutMs", 0),
            request().put("timeoutMs", 120_001),
            request().put("command", "unknown-command"),
        )
        for (request in requests) {
            val response = exchange((request.toString() + "\n").toByteArray())
            assertInvalidRequest(response)
            assertEquals(request.getString("id"), response.getString("id"))
            assertStatusAvailable()
        }
    }

    @Test
    fun maximumIdentityAndTimeoutAreAcceptedAndAnUnknownOwnerIsReportedSeparately() {
        val maximumRequest = request().put("id", "i".repeat(128)).put("timeoutMs", 120_000)
        val response = exchange((maximumRequest.toString() + "\n").toByteArray())
        assertTrue(response.toString(), response.getBoolean("ok"))
        assertEquals(maximumRequest.getString("id"), response.getString("id"))
        assertTrue(response.getJSONObject("result").has("connected"))
        for (unknownOwner in listOf("o", "o".repeat(128))) {
            val unknown = request().put("owner", unknownOwner)
            val rejected = exchange((unknown.toString() + "\n").toByteArray())
            assertFalse(rejected.toString(), rejected.getBoolean("ok"))
            assertEquals("invalid_owner", rejected.getJSONObject("error").getString("code"))
        }
        assertStatusAvailable()
    }

    @Test
    fun revokedOwnersCannotDispatchExternalCommands() {
        val revoked = checkNotNull(owner)
        runBlocking { testDeviceControl().unregister(revoked) }
        owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        for (command in listOf("search-config", "notification", "projects", "schedule")) {
            val request = request().put("owner", revoked).put("command", command)
            val rejected = exchange((request.toString() + "\n").toByteArray())
            assertFalse(rejected.toString(), rejected.getBoolean("ok"))
            assertEquals(request.getString("id"), rejected.getString("id"))
            assertEquals("invalid_owner", rejected.getJSONObject("error").getString("code"))
        }
        assertStatusAvailable()
    }

    @Test
    fun searchConfigurationRejectsArgumentsBeforeReadingSettings() {
        val request = request().put("command", "search-config").put("args", JSONObject().put("query", "ignored"))
        val response = exchange((request.toString() + "\n").toByteArray())
        assertFalse(response.getBoolean("ok"))
        assertEquals("invalid_arguments", response.getJSONObject("error").getString("code"))
    }

    @Test
    @LargeTest
    fun excessClientsAreRejectedWhileAdmittedClientsRemainUsable() {
        val sockets = mutableListOf<LocalSocket>()
        try {
            repeat(33) {
                val socket = LocalSocket()
                sockets.add(socket)
                socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath,
                    LocalSocketAddress.Namespace.FILESYSTEM))
                socket.soTimeout = 3000
            }
            assertEquals(-1, sockets.last().inputStream.read())
            for (socket in sockets.take(32)) {
                val request = request()
                socket.outputStream.write((request.toString() + "\n").toByteArray())
                socket.outputStream.flush()
                val response = JSONObject(checkNotNull(socket.inputStream.bufferedReader().readLine()))
                assertTrue(response.toString(), response.getBoolean("ok"))
                assertEquals(request.getString("id"), response.getString("id"))
                assertTrue(response.getJSONObject("result").has("connected"))
            }
        } finally { sockets.forEach { it.close() } }
    }

    private fun request() = JSONObject().put("id", UUID.randomUUID().toString())
        .put("owner", checkNotNull(owner)).put("command", "status").put("args", JSONObject())
        .put("timeoutMs", 10_000)

    private fun exchange(bytes: ByteArray, endOutput: Boolean = false): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath,
            LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = 10_000
        socket.outputStream.write(bytes)
        socket.outputStream.flush()
        if (endOutput) socket.shutdownOutput()
        JSONObject(checkNotNull(socket.inputStream.bufferedReader().readLine()))
    }

    private fun assertInvalidRequest(response: JSONObject) {
        assertFalse(response.toString(), response.getBoolean("ok"))
        assertEquals("invalid_request", response.getJSONObject("error").getString("code"))
    }

    private fun assertStatusAvailable() {
        val response = exchange((request().toString() + "\n").toByteArray())
        assertTrue(response.toString(), response.getBoolean("ok"))
        assertTrue(response.getJSONObject("result").has("connected"))
    }
}
