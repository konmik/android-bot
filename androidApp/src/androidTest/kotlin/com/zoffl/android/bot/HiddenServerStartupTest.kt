package com.zoffl.android.bot

import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.result.assertSuccess
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import com.zoffl.android.bot.gateway.device.helperAuthenticationProof
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Before
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@LargeTest
class HiddenServerStartupTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    @Before
    fun releaseTheTestApplicationsExistingTransport(): Unit = runBlocking {
        if (Build.VERSION.SDK_INT >= 37) {
            automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        testAdbSetup().start()
        testAdbSetup().disconnect().assertSuccess()
    }

    @Test
    fun aMissingAppPackageReportsStartupFailureAndExits(): Unit = runBlocking {
        val result = runHelper(emptyList())
        assertEquals(1, result.code)
        val failure = JSONObject(result.events.single())
        assertEquals("failed", failure.getString("event"))
        assertTrue(failure.getString("message").isNotBlank())
    }

    @Test
    fun anUnavailableInputProviderPreventsStartupAndDoesNotHoldTheProcessLock(): Unit = runBlocking {
        val failed = runHelper(listOf("com.zoffl.android.bot.missing"))
        assertEquals(1, failed.code)
        val failure = JSONObject(failed.events.single())
        assertEquals("failed", failure.getString("event"))
        assertTrue(failure.getString("message").isNotBlank())
        val recovered = runHelper(listOf(app.packageName, "--recover"))
        assertEquals(0, recovered.code)
        assertTrue(recovered.events.isEmpty())
    }

    @Test
    fun inputRecoveryExitsWithoutStartingTheProtocolServer(): Unit = runBlocking {
        val result = runHelper(listOf(app.packageName, "--recover"))
        assertEquals(0, result.code)
        assertTrue(result.events.isEmpty())
    }

    @Test
    fun closingTheProtocolInputLetsTheNextHelperAcquireTheProcessLock(): Unit = runBlocking {
        repeat(2) {
            val result = runHelper(listOf(app.packageName))
            assertEquals(0, result.code)
            assertEquals("ready", JSONObject(result.events.single()).getString("event"))
        }
    }

    @Test
    fun malformedProtocolInputClosesTheServerAndReleasesItsResources(): Unit = runBlocking {
        val failed = runHelper(listOf(app.packageName), "not-json\n")
        assertEquals(0, failed.code)
        assertEquals("ready", JSONObject(failed.events.single()).getString("event"))
        val next = runHelper(listOf(app.packageName))
        assertEquals(0, next.code)
        assertEquals("ready", JSONObject(next.events.single()).getString("event"))
    }

    @Test
    fun oversizedProtocolInputClosesTheServerAndReleasesTheProcessLock(): Unit = runBlocking {
        val oversized = runHelper(listOf(app.packageName), "x".repeat(1_048_577) + "\n")
        assertEquals(0, oversized.code)
        assertEquals("ready", JSONObject(oversized.events.single()).getString("event"))
        val next = runHelper(listOf(app.packageName), "not\r-json")
        assertEquals(0, next.code)
        assertEquals("ready", JSONObject(next.events.single()).getString("event"))
    }

    @Test
    fun aReboundCallbackListenerCannotAuthenticateByReflectingTheHelperProof(): Unit = runBlocking {
        val secret = "0123456789abcdef".repeat(4)
        for (response in listOf(helperAuthenticationProof(secret, "helper"), ByteArray(0))) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 5_000
                val helper = async(Dispatchers.IO) {
                    runHelper(listOf(app.packageName, "--callback", listener.localPort.toString(), secret))
                }
                withContext(Dispatchers.IO) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val proof = ByteArray(32)
                        DataInputStream(socket.getInputStream()).readFully(proof)
                        assertArrayEquals(helperAuthenticationProof(secret, "helper"), proof)
                        socket.getOutputStream().write(response)
                        socket.getOutputStream().flush()
                        socket.shutdownOutput()
                    }
                }
                val failed = helper.await()
                assertEquals(1, failed.code)
                assertTrue(failed.events.isEmpty())
            }
        }
        assertEquals(0, runHelper(listOf(app.packageName, "--recover")).code)
    }

    private suspend fun runHelper(arguments: List<String>, input: String = ""): NativeHelperExit = withContext(Dispatchers.IO) {
        HiddenServerCoverage.create(app, dumpOnExit = true).use { coverage ->
            val source = coverage?.context?.applicationInfo?.sourceDir ?: app.applicationInfo.sourceDir
            val command = "toybox timeout -k 1s 8s env CLASSPATH=${shellQuote(source)} app_process /system/bin com.zoffl.android.bot.service.device.HiddenAppServer " +
                arguments.joinToString(" ", transform = ::shellQuote)
            val script = "printf %s ${shellQuote(input)} | $command\nresult=${'$'}?\nprintf '\\n{\"processExit\":%s}\\n' \"${'$'}result\"\n"
            val descriptors = automation.executeShellCommandRw("sh")
            descriptors[0].use { output ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1]).use { it.write(script.toByteArray()) }
                coverage?.connected(0)
                coverage?.capture()
                val lines = output.readHelperOutput().lineSequence().filter(String::isNotBlank).toList()
                NativeHelperExit(JSONObject(lines.last()).getInt("processExit"), lines.dropLast(1))
            }
        }
    }

    private data class NativeHelperExit(val code: Int, val events: List<String>)

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun ParcelFileDescriptor.readHelperOutput(): String = withTimeout(15.seconds) {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        val poll = StructPollfd().apply {
            fd = fileDescriptor
            events = (OsConstants.POLLIN or OsConstants.POLLHUP).toShort()
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (Os.poll(arrayOf(poll), 100) == 0) continue
            val count = Os.read(fileDescriptor, buffer, 0, buffer.size)
            if (count == 0) break
            bytes.write(buffer, 0, count)
            check(bytes.size() <= 65536) { "The native helper output exceeded its bound." }
        }
        bytes.toString(Charsets.UTF_8.name())
    }
}
