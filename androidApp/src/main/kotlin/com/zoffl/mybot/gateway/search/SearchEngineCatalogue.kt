package com.zoffl.mybot.gateway.search

import android.content.Context
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class SearchEngine(val id: String, val displayName: String, val hasApiKey: Boolean, val requiresKey: Boolean)

@Serializable
private enum class BundledSearchEngine(id: String, displayName: String, hasApiKey: Boolean, requiresKey: Boolean) {
    @SerialName("braveapi") Brave("braveapi", "Brave Search", true, true),
    @SerialName("deepseek") DeepSeek("deepseek", "DeepSeek", true, true),
    @SerialName("exaapi") Exa("exaapi", "Exa API", true, true),
    @SerialName("jina") Jina("jina", "Jina AI", true, true),
    @SerialName("keenable") Keenable("keenable", "Keenable", true, false),
    @SerialName("linkup") Linkup("linkup", "Linkup", true, true),
    @SerialName("mojeek") Mojeek("mojeek", "Mojeek", true, true),
    @SerialName("tavily") Tavily("tavily", "Tavily", true, true),
    ;

    val engine = SearchEngine(id, displayName, hasApiKey, requiresKey)
}

class SearchEngineCatalogue(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun load(): Result<List<SearchEngine>, String> = withContext(ioDispatcher) {
        captureResult("Could not load search engines.") {
            context.assets.open("search-providers.json").bufferedReader().use { reader ->
                appJson.decodeFromString<List<BundledSearchEngine>>(reader.readText()).map(BundledSearchEngine::engine)
            }
        }
    }

    fun find(id: String): SearchEngine? = BundledSearchEngine.entries.firstOrNull { it.engine.id == id }?.engine
}
