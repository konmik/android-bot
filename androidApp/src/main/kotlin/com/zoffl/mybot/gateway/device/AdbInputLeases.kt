package com.zoffl.mybot.gateway.device

import android.os.SystemClock
import com.zoffl.mybot.util.Result
import java.util.UUID
import android.os.Bundle

data class AdbInputLease(val token: String, val expiresAt: Long)

class AdbInputLeases {
    private val lock = Any()
    private val leases = mutableMapOf<String, AdbInputLease>()

    fun begin(owner: String): AdbInputLease = synchronized(lock) {
        AdbInputLease(UUID.randomUUID().toString(), SystemClock.uptimeMillis() + 10000).also { leases[owner] = it }
    }

    fun revoke(owner: String, token: String? = null) = synchronized(lock) {
        if (token == null || leases[owner]?.token == token) leases.remove(owner)
        Unit
    }

    fun clear() = synchronized(lock) { leases.clear() }

    fun recoverIfIdle(action: Runnable) = synchronized(lock) {
        val now = SystemClock.uptimeMillis()
        if (leases.values.none { now < it.expiresAt }) action.run()
    }

    fun apply(owner: String, token: String, action: () -> Result<Bundle, Bundle>): Result<Bundle, Bundle> = synchronized(lock) {
        val lease = leases[owner]
        if (lease == null || lease.token != token || SystemClock.uptimeMillis() >= lease.expiresAt) {
            return@synchronized Result.Failure(Bundle().apply { putString("error", "cancelled") })
        }
        action()
    }
}
