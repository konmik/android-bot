package com.zoffl.mybot.gateway.runtime

import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.commitChanges
import java.util.UUID

class ChatIdentityStore(private val app: Application) {
    fun current(): Result<String, String> = synchronized(identityLock) {
        captureResult({ it.message ?: "Could not read the chat identity." }) {
            val preferences = app.getSharedPreferences("agent-environment", 0)
            preferences.getString("session-id", null)?.let { return@captureResult it }
            val id = UUID.randomUUID().toString()
            preferences.commitChanges("Could not save the chat identity.") { putString("session-id", id) }
                .handleFailure { return@synchronized Result.Failure(it) }
            id
        }
    }

    private val identityLock = Any()
}
