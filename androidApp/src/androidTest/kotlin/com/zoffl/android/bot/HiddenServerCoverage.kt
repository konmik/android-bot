package com.zoffl.android.bot

import io.mockk.spyk
import io.mockk.every

import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.service.device.HiddenAppServer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.jacoco.core.data.ExecutionDataWriter
import org.jacoco.core.runtime.RemoteControlReader
import org.jacoco.core.runtime.RemoteControlWriter

class HiddenServerCoverage private constructor(app: Context, private val dumpOnExit: Boolean) : Closeable {
    private val applicationInfo = app.applicationInfo
    private val sourceDir = applicationInfo.sourceDir
    private val id = UUID.randomUUID().toString()
    private val jar = File(app.cacheDir, "hidden-coverage-$id.jar")
    private val shellJar = "/data/local/tmp/com.zoffl.android.bot-helper-$id.jar"
    private val address = InetAddress.getByName("127.0.0.1")
    private val listener = ServerSocket(0, 1, address).apply { soTimeout = 5_000 }
    private class Connection(var generation: Long, val socket: Socket, dumpOnExit: Boolean) {
        val reader = RemoteControlReader(socket.getInputStream().buffered())
        val remote = if (dumpOnExit) null else RemoteControlWriter(socket.getOutputStream())
    }
    private var connection: Connection? = null
    val context = spyk(ContextWrapper(app)).apply {
        every { applicationContext } returns this
        every { applicationInfo } returns ApplicationInfo(app.applicationInfo).apply {
            sourceDir = "$shellJar:${app.applicationInfo.sourceDir}"
        }
    }

    init {
        try {
            JarOutputStream(jar.outputStream()).use { output ->
                output.putNextEntry(JarEntry("jacoco-agent.properties"))
                output.write("output=tcpclient\naddress=127.0.0.1\nport=${listener.localPort}\ndumponexit=$dumpOnExit\n".toByteArray())
                output.closeEntry()
            }
            val result = shell("run-as ${quote(app.packageName)} cat ${quote(jar.absolutePath)} > ${quote(shellJar)} && chmod 444 ${quote(shellJar)} && echo ready").decodeToString().trim()
            check(result == "ready") { "Could not prepare hidden helper coverage. $result" }
            applicationInfo.sourceDir = context.applicationInfo.sourceDir
        } catch (error: Throwable) {
            listener.close()
            jar.delete()
            shell("rm -f ${quote(shellJar)}")
            throw error
        }
    }

    fun connected(generation: Long) {
        val existing = connection
        if (existing != null) {
            if (existing.generation == generation) return
            if (isConnectionAlive(existing)) {
                existing.generation = generation
                return
            }
            existing.socket.close()
            connection = null
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var failure: Exception? = null
        while (System.nanoTime() < deadline) {
            listener.soTimeout = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt().coerceAtLeast(1)
            val socket = try { listener.accept() } catch (error: SocketTimeoutException) { failure = error; break }
            try {
                socket.soTimeout = if (dumpOnExit) 15_000 else 5_000
                val candidate = Connection(generation, socket, dumpOnExit)
                candidate.remote?.let { remote ->
                    candidate.reader.setSessionInfoVisitor { }
                    candidate.reader.setExecutionDataVisitor { }
                    remote.visitDumpCommand(true, false)
                    remote.flush()
                    if (!candidate.reader.read()) throw IOException("The helper coverage connection closed before its acknowledgement.")
                }
                connection = candidate
                return
            } catch (error: IOException) {
                socket.close()
                failure = error
            }
        }
        throw IllegalStateException("Hidden helper did not expose its configured JaCoCo TCP server.", failure)
    }

    private fun isConnectionAlive(existing: Connection): Boolean {
        val remote = existing.remote ?: return false
        return try {
            existing.reader.setSessionInfoVisitor { }
            existing.reader.setExecutionDataVisitor { }
            remote.visitDumpCommand(true, false)
            remote.flush()
            existing.reader.read()
        } catch (_: IOException) {
            false
        }
    }

    fun capture() {
        val active = checkNotNull(connection) { "Hidden helper coverage is not connected." }
        val output = File(checkNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")))
        check(output.isDirectory || output.mkdirs()) { "Could not create coverage output directory." }
        val helperClass = HiddenAppServer::class.java.name.replace('.', '/')
        val suffix = UUID.randomUUID().toString().replace("-", "").take(16)
        output.resolve("hidden-helper-$suffix.ec").outputStream().use { data ->
            val writer = ExecutionDataWriter(data)
            var helperCovered = false
            active.reader.setSessionInfoVisitor(writer)
            active.reader.setExecutionDataVisitor { execution ->
                writer.visitClassExecution(execution)
                if (execution.name == helperClass && execution.probes.any { it }) helperCovered = true
            }
            active.remote?.let { remote ->
                remote.visitDumpCommand(true, false)
                remote.flush()
            }
            check(active.reader.read()) { "Hidden helper closed before acknowledging the coverage dump." }
            writer.flush()
            check(helperCovered) { "Hidden helper coverage contained no executed server probes." }
        }
    }

    override fun close() {
        applicationInfo.sourceDir = sourceDir
        try {
            connection?.socket?.close()
        } finally {
            try { listener.close() } finally {
                jar.delete()
                shell("rm -f ${quote(shellJar)}")
            }
        }
    }

    private fun shell(command: String): ByteArray {
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val descriptors = automation.executeShellCommandRw("sh")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptors[0]).use { output ->
            ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1]).use { input ->
                input.write((command + "\n").toByteArray())
            }
            output.readBytes()
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        fun create(app: Context, dumpOnExit: Boolean = false): HiddenServerCoverage? =
            if (InstrumentationRegistry.getArguments().getString("coverage") == "true") HiddenServerCoverage(app, dumpOnExit) else null
    }
}
