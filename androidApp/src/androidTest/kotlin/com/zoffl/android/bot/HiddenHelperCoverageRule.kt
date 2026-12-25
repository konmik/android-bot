package com.zoffl.android.bot

import android.app.UiAutomation
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertSuccess
import kotlinx.coroutines.runBlocking
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement
import com.zoffl.android.bot.stateful.device.generation

class HiddenHelperCoverageRule(private val methodName: String? = null) : TestRule {
    private var app: Context? = null
    private var coverage: HiddenServerCoverage? = null
    val context: Context get() = coverage?.context ?: checkNotNull(app)

    override fun apply(base: Statement, description: Description): Statement {
        if (methodName != null && description.methodName != methodName) return base
        return object : Statement() {
            override fun evaluate() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val original = instrumentation.targetContext.applicationContext
                val failures = mutableListOf<Throwable>()
                fun cleanup(action: () -> Unit) {
                    try { action() } catch (error: Throwable) { failures.add(error) }
                }
                app = original
                try {
                    runBlocking {
                        testAdbSetup().start()
                        testAdbSetup().disconnect().assertSuccess()
                    }
                    coverage = HiddenServerCoverage.create(original)
                    base.evaluate()
                } catch (error: Throwable) {
                    failures.add(error)
                } finally {
                    cleanup { captureBeforeExit() }
                    cleanup { runBlocking { testAdbSetup().start() } }
                    cleanup { runBlocking { testAdbSetup().disconnect().assertSuccess() } }
                    cleanup { coverage?.close() }
                    coverage = null
                    app = null
                }
                MultipleFailureException.assertEmpty(failures)
            }
        }
    }

    suspend fun connect(port: Int, automation: UiAutomation): Result<Unit, String> {
        captureBeforeExit()
        testAdbSetup().start()
        return connectTestAdb(port, automation).also { if (it is Result.Success) attachAfterReconnect() }
    }

    suspend fun reconnect(port: Int): Result<Unit, String> {
        captureBeforeExit()
        testAdbSetup().start()
        return testAdbSetup().connect(port).also { if (it is Result.Success) attachAfterReconnect() }
    }

    suspend fun disconnect(): Result<Unit, String> {
        captureBeforeExit()
        return testAdbSetup().disconnect()
    }

    fun captureBeforeExit() {
        if (testAdbConnection().state.value is AdbConnectionState.Connected) {
            coverage?.connected(testAdbConnection().state.value.generation)
            coverage?.capture()
        }
    }

    fun attachAfterReconnect() {
        check(testAdbConnection().state.value is AdbConnectionState.Connected) { "Hidden helper is not connected." }
        coverage?.connected(testAdbConnection().state.value.generation)
    }
}
