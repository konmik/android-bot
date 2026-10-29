package com.zoffl.mybot.runtime

import android.annotation.SuppressLint
import android.app.Application
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ChatIdentityStore(private val app: Application) {
    @SuppressLint("UseKtx")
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
            if (!preferences.edit().putString("session-id", id).commit()) return@synchronized Result.Failure("Could not save the chat identity.")
            id
        }
    }

    @SuppressLint("UseKtx")
    fun replace(): Result<String, String> = synchronized(identityLock) {
        captureResult({ it.message ?: "Could not save the chat identity." }) {
            val id = UUID.randomUUID().toString()
            if (!app.getSharedPreferences("agent-environment", 0).edit().putString("session-id", id).commit()) {
                return@synchronized Result.Failure("Could not save the chat identity.")
            }
            id
        }
    }

    private companion object { val identityLock = Any() }
}
