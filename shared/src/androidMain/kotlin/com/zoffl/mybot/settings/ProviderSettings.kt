package com.zoffl.mybot.settings

import android.util.AtomicFile
import com.zoffl.mybot.serialization.appJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

class ProviderSettings internal constructor(private val credentials: AtomicFile) {
    constructor(agentDirectory: File) : this(AtomicFile(File(agentDirectory, "auth.json")))

    private val backup = File(credentials.baseFile.path + ".bak")

    suspend fun loadKey(): String = withContext(Dispatchers.IO) { synchronized(lock) {
        val auth = readAuth()
        auth["deepseek"]?.let { entry ->
            appJson.decodeFromJsonElement<ProviderCredential>(entry).let {
                require(it.type == "api_key")
                it.key.also { key -> require(validApiKey(key)) }
            }
        } ?: ""
    } }

    suspend fun saveKey(value: String) = withContext(Dispatchers.IO) { synchronized(lock) {
        val key = value.trim()
        require(validApiKey(key))
        val auth = readAuth() + ("deepseek" to appJson.encodeToJsonElement(ProviderCredential("api_key", key)))
        writeAuth(auth)
    } }

    internal fun initialize() = synchronized(lock) {
        if (credentials.baseFile.exists() || backup.exists()) credentials.openRead().use { }
        else writeAuth(emptyMap())
    }

    private fun writeAuth(auth: Map<String, JsonElement>) {
        val stream = credentials.startWrite()
        try {
            stream.write(appJson.encodeToString(auth).toByteArray(Charsets.UTF_8))
            credentials.finishWrite(stream)
        } catch (failure: Exception) {
            credentials.failWrite(stream)
            throw failure
        }
    }

    private fun readAuth(): Map<String, JsonElement> =
        if (credentials.baseFile.exists() || backup.exists()) {
            appJson.decodeFromString(credentials.readFully().toString(Charsets.UTF_8))
        } else emptyMap()

    @Serializable
    private data class ProviderCredential(val type: String, val key: String)

    private companion object {
        val lock = Any()
    }
}
