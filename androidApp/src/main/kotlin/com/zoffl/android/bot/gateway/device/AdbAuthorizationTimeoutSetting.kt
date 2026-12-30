package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun isAdbAuthorizationTimeoutDisabled(rawValue: String?): Boolean = rawValue?.trim()?.toLongOrNull() == 0L

class AdbAuthorizationTimeoutSetting(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val observerLock = Any()
    private var observerJob: Job? = null
    private val mutableChanges = MutableSharedFlow<Boolean>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes: Flow<Boolean> = mutableChanges.asSharedFlow()

    suspend fun isDisabled(): Result<Boolean, String> = withContext(dispatchers.io) {
        captureResult("Read authorization timeout.") {
            isAdbAuthorizationTimeoutDisabled(Settings.Global.getString(context.contentResolver, SETTING))
        }
    }

    fun startObserving() {
        val launched = synchronized(observerLock) {
            if (observerJob?.isCompleted == false) return
            createObserverJob()
        }
        launched.start()
    }

    private fun createObserverJob(): Job {
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                captureResult("Observe authorization timeout.") {
                    observerSignals().collectLatest { emitCurrentReading() }
                }.handleFailure { }
            } finally {
                clearObserverJob(job)
            }
        }
        observerJob = job
        return job
    }

    private suspend fun emitCurrentReading() {
        val result = isDisabled()
        if (result is Result.Success) {
            mutableChanges.tryEmit(result.value)
        }
    }

    private fun clearObserverJob(job: Job) {
        synchronized(observerLock) {
            if (observerJob === job) observerJob = null
        }
    }

    private fun observerSignals(): Flow<Unit> = callbackFlow {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        val registered = captureResult("Register authorization timeout observer.") {
            resolver.registerContentObserver(Settings.Global.getUriFor(SETTING), false, observer)
        }
        if (registered is Result.Failure) {
            close()
            return@callbackFlow
        }
        awaitClose {
            captureResult("Unregister authorization timeout observer.") {
                resolver.unregisterContentObserver(observer)
            }.handleFailure { }
        }
    }.conflate().flowOn(dispatchers.io)

    companion object {
        const val SETTING = "adb_allowed_connection_time"
    }
}
