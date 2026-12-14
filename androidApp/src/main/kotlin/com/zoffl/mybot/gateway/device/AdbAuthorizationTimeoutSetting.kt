package com.zoffl.mybot.gateway.device

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

fun isAdbAuthorizationTimeoutDisabled(rawValue: String?): Boolean = rawValue?.trim()?.toLongOrNull() == 0L

class AdbAuthorizationTimeoutSetting(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun isDisabled(): Boolean = withContext(ioDispatcher) { readDisabled() }

    fun observeDisabled(): Flow<Boolean> = callbackFlow {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(SETTING), false, observer)
        trySend(Unit)
        awaitClose { resolver.unregisterContentObserver(observer) }
    }.conflate().map { readDisabled() }.flowOn(ioDispatcher)

    private fun readDisabled(): Boolean =
        isAdbAuthorizationTimeoutDisabled(Settings.Global.getString(context.contentResolver, SETTING))

    companion object {
        const val SETTING = "adb_allowed_connection_time"
    }
}
