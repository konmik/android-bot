package com.zoffl.mybot.gateway.runtime

import android.app.Application
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.storage.commitChanges
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ChatIdentityStore(private val app: Application) {
    fun current(): Result<String, String> = synchronized(identityLock) {
        captureResult({ it.message ?: "Could not read the chat identity." }) {
            val preferences = app.getSharedPreferences("agent-environment", 0)
            preferences.getString("session-id", null)?.let { return@captureResult it }
            val old = File(app.noBackupFilesDir, "embedded-linux.json")
            val id = if (old.exists()) {
                val value = appJson.parseToJsonElement(old.readText()).jsonObject.getValue("sessionId").jsonPrimitive.content
                if (UUID.fromString(value).toString() != value) return@synchronized Result.Failure("Invalid previous Linux session ID.")
                value
            } else UUID.randomUUID().toString()
            preferences.commitChanges("Could not save the chat identity.") { putString("session-id", id) }
                .handleFailure { return@synchronized Result.Failure(it) }
            id
        }
    }

    fun replace(): Result<String, String> = synchronized(identityLock) {
        captureResult({ it.message ?: "Could not save the chat identity." }) {
            val id = UUID.randomUUID().toString()
            app.getSharedPreferences("agent-environment", 0)
                .commitChanges("Could not save the chat identity.") { putString("session-id", id) }
                .handleFailure { return@synchronized Result.Failure(it) }
            id
        }
    }

    private val identityLock = Any()
}
