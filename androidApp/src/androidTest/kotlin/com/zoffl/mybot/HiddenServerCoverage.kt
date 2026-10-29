package com.zoffl.mybot

import kotlin.IgnorableReturnValue

import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.jacoco.core.data.ExecutionDataWriter
import org.jacoco.core.runtime.RemoteControlReader
import org.jacoco.core.runtime.RemoteControlWriter

class HiddenServerCoverage private constructor(app: Context, private val automation: UiAutomation) : Closeable {
    private val id = UUID.randomUUID().toString()
    private val jar = File(app.cacheDir, "hidden-coverage-$id.jar")
    private val shellJar = "/data/local/tmp/mybot-helper-$id.jar"
    private val address = InetAddress.getByName("127.0.0.1")
    private val port = ServerSocket(0, 1, address).use { it.localPort }
    private var socket: Socket? = null
    val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo(app.applicationInfo).apply {
            sourceDir = "$shellJar:${app.applicationInfo.sourceDir}"
        }
    }

    init {
        JarOutputStream(jar.outputStream()).use { output ->
            output.putNextEntry(JarEntry("jacoco-agent.properties"))
            output.write("output=tcpserver\naddress=127.0.0.1\nport=$port\ndumponexit=false\n".toByteArray())
            output.closeEntry()
        }
        try {
            val result = shell("run-as ${quote(app.packageName)} cat ${quote(jar.absolutePath)} > ${quote(shellJar)} && chmod 444 ${quote(shellJar)} && echo ready").decodeToString().trim()
            check(result == "ready") { "Could not prepare hidden helper coverage. $result" }
        } catch (error: Throwable) {
            jar.delete()
            shell("rm -f ${quote(shellJar)}")
            throw error
        }
    }

    fun connected() {
        val connection = Socket()
        try {
            connection.connect(InetSocketAddress(address, port), 5_000)
            connection.soTimeout = 5_000
            socket = connection
        } catch (error: Throwable) {
            connection.close()
            throw IllegalStateException("Hidden helper did not expose its configured JaCoCo TCP server.", error)
        }
    }

    fun capture() {
        checkNotNull(socket) { "Hidden helper coverage is not connected." }.use { connection ->
            val output = File(checkNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")))
            check(output.isDirectory || output.mkdirs()) { "Could not create coverage output directory." }
            output.resolve("hidden-helper-$id.ec").outputStream().use { data ->
                val writer = ExecutionDataWriter(data)
                val reader = RemoteControlReader(connection.getInputStream().buffered())
                var helperCovered = false
                reader.setSessionInfoVisitor(writer)
                reader.setExecutionDataVisitor { execution ->
                    writer.visitClassExecution(execution)
                    if (execution.name == "com/zoffl/mybot/device/HiddenAppServer" && execution.probes.any { it }) helperCovered = true
                }
                val remote = RemoteControlWriter(connection.getOutputStream())
                remote.visitDumpCommand(true, false)
                remote.flush()
                check(reader.read()) { "Hidden helper closed before acknowledging the coverage dump." }
                writer.flush()
                check(helperCovered) { "Hidden helper coverage contained no executed server probes." }
            }
        }
        socket = null
    }

    override fun close() {
        try {
            socket?.close()
        } finally {
            jar.delete()
            shell("rm -f ${quote(shellJar)}")
        }
    }

    @IgnorableReturnValue
    private fun shell(command: String): ByteArray {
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
        fun create(app: Context, automation: UiAutomation): HiddenServerCoverage? =
            if (InstrumentationRegistry.getArguments().getString("coverage") == "true") HiddenServerCoverage(app, automation) else null
    }
}
