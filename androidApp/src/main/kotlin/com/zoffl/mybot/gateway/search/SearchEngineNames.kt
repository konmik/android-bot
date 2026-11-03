package com.zoffl.mybot.gateway.search

import android.content.Context
import com.zoffl.mybot.util.appJson
import java.io.BufferedReader

class SearchEngineNames(private val context: Context) {
    suspend fun load(): Map<String, String> = BufferedReader(context.assets.open("search-engine-names.json").reader()).use {
        appJson.decodeFromString(it.readText())
    }
}
