package com.zoffl.mybot.device

import android.os.SystemClock
import java.util.UUID

object AdbInputLeases {
    private data class Lease(val token: String, val expiresAt: Long)
    private val lock = Any()
    private val leases = mutableMapOf<String, Lease>()

    fun begin(owner: String): String = synchronized(lock) {
        UUID.randomUUID().toString().also { leases[owner] = Lease(it, SystemClock.uptimeMillis() + 10000) }
    }

    fun revoke(owner: String, token: String? = null) = synchronized(lock) {
        if (token == null || leases[owner]?.token == token) leases.remove(owner)
        Unit
    }

    fun clear() = synchronized(lock) { leases.clear() }

    @JvmStatic
    fun recoverIfIdle(action: Runnable) = synchronized(lock) {
        if (leases.isEmpty()) action.run()
    }

    @JvmStatic
    fun apply(owner: String, token: String, action: () -> android.os.Bundle): android.os.Bundle = synchronized(lock) {
        val lease = leases[owner]
        if (lease == null || lease.token != token || SystemClock.uptimeMillis() >= lease.expiresAt) {
            return@synchronized android.os.Bundle().apply { putString("error", "cancelled") }
        }
        action()
    }
}
