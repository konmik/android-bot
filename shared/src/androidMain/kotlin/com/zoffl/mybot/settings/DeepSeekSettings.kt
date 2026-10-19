package com.zoffl.mybot.settings

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class DeepSeekSettings(agentDirectory: File) {
    private val credentials = AtomicFile(File(agentDirectory, "auth.json"))
    private val backup = File(agentDirectory, "auth.json.bak")

    suspend fun loadKey(): String = withContext(Dispatchers.IO) { synchronized(lock) {
        val auth = readAuth()
        if (!auth.has("deepseek")) ""
        else auth.getJSONObject("deepseek").let {
            require(it.getString("type") == "api_key")
            it.getString("key").also { key -> require(validDeepSeekKey(key)) }
        }
    } }

    suspend fun saveKey(value: String) = withContext(Dispatchers.IO) { synchronized(lock) {
        val key = value.trim()
        require(validDeepSeekKey(key))
        val auth = readAuth()
        auth.put("deepseek", JSONObject().put("type", "api_key").put("key", key))
        writeAuth(auth)
    } }

    internal fun initialize() = synchronized(lock) {
        if (!credentials.baseFile.exists() && !backup.exists()) writeAuth(JSONObject())
    }

    private fun writeAuth(auth: JSONObject) {
        val stream = credentials.startWrite()
        try {
            stream.write(auth.toString().toByteArray(Charsets.UTF_8))
            credentials.finishWrite(stream)
        } catch (failure: Exception) {
            credentials.failWrite(stream)
            throw failure
        }
    }

    private fun readAuth(): JSONObject =
        if (credentials.baseFile.exists() || backup.exists()) JSONObject(credentials.readFully().toString(Charsets.UTF_8)) else JSONObject()

    private companion object {
        val lock = Any()
    }
}
