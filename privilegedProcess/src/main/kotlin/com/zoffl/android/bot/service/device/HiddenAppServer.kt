package com.zoffl.android.bot.service.device

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import com.zoffl.android.bot.di.privilegedModule
import com.zoffl.android.bot.util.Result
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

object HiddenAppServer {
    @JvmStatic
    fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val shellContext = createShellContext()
        val app = startKoin {
            androidContext(shellContext)
            modules(privilegedModule())
        }
        val service = app.koin.get<HiddenAppService>()
        when (val started = runBlocking { service.start(args) }) {
            is Result.Failure -> finishProcess(1) { app.close() }
            is Result.Success -> runStartedService(service, started.value) { app.close() }
        }
    }

    private fun runStartedService(
        service: HiddenAppService,
        outcome: HiddenServiceStartOutcome,
        closeKoin: () -> Unit,
    ): Nothing = when (outcome) {
        HiddenServiceStartOutcome.ReadyToServe -> serveWithLooper(service, closeKoin)
        HiddenServiceStartOutcome.RecoveryCompleted -> finishProcess(0, closeKoin)
    }

    private fun serveWithLooper(service: HiddenAppService, closeKoin: () -> Unit): Nothing {
        val worker = Thread({
            val exitCode = try {
                runBlocking { service.serveAndShutdown() }
            } catch (_: Throwable) {
                1
            }
            finishProcess(exitCode, closeKoin)
        }, "hidden-app-server")
        worker.start()
        Looper.loop()
        finishProcess(0, closeKoin)
    }

    private fun finishProcess(exitCode: Int, closeKoin: () -> Unit): Nothing {
        try {
            closeKoin()
        } finally {
            exitProcess(exitCode)
        }
    }

    @SuppressLint("PrivateApi")
    private fun createShellContext(): Context {
        val thread = Class.forName("android.app.ActivityThread")
        val activityThread = thread.getMethod("systemMain").invoke(null)
        val system = thread.getMethod("getSystemContext").invoke(activityThread) as Context
        val created = system.createPackageContext("com.android.shell", 0)
        val attribution = created.javaClass.getDeclaredField("mAttributionSource")
        attribution.isAccessible = true
        attribution.set(created, AttributionSource.Builder(2000).setPackageName("com.android.shell").build())
        return object : ContextWrapper(created) {
            override fun getApplicationContext(): Context = this
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource =
                AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        }
    }
}
