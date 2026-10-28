package com.zoffl.mybot.runtime

import android.annotation.SuppressLint
import android.app.Application
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive


internal class ChatIdentityStore(private val app: Application) {
    @SuppressLint("UseKtx")
    fun current(): String = synchronized(identityLock) {
        val preferences = app.getSharedPreferences("agent-environment", 0)
        preferences.getString("session-id", null)?.let { return@synchronized it }
        val old = File(app.noBackupFilesDir, "embedded-linux.json")
        val id = if (old.exists()) {
            val value = appJson.parseToJsonElement(old.readText())
            value.jsonObject.getValue("sessionId").jsonPrimitive.content.also {
                require(UUID.fromString(it).toString() == it) { "Invalid previous Linux session ID." }
            }
        } else UUID.randomUUID().toString()
        check(preferences.edit().putString("session-id", id).commit()) { "Could not save the chat identity." }
        id
    }

    @SuppressLint("UseKtx")
    fun replace(): String = synchronized(identityLock) {
        val id = UUID.randomUUID().toString()
        check(app.getSharedPreferences("agent-environment", 0).edit().putString("session-id", id).commit()) {
            "Could not save the chat identity."
        }
        id
    }

    private companion object { val identityLock = Any() }
}