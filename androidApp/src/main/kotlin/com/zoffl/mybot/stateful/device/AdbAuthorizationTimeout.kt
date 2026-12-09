package com.zoffl.mybot.stateful.device

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

fun isAdbAuthorizationTimeoutDisabled(rawValue: String?): Boolean = rawValue?.trim()?.toLongOrNull() == 0L

class AdbAuthorizationTimeout(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow(AdbAuthorizationTimeoutState())
    val state: StateFlow<AdbAuthorizationTimeoutState> = mutableState.asStateFlow()

    suspend fun observe(): Unit = withContext(ioDispatcher) {
        callbackFlow {
            val resolver = context.contentResolver
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    trySend(Unit)
                }
            }
            resolver.registerContentObserver(Settings.Global.getUriFor(SETTING), false, observer)
            trySend(Unit)
            awaitClose { resolver.unregisterContentObserver(observer) }
        }.conflate().collect { refresh() }
    }

    suspend fun refresh(): Unit = withContext(ioDispatcher) {
        val raw = Settings.Global.getString(context.contentResolver, SETTING)
        val disabled = isAdbAuthorizationTimeoutDisabled(raw)
        mutableState.update { AdbAuthorizationTimeoutState(disabled) }
    }

    companion object {
        const val SETTING = "adb_allowed_connection_time"
    }
}
