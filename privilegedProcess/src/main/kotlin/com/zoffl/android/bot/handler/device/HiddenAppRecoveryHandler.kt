package com.zoffl.android.bot.handler.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.deviceErrorFromThrowable
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class HiddenAppRecoveryHandler(
    private val processLock: HiddenAppProcessLock,
    private val transport: HiddenAppSocketTransport,
    private val tasks: HiddenTasks,
    private val textInput: HiddenTextInputHandler,
) {
    suspend fun recover(appPackage: String): Result<Unit, DeviceError> {
        transport.openStdio()
        var outcome: Result<Unit, DeviceError>? = null
        return try {
            runRecovery(appPackage).also { outcome = it }
        } finally {
            finishRecovery(recoveryFailureError(outcome))
        }
    }

    private fun recoveryFailureError(outcome: Result<Unit, DeviceError>?): DeviceError? =
        (outcome as? Result.Failure)?.error

    private suspend fun runRecovery(appPackage: String): Result<Unit, DeviceError> = try {
        executeRecovery(appPackage)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    } catch (error: LinkageError) {
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    }

    private suspend fun executeRecovery(appPackage: String): Result<Unit, DeviceError> {
        processLock.acquire(replaceExisting = false).handleFailure { return Result.Failure(it) }
        tasks.initialize().handleFailure { return Result.Failure(it) }
        return textInput.recoverInputMethod(appPackage)
    }

    private suspend fun finishRecovery(error: DeviceError?) = withContext(NonCancellable) {
        if (error != null) runLogged("Report recovery failure.") { transport.sendEvent(HiddenProtocolEvent.Failed(error.message)) }
        runLogged("Release process lock.") { processLock.release() }
        runLogged("Close active connection.") { transport.closeActiveConnection() }
    }

    private suspend fun runLogged(failureMessage: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            log { error.message ?: failureMessage }
        }
    }
}
