package com.zoffl.android.bot.handler.device

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import com.zoffl.android.bot.di.privilegedModule
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.log
import kotlin.coroutines.cancellation.CancellationException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

object HiddenAppServer {
    private sealed interface CliCommand {
        data class Recover(val appPackage: String) : CliCommand
        data class ServeStdio(val appPackage: String) : CliCommand
        data class ServeCallback(val appPackage: String, val port: Int, val secret: String) : CliCommand
        data object MissingPackage : CliCommand
        data object InvalidCallback : CliCommand
    }

    @JvmStatic
    fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val shellContext = createShellContext()
        val app = startKoin {
            androidContext(shellContext)
            modules(privilegedModule())
        }
        val handler: HiddenAppHandler = app.koin.get()
        val exitCode = startCommand(parseCommand(args), app.koin.get(), app.koin.get(), handler)
        if (exitCode != null) {
            try {
                app.close()
            } finally {
                exitProcess(exitCode)
            }
        }
        val dispatchers: AppDispatchers = app.koin.get()
        CoroutineScope(SupervisorJob() + dispatchers.io).launch {
            val code = serveHandlerOrFail(handler)
            try {
                app.close()
            } finally {
                exitProcess(code)
            }
        }
        Looper.loop()
    }

    private fun startCommand(
        command: CliCommand,
        transport: HiddenAppSocketTransport,
        recovery: HiddenAppRecoveryHandler,
        handler: HiddenAppHandler,
    ): Int? = when (command) {
        CliCommand.InvalidCallback -> 1
        CliCommand.MissingPackage -> reportMissingPackage(transport)
        is CliCommand.Recover -> runRecovery(recovery, command.appPackage)
        is CliCommand.ServeStdio -> startStdioHandler(handler, command.appPackage)
        is CliCommand.ServeCallback -> startCallbackHandler(handler, command.appPackage, command.port, command.secret)
    }

    private fun parseCommand(args: Array<String>): CliCommand {
        if (args.getOrNull(1) == "--callback") return parseCallbackCommand(args)
        val pkg = args.firstOrNull() ?: return CliCommand.MissingPackage
        return if (args.getOrNull(1) == "--recover") CliCommand.Recover(pkg) else CliCommand.ServeStdio(pkg)
    }

    private fun parseCallbackCommand(args: Array<String>): CliCommand {
        val port = if (args.size == 4) args[2].toIntOrNull() else null
        return if (port != null) CliCommand.ServeCallback(args[0], port, args[3]) else CliCommand.InvalidCallback
    }

    private fun reportMissingPackage(transport: HiddenAppSocketTransport): Int {
        runBlocking {
            transport.openStdio()
            transport.sendEvent(HiddenProtocolEvent.Failed("Missing app package."))
            transport.closeActiveConnection()
        }
        return 1
    }

    private fun runRecovery(recovery: HiddenAppRecoveryHandler, appPackage: String): Int =
        when (runBlocking { recovery.recover(appPackage) }) {
            is Result.Success -> 0
            is Result.Failure -> 1
        }

    private fun startStdioHandler(handler: HiddenAppHandler, appPackage: String): Int? =
        if (runBlocking { handler.startStdio(appPackage) } is Result.Failure) 1 else null

    private fun startCallbackHandler(handler: HiddenAppHandler, appPackage: String, port: Int, secret: String): Int? =
        if (runBlocking { handler.startCallback(appPackage, port, secret) } is Result.Failure) 1 else null

    private suspend fun serveHandlerOrFail(handler: HiddenAppHandler): Int = try {
        handler.serveAndShutdown()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        log { error.message ?: "Hidden app server failed." }
        1
    }

    @SuppressLint("PrivateApi")
    private fun createShellContext(): Context {
        val thread = Class.forName("android.app.ActivityThread")
        val activityThread = thread.getMethod("systemMain").invoke(null)
        val system = thread.getMethod("getSystemContext").invoke(activityThread) as Context
        val created = system.createPackageContext("com.android.shell", 0)
        val attribution = created.javaClass.getDeclaredField("mAttributionSource")
        attribution.isAccessible = true
        val source = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        attribution.set(created, source)
        return object : ContextWrapper(created) {
            override fun getApplicationContext(): Context = this
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource = source
        }
    }
}
