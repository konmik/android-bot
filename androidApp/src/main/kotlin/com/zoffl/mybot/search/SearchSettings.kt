package com.zoffl.mybot.search

import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SearchSettings(private val directory: File) {
    private val file = File(directory, "search.json")

    suspend fun load(): SearchPreferences = withContext(Dispatchers.IO) {
        synchronized(this@SearchSettings) { preferences(read()) }
    }

    internal suspend fun readConfiguration(): SearchConfiguration = withContext(Dispatchers.IO) {
        synchronized(this@SearchSettings) { read().also(SearchConfiguration::validate) }
    }

    suspend fun save(engines: Set<String>, keyChanges: Map<String, String>): SearchPreferences = withContext(Dispatchers.IO) {
        synchronized(this@SearchSettings) {
            val keys = read().apiKeys.toMutableMap()
            keyChanges.forEach { (id, value) -> if (value.isBlank()) keys.remove(id) else keys[id] = value.trim() }
            val configuration = SearchConfiguration(engines.toSet(), keys.toMap())
            configuration.validate()
            check(directory.isDirectory || directory.mkdirs()) { "Could not save search settings." }
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            preferences(configuration)
        }
    }

    private fun read(): SearchConfiguration = if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()

    private fun preferences(configuration: SearchConfiguration) = SearchPreferences(configuration.engines, configuration.apiKeys.keys)
}
